package com.example.endpointadmin.config;

import com.example.commonauth.openfga.OpenFgaAuthzService;
import com.example.commonauth.openfga.OpenFgaConfig;
import com.example.commonauth.openfga.OpenFgaProperties;
import com.example.commonauth.openfga.RequireModule;
import com.example.endpointadmin.security.EndpointAdminAuthz;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.method.HandlerMethod;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * CM-020 / platform-k8s-gitops#2556 against a real OpenFGA server: after a grant is
 * revoked in OpenFGA, the first new request with the same token is 403, with no TTL wait.
 *
 * <p>Each "instance" is a real {@link OpenFgaAuthzService} built by {@link OpenFgaConfig}
 * (its own shared-library check cache, circuit breaker and HTTP client) behind the real
 * {@link EndpointAdminRequireModuleInterceptor}. Outages are produced by cutting a TCP
 * forwarder that sits between one instance and OpenFGA, so the server itself stays up
 * for the other instances.
 */
@Testcontainers
class EndpointAdminRequireModuleRevocationOpenFgaIntegrationTest {

    @Container
    static final GenericContainer<?> OPENFGA = new GenericContainer<>("openfga/openfga:v1.8.5")
            .withExposedPorts(8080)
            .withCommand("run")
            .waitingFor(Wait.forHttp("/healthz").forPort(8080).forStatusCode(200));

    private static final String MODULE_OBJECT = "module:" + EndpointAdminAuthz.MODULE;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final AtomicInteger NEXT_USER = new AtomicInteger(1000);

    private static String apiUrl;
    private static String storeId;
    private static String modelId;

    private final List<AutoCloseable> closeables = Collections.synchronizedList(new ArrayList<>());
    private final ExecutorService executor = Executors.newCachedThreadPool();

    static String openFgaBaseUrl() {
        return "http://" + OPENFGA.getHost() + ":" + OPENFGA.getMappedPort(8080);
    }

    @BeforeAll
    static void createStoreAndModel() throws Exception {
        apiUrl = openFgaBaseUrl();
        storeId = jsonField(post("/stores", "{\"name\":\"cm020-revocation\"}"), "id");
        String model = """
                {"schema_version":"1.1","type_definitions":[
                  {"type":"user"},
                  {"type":"module",
                   "relations":{"can_view":{"this":{}},"can_manage":{"this":{}}},
                   "metadata":{"relations":{
                     "can_view":{"directly_related_user_types":[{"type":"user"}]},
                     "can_manage":{"directly_related_user_types":[{"type":"user"}]}}}}]}
                """;
        modelId = jsonField(post("/stores/" + storeId + "/authorization-models", model), "authorization_model_id");
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        executor.shutdownNow();
        for (AutoCloseable closeable : closeables) {
            closeable.close();
        }
    }

    // ---------------------------------------------------------------- scenarios

    @Test
    @DisplayName("1. warm cache: the first new request after revoke is 403")
    void warmCacheFirstRequestAfterRevokeIsDenied() throws Exception {
        String user = newUser();
        Node node = node();
        grant(user);
        assertThat(node.request(user, "tenant-a")).isEqualTo(200);
        assertThat(node.request(user, "tenant-a")).isEqualTo(200);

        revoke(user);

        assertThat(node.request(user, "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("2. cold cache: revoked before the first check is 403")
    void coldCacheRevokedBeforeFirstCheckIsDenied() throws Exception {
        String user = newUser();
        Node node = node();
        grant(user);
        revoke(user);

        assertThat(node.request(user, "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("3. a check answered before revoke but delivered after it does not authorize later requests")
    void delayedPreRevokeAnswerDoesNotLeakIntoLaterRequests() throws Exception {
        String user = newUser();
        CountDownLatch answered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Node node = node(service -> {
            OpenFgaAuthzService spy = Mockito.spy(service);
            AtomicInteger calls = new AtomicInteger();
            doAnswer(invocation -> holdFirst(invocation.callRealMethod(), calls, answered, release))
                    .when(spy).check(anyString(), anyString(), anyString(), anyString());
            doAnswer(invocation -> holdFirst(invocation.callRealMethod(), calls, answered, release))
                    .when(spy).checkPrincipalFreshResult(anyString(), anyString(), anyString(), anyString());
            return spy;
        });
        grant(user);

        Future<Integer> inFlight = executor.submit(() -> node.request(user, "tenant-a"));
        assertThat(answered.await(10, TimeUnit.SECONDS)).isTrue();
        revoke(user);
        release.countDown();
        inFlight.get(10, TimeUnit.SECONDS); // started before the revoke; its own outcome is not asserted

        assertThat(node.request(user, "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("4. every application instance denies on its first request after revoke")
    void allInstancesDenyAfterRevoke() throws Exception {
        String user = newUser();
        Node first = node();
        Node second = node();
        grant(user);
        assertThat(first.request(user, "tenant-a")).isEqualTo(200);
        assertThat(second.request(user, "tenant-a")).isEqualTo(200);

        revoke(user);

        assertThat(first.request(user, "tenant-a")).isEqualTo(403);
        assertThat(second.request(user, "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("5. during an OpenFGA outage a previously cached allow is not used")
    void outageDoesNotServeStaleAllow() throws Exception {
        String user = newUser();
        Forwarder forwarder = forwarder();
        Node node = node(forwarder.url(), s -> s);
        grant(user);
        assertThat(node.request(user, "tenant-a")).isEqualTo(200);

        forwarder.cut();

        assertThat(node.request(user, "tenant-a")).isEqualTo(403);
    }

    @Test
    @DisplayName("6. re-authorization takes effect on the first request after the new grant")
    void reGrantTakesEffectImmediately() throws Exception {
        String user = newUser();
        Node node = node();
        grant(user);
        assertThat(node.request(user, "tenant-a")).isEqualTo(200);
        revoke(user);
        assertThat(node.request(user, "tenant-a")).isEqualTo(403);

        grant(user);

        assertThat(node.request(user, "tenant-a")).isEqualTo(200);
    }

    @Test
    @DisplayName("6b. a grant made right after a denied request is honoured on the next request")
    void grantAfterDeniedRequestIsHonouredImmediately() throws Exception {
        String user = newUser();
        Node node = node();
        assertThat(node.request(user, "tenant-a")).isEqualTo(403);

        grant(user);

        assertThat(node.request(user, "tenant-a")).isEqualTo(200);
    }

    @Test
    @DisplayName("7. revoking one tenant's user does not change another tenant's user")
    void revocationIsIsolatedPerPrincipalAndTenant() throws Exception {
        String userA = newUser();
        String userB = newUser();
        Node node = node();
        grant(userA);
        grant(userB);
        assertThat(node.request(userA, "tenant-a")).isEqualTo(200);
        assertThat(node.request(userB, "tenant-b")).isEqualTo(200);

        revoke(userA);

        assertThat(node.request(userA, "tenant-a")).isEqualTo(403);
        assertThat(node.request(userB, "tenant-b")).isEqualTo(200);
    }

    @Test
    @DisplayName("8. grants that were not revoked keep working on every request")
    void unrevokedGrantKeepsWorking() throws Exception {
        String kept = newUser();
        String removed = newUser();
        Node node = node();
        grant(kept);
        grant(removed);
        revoke(removed);

        for (int i = 0; i < 5; i++) {
            assertThat(node.request(kept, "tenant-a")).isEqualTo(200);
        }
        assertThat(node.request(removed, "tenant-a")).isEqualTo(403);
    }

    /**
     * Cost of the two decision paths against the same real server: the shared cached
     * check (what the gate used before) and the cache-bypassing fresh check (what it uses
     * now). Reports P50/P95/P99 and the number of OpenFGA queries; asserts only the query
     * counts, never wall-clock thresholds.
     */
    @Test
    @DisplayName("latency and query count of the cached and the fresh decision paths")
    void measureDecisionPathCost() throws Exception {
        String user = newUser();
        grant(user);
        int warmup = 50;
        int samples = 300;

        SimpleMeterRegistry cachedMeters = new SimpleMeterRegistry();
        OpenFgaAuthzService cached = OpenFgaConfig.createAuthzService(properties(apiUrl), cachedMeters);
        for (int i = 0; i < warmup; i++) {
            cached.check(user, EndpointAdminAuthz.VIEWER, "module", EndpointAdminAuthz.MODULE);
        }
        double cachedQueriesBefore = queries(cachedMeters);
        long[] cachedNanos = new long[samples];
        for (int i = 0; i < samples; i++) {
            long t0 = System.nanoTime();
            assertThat(cached.check(user, EndpointAdminAuthz.VIEWER, "module", EndpointAdminAuthz.MODULE)).isTrue();
            cachedNanos[i] = System.nanoTime() - t0;
        }
        double cachedQueries = queries(cachedMeters) - cachedQueriesBefore;

        SimpleMeterRegistry freshMeters = new SimpleMeterRegistry();
        OpenFgaAuthzService fresh = OpenFgaConfig.createAuthzService(properties(apiUrl), freshMeters);
        for (int i = 0; i < warmup; i++) {
            fresh.checkPrincipalFreshResult("user:" + user, EndpointAdminAuthz.VIEWER, "module", EndpointAdminAuthz.MODULE);
        }
        double freshQueriesBefore = queries(freshMeters);
        long[] freshNanos = new long[samples];
        for (int i = 0; i < samples; i++) {
            long t0 = System.nanoTime();
            assertThat(fresh.checkPrincipalFreshResult("user:" + user, EndpointAdminAuthz.VIEWER, "module",
                    EndpointAdminAuthz.MODULE).allowed()).isTrue();
            freshNanos[i] = System.nanoTime() - t0;
        }
        double freshQueries = queries(freshMeters) - freshQueriesBefore;

        String report = String.format(java.util.Locale.ROOT,
                "CM020-LATENCY samples=%d cached[p50=%.3fms p95=%.3fms p99=%.3fms queries=%.0f] "
                        + "fresh[p50=%.3fms p95=%.3fms p99=%.3fms queries=%.0f] openfga=%s",
                samples,
                pct(cachedNanos, 50), pct(cachedNanos, 95), pct(cachedNanos, 99), cachedQueries,
                pct(freshNanos, 50), pct(freshNanos, 95), pct(freshNanos, 99), freshQueries,
                "v1.8.5");
        System.out.println(report);
        Path out = Path.of("target", "cm020-latency.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report + System.lineSeparator(), StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);

        assertThat(cachedQueries).isEqualTo(0d);
        assertThat(freshQueries).isEqualTo((double) samples);
    }

    // ---------------------------------------------------------------- harness

    private interface Decorator {
        OpenFgaAuthzService apply(OpenFgaAuthzService service);
    }

    private static Object holdFirst(Object result, AtomicInteger calls, CountDownLatch answered,
                                    CountDownLatch release) throws InterruptedException {
        if (calls.getAndIncrement() == 0) {
            answered.countDown();
            release.await(10, TimeUnit.SECONDS);
        }
        return result;
    }

    private String newUser() {
        return Integer.toString(NEXT_USER.getAndIncrement());
    }

    private Node node() {
        return node(apiUrl, s -> s);
    }

    private Node node(Decorator decorator) {
        return node(apiUrl, decorator);
    }

    private Node node(String url, Decorator decorator) {
        OpenFgaAuthzService service = decorator.apply(
                OpenFgaConfig.createAuthzService(properties(url), new SimpleMeterRegistry()));
        return new Node(new EndpointAdminRequireModuleInterceptor(service));
    }

    private static OpenFgaProperties properties(String url) {
        OpenFgaProperties props = new OpenFgaProperties();
        props.setEnabled(true);
        props.setApiUrl(url);
        props.setStoreId(storeId);
        props.setModelId(modelId);
        props.setCheckCacheTtlSeconds(10);
        props.setConnectTimeout(Duration.ofSeconds(1));
        props.setReadTimeout(Duration.ofSeconds(2));
        return props;
    }

    private static double queries(SimpleMeterRegistry meters) {
        return meters.find("authz_decisions_total").counters().stream().mapToDouble(Counter::count).sum();
    }

    private static double pct(long[] nanos, int percentile) {
        long[] sorted = nanos.clone();
        java.util.Arrays.sort(sorted);
        int index = (int) Math.ceil(percentile / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))] / 1_000_000.0;
    }

    private static void grant(String user) throws Exception {
        tupleWrite("writes", user);
    }

    private static void revoke(String user) throws Exception {
        tupleWrite("deletes", user);
    }

    private static void tupleWrite(String kind, String user) throws Exception {
        String body = "{\"" + kind + "\":{\"tuple_keys\":[{\"user\":\"user:" + user + "\",\"relation\":\""
                + EndpointAdminAuthz.VIEWER + "\",\"object\":\"" + MODULE_OBJECT + "\"}]},"
                + "\"authorization_model_id\":\"" + modelId + "\"}";
        post("/stores/" + storeId + "/write", body);
    }

    private static String post(String path, String json) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(apiUrl + path))
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(10))
                        .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("OpenFGA %s -> %s", path, response.body()).isBetween(200, 299);
        return response.body();
    }

    private static String jsonField(String json, String field) {
        Matcher m = Pattern.compile("\"" + field + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        assertThat(m.find()).as("field %s in %s", field, json).isTrue();
        return m.group(1);
    }

    private Forwarder forwarder() throws IOException {
        URI target = URI.create(apiUrl);
        Forwarder forwarder = new Forwarder(target.getHost(), target.getPort());
        closeables.add(forwarder);
        return forwarder;
    }

    /** One application instance: its own authz service (own shared-library cache) and interceptor. */
    private record Node(EndpointAdminRequireModuleInterceptor interceptor) {

        int request(String userId, String tenant) throws Exception {
            Jwt jwt = Jwt.withTokenValue("token-" + userId)
                    .header("alg", "none")
                    .subject("kc-" + userId)
                    .claim("userId", userId)
                    .claim("tenant_id", tenant)
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, List.of()));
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

    /** Minimal TCP forwarder whose {@link #cut()} turns OpenFGA into an outage for one instance. */
    static final class Forwarder implements AutoCloseable {
        private final ServerSocket listener;
        private final Set<Socket> live = ConcurrentHashMap.newKeySet();
        private final Thread acceptor;
        private volatile boolean closed;

        Forwarder(String host, int port) throws IOException {
            listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            acceptor = new Thread(() -> {
                while (!listener.isClosed()) {
                    try {
                        Socket client = listener.accept();
                        live.add(client);
                        Socket upstream = new Socket(host, port);
                        live.add(upstream);
                        if (closed) {
                            // cut() ran while this connection was being set up: it must not survive
                            closeAll();
                            return;
                        }
                        pipe(client, upstream);
                        pipe(upstream, client);
                    } catch (IOException closed) {
                        return;
                    }
                }
            }, "cm020-forwarder");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        String url() {
            return "http://127.0.0.1:" + listener.getLocalPort();
        }

        void cut() {
            close();
        }

        @Override
        public void close() {
            closed = true;
            try {
                listener.close();
            } catch (IOException ignored) {
                // already closed
            }
            closeAll();
        }

        private void closeAll() {
            for (Socket socket : live) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // already closed
                }
            }
        }

        private void pipe(Socket from, Socket to) {
            Thread t = new Thread(() -> {
                byte[] buffer = new byte[8192];
                try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                    int n;
                    while ((n = in.read(buffer)) >= 0) {
                        out.write(buffer, 0, n);
                        out.flush();
                    }
                } catch (IOException ignored) {
                    // connection closed
                }
            }, "cm020-pipe");
            t.setDaemon(true);
            t.start();
        }
    }
}
