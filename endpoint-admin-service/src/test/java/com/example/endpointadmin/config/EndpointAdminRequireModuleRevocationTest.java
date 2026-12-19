package com.example.endpointadmin.config;

import com.example.commonauth.openfga.OpenFgaAuthzService;
import com.example.commonauth.openfga.OpenFgaProperties;
import com.example.commonauth.openfga.RequireModule;
import com.example.endpointadmin.security.EndpointAdminAuthz;
import dev.openfga.sdk.api.client.OpenFgaClient;
import dev.openfga.sdk.api.client.model.ClientCheckRequest;
import dev.openfga.sdk.api.client.model.ClientCheckResponse;
import dev.openfga.sdk.api.configuration.ClientCheckOptions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.method.HandlerMethod;

import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CM-020 / platform-k8s-gitops#2556: a revoked module grant must stop working on the
 * first new request made with the same token, without waiting for any cache TTL.
 *
 * <p>The OpenFGA client is a deterministic in-memory stand-in for the policy engine
 * (tuple set, outage switch, optionally delayed answers); {@link OpenFgaAuthzService}
 * and the interceptor are the real production classes, so the shared 10 s check
 * cache behaves exactly as it does in the service. The same scenarios run against a
 * real OpenFGA server in {@code EndpointAdminRequireModuleRevocationOpenFgaIntegrationTest}.
 */
class EndpointAdminRequireModuleRevocationTest {

    private static final String MODULE_OBJECT = "module:" + EndpointAdminAuthz.MODULE;

    /** In-memory policy engine shared by every service instance of a test. */
    private final Set<String> tuples = ConcurrentHashMap.newKeySet();
    private final AtomicInteger engineCalls = new AtomicInteger();
    private volatile boolean engineDown;
    /** When set, the next engine answer is computed immediately but delivered only once released. */
    private final AtomicReference<CountDownLatch> holdNextAnswer = new AtomicReference<>();
    private final ExecutorService delayed = Executors.newCachedThreadPool();

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        delayed.shutdownNow();
    }

    // ---------------------------------------------------------------- scenarios

    @Test
    @DisplayName("1. warm cache: the first new request after revoke is 403")
    void warmCacheFirstRequestAfterRevokeIsDenied() throws Exception {
        Instance node = instance();
        grant("101");
        assertThat(node.request("101", "tenant-a")).isEqualTo(200);
        assertThat(node.request("101", "tenant-a")).isEqualTo(200);

        revoke("101");

        assertThat(node.request("101", "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("2. cold cache: revoked before the first check is 403")
    void coldCacheRevokedBeforeFirstCheckIsDenied() throws Exception {
        Instance node = instance();
        grant("102");
        revoke("102");

        assertThat(node.request("102", "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("3. a check answered before revoke but delivered after it does not authorize later requests")
    void delayedPreRevokeAnswerDoesNotLeakIntoLaterRequests() throws Exception {
        Instance node = instance();
        grant("103");
        CountDownLatch release = new CountDownLatch(1);
        holdNextAnswer.set(release);

        Future<Integer> inFlight = delayed.submit(() -> node.request("103", "tenant-a"));
        waitForEngineCalls(1);
        revoke("103");
        release.countDown();
        inFlight.get(5, TimeUnit.SECONDS); // started before the revoke; its own outcome is not asserted

        assertThat(node.request("103", "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("4. every application instance denies on its first request after revoke")
    void allInstancesDenyAfterRevoke() throws Exception {
        Instance first = instance();
        Instance second = instance();
        grant("104");
        assertThat(first.request("104", "tenant-a")).isEqualTo(200);
        assertThat(second.request("104", "tenant-a")).isEqualTo(200);

        revoke("104");

        assertThat(first.request("104", "tenant-a")).isEqualTo(403);
        assertThat(second.request("104", "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("5. during an OpenFGA outage a previously cached allow is not used")
    void outageDoesNotServeStaleAllow() throws Exception {
        Instance node = instance();
        grant("105");
        assertThat(node.request("105", "tenant-a")).isEqualTo(200);

        engineDown = true;

        assertThat(node.request("105", "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("6. re-authorization takes effect on the first request after the new grant")
    void reGrantTakesEffectImmediately() throws Exception {
        Instance node = instance();
        grant("106");
        assertThat(node.request("106", "tenant-a")).isEqualTo(200);
        revoke("106");
        assertThat(node.request("106", "tenant-a")).isEqualTo(403);

        grant("106");

        assertThat(node.request("106", "tenant-a")).isEqualTo(200);
    }

    @Test
    @DisplayName("6b. a grant made right after a denied request is honoured on the next request")
    void grantAfterDeniedRequestIsHonouredImmediately() throws Exception {
        Instance node = instance();
        assertThat(node.request("116", "tenant-a")).isEqualTo(403);

        grant("116");

        assertThat(node.request("116", "tenant-a")).isEqualTo(200);
    }

    @Test
    @DisplayName("7. revoking one tenant's user does not change another tenant's user")
    void revocationIsIsolatedPerPrincipalAndTenant() throws Exception {
        Instance node = instance();
        grant("107");
        grant("207");
        assertThat(node.request("107", "tenant-a")).isEqualTo(200);
        assertThat(node.request("207", "tenant-b")).isEqualTo(200);

        revoke("107");

        assertThat(node.request("107", "tenant-a")).isEqualTo(403);
        assertThat(node.request("207", "tenant-b")).isEqualTo(200);
    }

    @Test
    @DisplayName("8. grants that were not revoked keep working on every request")
    void unrevokedGrantKeepsWorking() throws Exception {
        Instance node = instance();
        grant("108");
        grant("109");
        revoke("109");

        for (int i = 0; i < 5; i++) {
            assertThat(node.request("108", "tenant-a")).isEqualTo(200);
        }
        assertThat(node.request("109", "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("authorization configured on but the OpenFGA client could not be built: requests are denied, not waved through")
    void missingClientWhileConfiguredOnIsDenied() throws Exception {
        OpenFgaProperties props = enabledProperties();
        OpenFgaAuthzService withoutClient = new OpenFgaAuthzService(null, props, new SimpleMeterRegistry());
        EndpointAdminRequireModuleInterceptor interceptor = new EndpointAdminRequireModuleInterceptor(withoutClient);
        grant("110");

        assertThat(new Instance(withoutClient, interceptor).request("110", "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("authorization switched off by configuration keeps the documented pass-through")
    void disabledByConfigurationStillPassesThrough() throws Exception {
        OpenFgaProperties props = enabledProperties();
        props.setEnabled(false);
        OpenFgaAuthzService disabled = new OpenFgaAuthzService(null, props, new SimpleMeterRegistry());
        EndpointAdminRequireModuleInterceptor interceptor = new EndpointAdminRequireModuleInterceptor(disabled);

        assertThat(new Instance(disabled, interceptor).request("111", "tenant-a")).isEqualTo(200);
    }

    // ---------------------------------------------------------------- harness

    private void grant(String userId) {
        tuples.add(key("user:" + userId, EndpointAdminAuthz.VIEWER, MODULE_OBJECT));
    }

    private void revoke(String userId) {
        tuples.remove(key("user:" + userId, EndpointAdminAuthz.VIEWER, MODULE_OBJECT));
    }

    private static String key(String user, String relation, String object) {
        return user + "|" + relation + "|" + object;
    }

    private void waitForEngineCalls(int atLeast) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (engineCalls.get() < atLeast && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(engineCalls.get()).isGreaterThanOrEqualTo(atLeast);
    }

    private OpenFgaProperties enabledProperties() {
        OpenFgaProperties props = new OpenFgaProperties();
        props.setEnabled(true);
        props.setStoreId("store");
        props.setModelId("model");
        props.setCheckCacheTtlSeconds(10);
        return props;
    }

    private Instance instance() throws Exception {
        OpenFgaClient client = mock(OpenFgaClient.class);
        when(client.check(any(ClientCheckRequest.class)))
                .thenAnswer(invocation -> answer(invocation.getArgument(0)));
        when(client.check(any(ClientCheckRequest.class), any(ClientCheckOptions.class)))
                .thenAnswer(invocation -> answer(invocation.getArgument(0)));
        OpenFgaAuthzService service = new OpenFgaAuthzService(client, enabledProperties(), new SimpleMeterRegistry());
        return new Instance(service, new EndpointAdminRequireModuleInterceptor(service));
    }

    private CompletableFuture<ClientCheckResponse> answer(ClientCheckRequest request) {
        engineCalls.incrementAndGet();
        if (engineDown) {
            return CompletableFuture.failedFuture(new IOException("policy engine unreachable"));
        }
        boolean allowed = tuples.contains(key(request.getUser(), request.getRelation(), request.getObject()));
        ClientCheckResponse response = mock(ClientCheckResponse.class);
        when(response.getAllowed()).thenReturn(allowed);
        CountDownLatch hold = holdNextAnswer.getAndSet(null);
        if (hold == null) {
            return CompletableFuture.completedFuture(response);
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                hold.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return response;
        }, delayed);
    }

    /** One application instance: its own authz service (own check cache) and interceptor. */
    private record Instance(OpenFgaAuthzService service, EndpointAdminRequireModuleInterceptor interceptor) {

        int request(String userId, String tenant) throws Exception {
            Jwt jwt = Jwt.withTokenValue("token-" + userId)
                    .header("alg", "none")
                    .subject("kc-" + userId)
                    .claim("userId", userId)
                    .claim("tenant_id", tenant)
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, java.util.List.of()));
            try {
                MockHttpServletResponse response = new MockHttpServletResponse();
                boolean proceed = interceptor.preHandle(
                        new MockHttpServletRequest("POST", "/api/v1/admin/endpoint-devices/query"),
                        response,
                        new HandlerMethod(new GuardedController(), GuardedController.class.getMethod("query")));
                return proceed ? 200 : response.getStatus();
            } finally {
                SecurityContextHolder.clearContext();
            }
        }
    }

    static class GuardedController {
        @RequireModule(value = EndpointAdminAuthz.MODULE, relation = EndpointAdminAuthz.VIEWER)
        public void query() {
        }
    }
}
