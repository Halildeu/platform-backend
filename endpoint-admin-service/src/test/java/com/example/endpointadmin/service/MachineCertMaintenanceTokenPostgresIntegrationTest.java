package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.AuditIntegrityVerifier;
import com.example.endpointadmin.audit.PgAdvisoryAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.controller.AgentMachineCertEnrollmentController;
import com.example.endpointadmin.controller.AgentMachineCertMaintenanceTokenController;
import com.example.endpointadmin.dto.v1.admin.CreateMaintenanceTokenRequest;
import com.example.endpointadmin.dto.v1.admin.CreateMaintenanceTokenResponse;
import com.example.endpointadmin.dto.v1.agent.AutoEnrollmentRequest;
import com.example.endpointadmin.dto.v1.agent.ConsumeMaintenanceTokenRequest;
import com.example.endpointadmin.dto.v1.agent.ConsumeMaintenanceTokenResponse;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointAuditEvent;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.model.MaintenanceAction;
import com.example.endpointadmin.model.MaintenanceTokenStatus;
import com.example.endpointadmin.repository.EndpointAuditEventRepository;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointMachineCertRepository;
import com.example.endpointadmin.repository.EndpointMaintenanceTokenRepository;
import com.example.endpointadmin.security.AdminTenantContext;
import com.example.endpointadmin.security.EnrollmentTokenGenerator;
import com.example.endpointadmin.security.EnrollmentTokenHasher;
import com.example.endpointadmin.security.TestX509Certs;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * BE-013 — a machine-certificate (mTLS) agent consumes its maintenance token through the shared
 * consume service, on a real PostgreSQL engine. The agent is enrolled with a real client
 * certificate ({@link TestX509Certs}) and every call goes through the controller, as a request
 * would (tenant from the X-Tenant-Id header, forwarded-certificate header off).
 */
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
        TimeConfig.class,
        MachineCertAutoEnrollService.class,
        EndpointMaintenanceTokenService.class,
        EndpointAuditService.class,
        PgAdvisoryAuditChainLock.class,
        AuditIntegrityVerifier.class,
        EnrollmentTokenGenerator.class,
        EnrollmentTokenHasher.class,
        AgentMachineCertMaintenanceTokenController.class
})
class MachineCertMaintenanceTokenPostgresIntegrationTest {

    private static final String SCHEMA = "endpoint_admin_service";

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("endpoint_admin")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.default-schema", () -> SCHEMA);
        registry.add("spring.flyway.schemas", () -> SCHEMA);
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
        registry.add("endpoint-admin.enrollment.token-pepper", () -> "test-enrollment-pepper");
        registry.add("endpoint-admin.mtls.forward-header.enabled", () -> "false");
        registry.add("endpoint-admin.mtls.passthrough.enabled", () -> "false");
    }

    @Autowired
    private AgentMachineCertMaintenanceTokenController controller;

    @Autowired
    private MachineCertAutoEnrollService certService;

    @Autowired
    private EndpointMaintenanceTokenService tokenService;

    @Autowired
    private EndpointDeviceRepository deviceRepository;

    @Autowired
    private EndpointMachineCertRepository certRepository;

    @Autowired
    private EndpointMaintenanceTokenRepository tokenRepository;

    @Autowired
    private EndpointAuditEventRepository auditRepository;

    @Autowired
    private AuditIntegrityVerifier verifier;

    @Autowired
    private PlatformTransactionManager txManager;

    private record Agent(UUID tenant, X509Certificate cert, UUID deviceId) {
    }

    @Test
    void theEnrolledCertificateConsumesItsToken_onceOnly() {
        Agent agent = enroll(UUID.randomUUID());
        CreateMaintenanceTokenResponse token = issue(agent, MaintenanceAction.UNINSTALL_AGENT);

        ResponseEntity<ConsumeMaintenanceTokenResponse> ok = consume(agent, token.token());
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(ok.getBody().action()).isEqualTo(MaintenanceAction.UNINSTALL_AGENT);
        assertThat(ok.getBody().deviceId()).isEqualTo(agent.deviceId());
        assertThat(status(agent, token)).isEqualTo(MaintenanceTokenStatus.CONSUMED);

        assertStatus(() -> consume(agent, token.token()), HttpStatus.CONFLICT);
        assertThat(tokenEvents(agent.tenant(), token.tokenId())).containsExactlyInAnyOrder(
                "MAINTENANCE_TOKEN_CREATED", "MAINTENANCE_TOKEN_CONSUMED", "MAINTENANCE_TOKEN_DENIED_ALREADY_CONSUMED");
        AuditIntegrityVerifier.Result chain = verifier.verifyTenant(agent.tenant());
        assertThat(chain.valid()).as(chain.message()).isTrue();
    }

    @Test
    void anotherDevicesToken_sameTenant_isRefusedAndAuditedInTheOwnersChain() {
        UUID tenant = UUID.randomUUID();
        Agent owner = enroll(tenant);
        Agent other = enroll(tenant);
        CreateMaintenanceTokenResponse token = issue(owner, MaintenanceAction.STOP_AGENT);

        assertStatus(() -> consume(other, token.token()), HttpStatus.FORBIDDEN);
        assertThat(status(owner, token)).isEqualTo(MaintenanceTokenStatus.PENDING);
        assertThat(tokenEvents(tenant, token.tokenId())).contains("MAINTENANCE_TOKEN_DENIED_DEVICE_MISMATCH");
    }

    @Test
    void anotherTenantsToken_isRefused_andNothingIsWrittenToTheCallersTenant() {
        Agent owner = enroll(UUID.randomUUID());
        Agent foreign = enroll(UUID.randomUUID());
        CreateMaintenanceTokenResponse token = issue(owner, MaintenanceAction.UNINSTALL_AGENT);

        assertStatus(() -> consume(foreign, token.token()), HttpStatus.FORBIDDEN);
        assertThat(status(owner, token)).isEqualTo(MaintenanceTokenStatus.PENDING);
        assertThat(tokenEvents(owner.tenant(), token.tokenId())).contains("MAINTENANCE_TOKEN_DENIED_DEVICE_MISMATCH");
        assertThat(tokenEvents(foreign.tenant(), token.tokenId())).isEmpty();
    }

    @Test
    void aRevokedCertificateCannotConsume() {
        Agent agent = enroll(UUID.randomUUID());
        CreateMaintenanceTokenResponse token = issue(agent, MaintenanceAction.UNINSTALL_AGENT);
        new TransactionTemplate(txManager).executeWithoutResult(s -> certRepository.findAll().stream()
                .filter(c -> c.getDevice() != null && c.getDevice().getId().equals(agent.deviceId()))
                .forEach(c -> { c.setRevokedAt(Instant.now()); c.setRevokedReason("TEST_REVOKED"); certRepository.saveAndFlush(c); }));

        assertStatus(() -> consume(agent, token.token()), HttpStatus.UNAUTHORIZED);
        assertThat(status(agent, token)).isEqualTo(MaintenanceTokenStatus.PENDING);
    }

    @Test
    void aDecommissionedDeviceCannotConsume() {
        Agent agent = enroll(UUID.randomUUID());
        CreateMaintenanceTokenResponse token = issue(agent, MaintenanceAction.UNINSTALL_AGENT);
        EndpointDevice d = deviceRepository.findById(agent.deviceId()).orElseThrow();
        d.setStatus(DeviceStatus.DECOMMISSIONED);
        deviceRepository.saveAndFlush(d);

        assertStatus(() -> consume(agent, token.token()), HttpStatus.CONFLICT);
        assertThat(status(agent, token)).isEqualTo(MaintenanceTokenStatus.PENDING);
    }

    @Test
    void anotherCertificateWithTheSameSan_isNotTheEnrolledOne_andCannotConsume() {
        UUID guid = UUID.randomUUID();
        UUID tenant = UUID.randomUUID();
        X509Certificate enrolled = TestX509Certs.validClientCert(guid);
        UUID deviceId = certService.autoEnroll(enrolled, tenant, enrollRequest()).body().deviceId();
        Agent agent = new Agent(tenant, enrolled, deviceId);
        CreateMaintenanceTokenResponse token = issue(agent, MaintenanceAction.UNINSTALL_AGENT);
        Agent sameSanOtherCert = new Agent(tenant, TestX509Certs.validClientCert(guid), deviceId);

        assertStatus(() -> consume(sameSanOtherCert, token.token()), HttpStatus.UNAUTHORIZED);
        assertThat(status(agent, token)).isEqualTo(MaintenanceTokenStatus.PENDING);
    }

    /**
     * A rotation that commits between reading the certificate for authentication and checking the
     * presented certificate must not let one device's certificate consume another device's token.
     * The rotation is injected right after the authentication call returns, so the interleaving is
     * deterministic: at authentication time certificate A (device 1) is active; the presented
     * certificate B (same SAN) becomes active, bound to device 2, before the controller goes on.
     */
    @Test
    void aRotationBetweenAuthenticationAndTheCertificateCheck_cannotMixTwoCertificateRecords() throws Exception {
        UUID guid = UUID.randomUUID();
        UUID tenant = UUID.randomUUID();
        X509Certificate certA = TestX509Certs.validClientCert(guid);
        UUID device1 = certService.autoEnroll(certA, tenant, enrollRequest()).body().deviceId();
        CreateMaintenanceTokenResponse token = issue(new Agent(tenant, certA, device1), MaintenanceAction.UNINSTALL_AGENT);
        UUID device2 = enroll(tenant).deviceId();
        X509Certificate certB = TestX509Certs.validClientCert(guid);           // same SAN, other certificate

        Runnable rotateToDevice2 = () -> {
            certService.autoEnroll(certB, tenant, enrollRequest());             // B replaces A for this SAN
            new TransactionTemplate(txManager).executeWithoutResult(s -> {
                // device 2 gives up its own certificate (one active certificate per device) ...
                certRepository.findAll().stream()
                        .filter(c -> c.getDevice() != null && c.getDevice().getId().equals(device2) && c.getRevokedAt() == null)
                        .forEach(c -> { c.setRevokedAt(java.time.Instant.now()); c.setRevokedReason("TEST_MOVED");
                            certRepository.saveAndFlush(c); });
                // ... and certificate B, now active for this SAN, is bound to device 2
                certRepository.findAll().stream()
                        .filter(c -> c.getDevice() != null && c.getDevice().getId().equals(device1) && c.getRevokedAt() == null)
                        .forEach(c -> { c.setDevice(deviceRepository.getReferenceById(device2)); certRepository.saveAndFlush(c); });
            });
        };
        java.util.concurrent.atomic.AtomicBoolean rotated = new java.util.concurrent.atomic.AtomicBoolean();
        MachineCertAutoEnrollService hooked = org.mockito.Mockito.mock(MachineCertAutoEnrollService.class, invocation -> {
            Object result;
            try {
                result = invocation.getMethod().invoke(certService, invocation.getArguments());
            } catch (java.lang.reflect.InvocationTargetException ex) {
                throw ex.getCause();
            }
            if (invocation.getMethod().getName().startsWith("authenticateLifecycle") && rotated.compareAndSet(false, true)) {
                rotateToDevice2.run();
            }
            return result;
        });
        Object original = org.springframework.test.util.ReflectionTestUtils.getField(controller, "certService");
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "certService", hooked);
        try {
            assertStatus(() -> consume(new Agent(tenant, certB, device1), token.token()), HttpStatus.UNAUTHORIZED);
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(controller, "certService", original);
        }
        assertThat(tokenRepository.findByTenantIdAndId(tenant, token.tokenId()).orElseThrow().getStatus())
                .as("device 1's token is not consumed with device 2's certificate").isEqualTo(MaintenanceTokenStatus.PENDING);
        assertThat(tokenEvents(tenant, token.tokenId())).doesNotContain("MAINTENANCE_TOKEN_CONSUMED");
    }

    @Test
    void twoSimultaneousConsumes_exactlyOneWins() throws Exception {
        Agent agent = enroll(UUID.randomUUID());
        CreateMaintenanceTokenResponse token = issue(agent, MaintenanceAction.UNINSTALL_AGENT);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<Object>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> {
                    go.await(10, TimeUnit.SECONDS);
                    try {
                        return consume(agent, token.token());
                    } catch (ResponseStatusException ex) {
                        return ex;
                    }
                }));
            }
            go.countDown();
            List<Object> outcomes = new ArrayList<>();
            for (Future<Object> f : results) {
                outcomes.add(f.get(30, TimeUnit.SECONDS));
            }
            assertThat(outcomes).filteredOn(o -> o instanceof ResponseEntity).hasSize(1);
            assertThat(outcomes).filteredOn(o -> o instanceof ResponseStatusException).hasSize(1)
                    .allSatisfy(o -> assertThat(((ResponseStatusException) o).getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        } finally {
            pool.shutdownNow();
        }
        assertThat(status(agent, token)).isEqualTo(MaintenanceTokenStatus.CONSUMED);
        assertThat(tokenEvents(agent.tenant(), token.tokenId())).filteredOn("MAINTENANCE_TOKEN_CONSUMED"::equals).hasSize(1);
    }

    // ------------------------------------------------------------------ helpers

    private Agent enroll(UUID tenant) {
        X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());
        UUID deviceId = certService.autoEnroll(cert, tenant, enrollRequest()).body().deviceId();
        return new Agent(tenant, cert, deviceId);
    }

    private CreateMaintenanceTokenResponse issue(Agent agent, MaintenanceAction action) {
        return tokenService.createToken(new AdminTenantContext(agent.tenant(), "admin@example.com"), agent.deviceId(),
                new CreateMaintenanceTokenRequest(action, "mtls consume test", 15));
    }

    private ResponseEntity<ConsumeMaintenanceTokenResponse> consume(Agent agent, String plainToken) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/endpoint-agent/maintenance-tokens/consume");
        req.setAttribute(AgentMachineCertEnrollmentController.CERT_REQUEST_ATTRIBUTE, new X509Certificate[]{agent.cert()});
        req.addHeader(AgentMachineCertEnrollmentController.TENANT_HEADER, agent.tenant().toString());
        return controller.consume(req, new ConsumeMaintenanceTokenRequest(plainToken, "0.3.0"));
    }

    private static void assertStatus(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, HttpStatus expected) {
        assertThatThrownBy(call).isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(expected));
    }

    private MaintenanceTokenStatus status(Agent agent, CreateMaintenanceTokenResponse token) {
        return tokenRepository.findByTenantIdAndId(agent.tenant(), token.tokenId()).orElseThrow().getStatus();
    }

    private List<String> tokenEvents(UUID tenant, UUID tokenId) {
        return auditRepository.findByTenantIdAndEventHashIsNotNullOrderByOccurredAtAscIdAsc(tenant).stream()
                .filter(e -> e.getEventType().startsWith("MAINTENANCE_TOKEN_"))
                .filter(e -> tokenId.toString().equals(String.valueOf(e.getMetadata().get("tokenId"))))
                .map(EndpointAuditEvent::getEventType)
                .toList();
    }

    private static AutoEnrollmentRequest enrollRequest() {
        return new AutoEnrollmentRequest("fp-" + UUID.randomUUID(), "DESKTOP-" + UUID.randomUUID().toString().substring(0, 8), "windows", "10.0.26200", "26200",
                "acik.local", "amd64", "0.1.0", 1);
    }
}
