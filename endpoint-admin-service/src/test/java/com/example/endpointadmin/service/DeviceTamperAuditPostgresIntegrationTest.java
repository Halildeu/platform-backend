package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.AuditIntegrityVerifier;
import com.example.endpointadmin.audit.PgAdvisoryAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.dto.v1.admin.EndpointAuditEventDto;
import com.example.endpointadmin.dto.v1.agent.AutoEnrollmentRequest;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointAuditEvent;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.model.EndpointDeviceCredential;
import com.example.endpointadmin.model.OsType;
import com.example.endpointadmin.repository.EndpointAuditEventRepository;
import com.example.endpointadmin.repository.EndpointDeviceCredentialRepository;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointMachineCertRepository;
import com.example.endpointadmin.security.DeviceCredentialException;
import com.example.endpointadmin.security.DeviceCredentialRequest;
import com.example.endpointadmin.security.DeviceSecretProtector;
import com.example.endpointadmin.security.HmacDeviceCredentialProvider;
import com.example.endpointadmin.security.RevokedAgentAccessAuditor;
import com.example.endpointadmin.security.TestX509Certs;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * BE-014 (Z4 backend core) — heartbeat-loss transitions and access attempts with a
 * known but revoked agent identity are written to the tenant's audit chain, on a
 * real PostgreSQL engine. Every call runs in its own committed transaction, as in
 * production (the reconciler is a scheduled job, the identity checks run per request).
 *
 * <p>The reconciler is global (all tenants), so each test uses its own tenant and
 * asserts per device; devices left by other tests are simply demoted as well.
 */
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
        TimeConfig.class,
        StaleDeviceReconciler.class,
        EndpointAuditService.class,
        PgAdvisoryAuditChainLock.class,
        AuditIntegrityVerifier.class,
        HmacDeviceCredentialProvider.class,
        RevokedAgentAccessAuditor.class,
        MachineCertAutoEnrollService.class
})
class DeviceTamperAuditPostgresIntegrationTest {

    private static final String SCHEMA = "endpoint_admin_service";
    private static final String STALE = "DEVICE_HEARTBEAT_STALE";
    private static final String LOST = "DEVICE_HEARTBEAT_LOST";
    private static final String REVOKED = "AGENT_REVOKED_ACCESS_ATTEMPT";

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
    }

    @Autowired
    private StaleDeviceReconciler reconciler;

    @Autowired
    private HmacDeviceCredentialProvider hmacProvider;

    @Autowired
    private MachineCertAutoEnrollService certService;

    @MockitoSpyBean
    private EndpointAuditService auditService;

    @MockitoBean
    private DeviceSecretProtector secretProtector;

    @Autowired
    private EndpointDeviceRepository deviceRepository;

    @Autowired
    private EndpointDeviceCredentialRepository credentialRepository;

    @Autowired
    private EndpointMachineCertRepository certRepository;

    @Autowired
    private EndpointAuditEventRepository auditRepository;

    @Autowired
    private AuditIntegrityVerifier verifier;

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private RevokedAgentAccessAuditor revokedAccessAuditor;

    // ------------------------------------------------------------------ B1 heartbeat loss

    @Test
    void heartbeatLoss_eachRealTransitionIsAuditedOnce_andARerunAddsNothing() {
        UUID tenant = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        EndpointDevice staleSoon = saveDevice(tenant, DeviceStatus.ONLINE, ago(10));
        EndpointDevice lostSoon = saveDevice(tenant, DeviceStatus.STALE, ago(40));
        EndpointDevice fresh = saveDevice(tenant, DeviceStatus.ONLINE, ago(1));
        EndpointDevice decommissioned = saveDevice(tenant, DeviceStatus.DECOMMISSIONED, ago(120));
        EndpointDevice otherTenants = saveDevice(other, DeviceStatus.ONLINE, ago(10));

        reconciler.reconcile();

        assertThat(status(staleSoon)).isEqualTo(DeviceStatus.STALE);
        assertThat(status(lostSoon)).isEqualTo(DeviceStatus.OFFLINE);
        assertThat(status(fresh)).isEqualTo(DeviceStatus.ONLINE);
        assertThat(status(decommissioned)).isEqualTo(DeviceStatus.DECOMMISSIONED);
        assertThat(events(tenant, staleSoon, STALE)).hasSize(1);
        assertThat(events(tenant, lostSoon, LOST)).hasSize(1);
        assertThat(events(tenant, fresh, null)).isEmpty();
        assertThat(events(tenant, decommissioned, null)).isEmpty();
        assertThat(events(other, otherTenants, STALE)).as("audited in its own tenant only").hasSize(1);
        assertThat(events(tenant, otherTenants, null)).isEmpty();

        EndpointAuditEvent e = events(tenant, lostSoon, LOST).get(0);
        assertThat(e.getMetadata()).containsEntry("fromStatus", "STALE").containsEntry("toStatus", "OFFLINE");
        assertThat(e.getMetadata().get("lastSeenAt")).isInstanceOf(String.class);
        assertThat(e.getBeforeState()).containsEntry("status", "STALE");
        assertThat(e.getAfterState()).containsEntry("status", "OFFLINE");

        reconciler.reconcile();
        assertThat(events(tenant, staleSoon, STALE)).as("no duplicate on a rerun").hasSize(1);
        assertThat(events(tenant, lostSoon, LOST)).hasSize(1);
        AuditIntegrityVerifier.Result chain = verifier.verifyTenant(tenant);
        assertThat(chain.valid()).as(chain.message()).isTrue();
    }

    @Test
    void heartbeatLoss_aDeviceFirstGoesStaleThenLost_oneEventPerStep() {
        UUID tenant = UUID.randomUUID();
        EndpointDevice d = saveDevice(tenant, DeviceStatus.ONLINE, ago(45));

        reconciler.reconcile();
        assertThat(status(d)).as("dwells in STALE for one run").isEqualTo(DeviceStatus.STALE);
        reconciler.reconcile();
        assertThat(status(d)).isEqualTo(DeviceStatus.OFFLINE);

        assertThat(events(tenant, d, STALE)).hasSize(1);
        assertThat(events(tenant, d, LOST)).hasSize(1);
    }

    @Test
    void heartbeatLoss_aPollThatWinsTheRowLeavesNoTransitionAndNoAudit() throws Exception {
        UUID tenant = UUID.randomUUID();
        EndpointDevice d = saveDevice(tenant, DeviceStatus.ONLINE, ago(10));
        TransactionTemplate tx = new TransactionTemplate(txManager);
        CountDownLatch polled = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // the machine-cert poll (gitops#2802) holds the refreshed row until released
            Future<?> poll = pool.submit(() -> tx.executeWithoutResult(s -> {
                Instant now = Instant.now();
                assertThat(deviceRepository.refreshLivenessFromPoll(d.getId(), now, now.minusSeconds(15),
                        DeviceStatus.ONLINE, List.of(DeviceStatus.ONLINE, DeviceStatus.STALE, DeviceStatus.OFFLINE)))
                        .isEqualTo(1);
                polled.countDown();
                await(release);
            }));
            assertThat(polled.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> run = pool.submit(() -> reconciler.reconcile());
            Thread.sleep(1_000);
            assertThat(run.isDone()).as("the reconciler waits for the poll's row").isFalse();
            release.countDown();
            poll.get(30, TimeUnit.SECONDS);
            run.get(30, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(status(d)).isEqualTo(DeviceStatus.ONLINE);
        assertThat(events(tenant, d, null)).as("no audit without a transition").isEmpty();
    }

    @Test
    void heartbeatLoss_aFailedAuditRollsTheTransitionBack_andTheRetryAuditsOnce() {
        UUID tenant = UUID.randomUUID();
        UUID healthy = UUID.randomUUID();
        EndpointDevice d = saveDevice(tenant, DeviceStatus.ONLINE, ago(10));
        EndpointDevice h = saveDevice(healthy, DeviceStatus.ONLINE, ago(10));
        // first write for this tenant fails, every later one is the real write (stubbed inside a
        // transaction because the audit service requires one)
        new TransactionTemplate(txManager).executeWithoutResult(s -> doThrow(new IllegalStateException("audit unavailable"))
                .doCallRealMethod().when(auditService)
                .record(eq(tenant), any(), any(), eq(STALE), any(), any(), any(), any(), any(), any()));

        reconciler.reconcile();
        assertThat(status(d)).as("no transition without its audit").isEqualTo(DeviceStatus.ONLINE);
        assertThat(events(tenant, d, null)).isEmpty();
        assertThat(status(h)).as("other devices are not held back").isEqualTo(DeviceStatus.STALE);
        assertThat(events(healthy, h, STALE)).hasSize(1);

        reconciler.reconcile();
        assertThat(status(d)).isEqualTo(DeviceStatus.STALE);
        assertThat(events(tenant, d, STALE)).hasSize(1);
        AuditIntegrityVerifier.Result chain = verifier.verifyTenant(tenant);
        assertThat(chain.valid()).as(chain.message()).isTrue();
    }

    // ------------------------------------------------------------------ B3 revoked identity

    @Test
    void revokedAgent_aDecommissionedDevicesCredentialIsRejectedAsBefore_andAuditedOncePerWindow() throws Throwable {
        UUID tenant = UUID.randomUUID();
        EndpointDevice d = saveDevice(tenant, DeviceStatus.DECOMMISSIONED, ago(1));
        String keyId = saveCredential(d, true);

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> inRequest(() -> hmacProvider.authenticate(request(keyId))))
                    .isInstanceOf(DeviceCredentialException.class)
                    .satisfies(ex -> assertThat(((DeviceCredentialException) ex).getErrorCode())
                            .isEqualTo("DEVICE_DECOMMISSIONED"));
        }
        List<EndpointAuditEvent> attempts = events(tenant, d, REVOKED);
        assertThat(attempts).as("one event per device per window, not per request").hasSize(1);
        EndpointAuditEvent e = attempts.get(0);
        assertThat(e.getMetadata()).containsEntry("channel", "hmac").containsEntry("reason", "DEVICE_DECOMMISSIONED");
        String all = e.getMetadata() + " " + e.getPerformedBySubject() + " " + e.getCorrelationId();
        assertThat(all).as("no credential material in the audit").doesNotContain(keyId).doesNotContain("sig-").doesNotContain("nonce-");
        AuditIntegrityVerifier.Result chain = verifier.verifyTenant(tenant);
        assertThat(chain.valid()).as(chain.message()).isTrue();
    }

    @Test
    void revokedAgent_anInactiveCredentialIsRejectedAsBefore_andAudited() throws Throwable {
        UUID tenant = UUID.randomUUID();
        EndpointDevice d = saveDevice(tenant, DeviceStatus.ONLINE, ago(1));
        String keyId = saveCredential(d, false);

        assertThatThrownBy(() -> inRequest(() -> hmacProvider.authenticate(request(keyId))))
                .isInstanceOf(DeviceCredentialException.class)
                .satisfies(ex -> assertThat(((DeviceCredentialException) ex).getErrorCode())
                        .isEqualTo("DEVICE_CREDENTIAL_NOT_FOUND"));
        assertThat(events(tenant, d, REVOKED)).hasSize(1)
                .allSatisfy(e -> assertThat(e.getMetadata()).containsEntry("reason", "CREDENTIAL_INACTIVE"));
    }

    @Test
    void revokedAgent_unknownCredentialsAndActiveDevicesAreNotAudited() throws Throwable {
        UUID tenant = UUID.randomUUID();
        EndpointDevice active = saveDevice(tenant, DeviceStatus.ONLINE, ago(1));
        String keyId = saveCredential(active, true);
        org.mockito.Mockito.when(secretProtector.reveal(any())).thenReturn("not-the-signing-secret");

        assertThatThrownBy(() -> inRequest(() -> hmacProvider.authenticate(request("unknown-" + UUID.randomUUID()))))
                .isInstanceOf(DeviceCredentialException.class)
                .satisfies(ex -> assertThat(((DeviceCredentialException) ex).getErrorCode())
                        .isEqualTo("DEVICE_CREDENTIAL_NOT_FOUND"));
        assertThatThrownBy(() -> inRequest(() -> hmacProvider.authenticate(request(keyId))))
                .isInstanceOf(DeviceCredentialException.class)
                .satisfies(ex -> assertThat(((DeviceCredentialException) ex).getErrorCode())
                        .isEqualTo("DEVICE_SIGNATURE_INVALID"));
        assertThat(auditRepository.findByTenantIdAndEventHashIsNotNullOrderByOccurredAtAscIdAsc(tenant))
                .extracting(EndpointAuditEvent::getEventType).doesNotContain(REVOKED);
    }

    @Test
    void revokedAgent_machineCertOfADecommissionedDevice_andARevokedCert_areRejectedAsBefore_andAudited() throws Throwable {
        UUID tenant = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());
        var enrolled = certService.autoEnroll(cert, tenant, enrollRequest("fp-" + UUID.randomUUID()));
        UUID deviceId = enrolled.body().deviceId();
        EndpointDevice d = deviceRepository.findById(deviceId).orElseThrow();
        d.setStatus(DeviceStatus.DECOMMISSIONED);
        deviceRepository.saveAndFlush(d);

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> inRequest(() -> certService.authenticateLifecycle(cert, tenant)))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        }
        assertThat(events(tenant, d, REVOKED)).hasSize(1)
                .allSatisfy(e -> assertThat(e.getMetadata())
                        .containsEntry("channel", "machine-cert").containsEntry("reason", "DEVICE_DECOMMISSIONED"));

        UUID tenant2 = UUID.randomUUID();
        X509Certificate cert2 = TestX509Certs.validClientCert(UUID.randomUUID());
        var enrolled2 = certService.autoEnroll(cert2, tenant2, enrollRequest("fp-" + UUID.randomUUID()));
        EndpointDevice d2 = deviceRepository.findById(enrolled2.body().deviceId()).orElseThrow();
        new TransactionTemplate(txManager).executeWithoutResult(s -> certRepository.findAll().stream()
                .filter(c -> c.getDevice() != null && c.getDevice().getId().equals(d2.getId()))
                .forEach(c -> { c.setRevokedAt(Instant.now()); c.setRevokedReason("TEST_REVOKED"); certRepository.saveAndFlush(c); }));
        assertThatThrownBy(() -> inRequest(() -> certService.authenticateLifecycle(cert2, tenant2)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThat(events(tenant2, d2, REVOKED)).hasSize(1)
                .allSatisfy(e -> assertThat(e.getMetadata()).containsEntry("reason", "MACHINE_CERT_REVOKED"));
    }

    // ------------------------------------------------------------------ B5 listing and filtering

    @Test
    void auditList_filtersTheNewEventTypes_perTenantAndDevice() throws Throwable {
        UUID tenant = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        EndpointDevice lost = saveDevice(tenant, DeviceStatus.STALE, ago(40));
        EndpointDevice stale = saveDevice(tenant, DeviceStatus.ONLINE, ago(10));
        EndpointDevice revoked = saveDevice(tenant, DeviceStatus.DECOMMISSIONED, ago(1));
        String keyId = saveCredential(revoked, true);
        EndpointDevice foreign = saveDevice(other, DeviceStatus.STALE, ago(40));
        reconciler.reconcile();
        assertThatThrownBy(() -> inRequest(() -> hmacProvider.authenticate(request(keyId)))).isInstanceOf(DeviceCredentialException.class);

        List<EndpointAuditEventDto> lostList = auditService.listEvents(tenant, null, null, LOST, 50);
        assertThat(lostList).extracting(EndpointAuditEventDto::deviceId).contains(lost.getId()).doesNotContain(foreign.getId());
        assertThat(lostList).allSatisfy(x -> assertThat(x.tenantId()).isEqualTo(tenant));
        assertThat(auditService.listEvents(tenant, stale.getId(), null, STALE, 50)).hasSize(1);
        assertThat(auditService.listEvents(tenant, revoked.getId(), null, REVOKED, 50)).hasSize(1);
        assertThat(auditService.listEvents(other, null, null, REVOKED, 50)).isEmpty();
        assertThat(auditService.listEvents(other, foreign.getId(), null, LOST, 50)).hasSize(1);
    }


    /**
     * Runs an authentication call the way a request does: inside a request context, then lets the
     * request-end audit step write what the call marked (the production filter does the same).
     */
    private void inRequest(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) throws Throwable {
        org.springframework.mock.web.MockHttpServletRequest req = new org.springframework.mock.web.MockHttpServletRequest();
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(req));
        try {
            call.call();
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            revokedAccessAuditor.writePending(req);
        }
    }

    private void revokeCertsOf(UUID deviceId) {
        new TransactionTemplate(txManager).executeWithoutResult(s -> certRepository.findAll().stream()
                .filter(c -> c.getDevice() != null && c.getDevice().getId().equals(deviceId) && c.getRevokedAt() == null)
                .forEach(c -> { c.setRevokedAt(Instant.now()); c.setRevokedReason("TEST_REVOKED"); certRepository.saveAndFlush(c); }));
    }

    private List<EndpointAuditEvent> revokedEventsAnywhere(EndpointDevice d) {
        return auditRepository.findAll().stream()
                .filter(e -> REVOKED.equals(e.getEventType()))
                .filter(e -> e.getDevice() != null && d.getId().equals(e.getDevice().getId()))
                .toList();
    }

    // ------------------------------------------------------------------ B3 r2: presented certificate binding (P2-1)

    @Test
    void revokedCert_sameSanOnTwoDevices_theEventGoesToThePresentedCertsDevice() throws Throwable {
        UUID tenant = UUID.randomUUID();
        UUID guid = UUID.randomUUID();
        X509Certificate certA = TestX509Certs.validClientCert(guid);
        EndpointDevice a = deviceRepository.findById(certService.autoEnroll(certA, tenant,
                enrollRequest("fp-a-" + UUID.randomUUID())).body().deviceId()).orElseThrow();
        revokeCertsOf(a.getId());
        X509Certificate certB = TestX509Certs.validClientCert(guid);           // same SAN, other cert
        certService.autoEnroll(certB, tenant, enrollRequest("fp-b-" + UUID.randomUUID()));   // re-enrolls on A
        EndpointDevice b = saveDevice(tenant, DeviceStatus.ONLINE, ago(1));
        // move certificate B (the active one of this SAN) to a second device of the same tenant
        new TransactionTemplate(txManager).executeWithoutResult(s -> certRepository.findAll().stream()
                .filter(c -> c.getDevice() != null && c.getDevice().getId().equals(a.getId()) && c.getRevokedAt() == null)
                .forEach(c -> { c.setDevice(deviceRepository.getReferenceById(b.getId())); certRepository.saveAndFlush(c); }));
        Thread.sleep(5);
        revokeCertsOf(b.getId());                                               // B is the latest revoked

        assertThatThrownBy(() -> inRequest(() -> certService.authenticateLifecycle(certA, tenant)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));

        assertThat(revokedEventsAnywhere(a)).as("the presented (revoked) certificate's device").hasSize(1);
        assertThat(revokedEventsAnywhere(b)).as("never the other certificate with the same SAN").isEmpty();
    }

    @Test
    void revokedCert_anUnknownCertWithAKnownSan_isRejectedAsBefore_andNotAudited() throws Throwable {
        UUID tenant = UUID.randomUUID();
        UUID guid = UUID.randomUUID();
        X509Certificate enrolledCert = TestX509Certs.validClientCert(guid);
        EndpointDevice d = deviceRepository.findById(certService.autoEnroll(enrolledCert, tenant,
                enrollRequest("fp-" + UUID.randomUUID())).body().deviceId()).orElseThrow();
        revokeCertsOf(d.getId());
        X509Certificate neverEnrolled = TestX509Certs.validClientCert(guid);    // same SAN, unknown cert

        assertThatThrownBy(() -> inRequest(() -> certService.authenticateLifecycle(neverEnrolled, tenant)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThat(revokedEventsAnywhere(d)).as("no device is credited with an unknown certificate").isEmpty();
    }

    @Test
    void decommissionedDevice_anUnknownCertWithItsSan_isRejectedAsBefore_andNotAudited() throws Throwable {
        UUID tenant = UUID.randomUUID();
        UUID guid = UUID.randomUUID();
        X509Certificate enrolledCert = TestX509Certs.validClientCert(guid);
        EndpointDevice d = deviceRepository.findById(certService.autoEnroll(enrolledCert, tenant,
                enrollRequest("fp-" + UUID.randomUUID())).body().deviceId()).orElseThrow();
        d.setStatus(DeviceStatus.DECOMMISSIONED);
        deviceRepository.saveAndFlush(d);
        X509Certificate neverEnrolled = TestX509Certs.validClientCert(guid);    // same SAN, unknown cert

        assertThatThrownBy(() -> inRequest(() -> certService.authenticateLifecycle(neverEnrolled, tenant)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(revokedEventsAnywhere(d)).as("no device is credited with an unknown certificate").isEmpty();

        // the device's own enrolled certificate is still audited
        assertThatThrownBy(() -> inRequest(() -> certService.authenticateLifecycle(enrolledCert, tenant)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(events(tenant, d, REVOKED)).hasSize(1)
                .allSatisfy(e -> assertThat(e.getMetadata()).containsEntry("reason", "DEVICE_DECOMMISSIONED"));
    }

    @Test
    void revokedCert_inconsistentTenants_areRejectedAsBefore_andNotAudited() throws Throwable {
        // (1) the request tenant differs from the certificate's tenant
        UUID tenant = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());
        EndpointDevice d = deviceRepository.findById(certService.autoEnroll(cert, tenant,
                enrollRequest("fp-" + UUID.randomUUID())).body().deviceId()).orElseThrow();
        revokeCertsOf(d.getId());
        UUID otherTenant = UUID.randomUUID();
        assertThatThrownBy(() -> inRequest(() -> certService.authenticateLifecycle(cert, otherTenant)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThat(revokedEventsAnywhere(d)).isEmpty();

        // (2) the revoked certificate's device now belongs to another tenant (inconsistent link)
        UUID tenant2 = UUID.randomUUID();
        X509Certificate cert2 = TestX509Certs.validClientCert(UUID.randomUUID());
        EndpointDevice d2 = deviceRepository.findById(certService.autoEnroll(cert2, tenant2,
                enrollRequest("fp-" + UUID.randomUUID())).body().deviceId()).orElseThrow();
        revokeCertsOf(d2.getId());
        UUID moved = UUID.randomUUID();
        d2.setTenantId(moved);
        d2.setOrgId(moved);
        deviceRepository.saveAndFlush(d2);
        assertThatThrownBy(() -> inRequest(() -> certService.authenticateLifecycle(cert2, tenant2)))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThat(revokedEventsAnywhere(d2)).isEmpty();
    }

    // ------------------------------------------------------------------ helpers

    private static Instant ago(int minutes) {
        return Instant.now().minus(Duration.ofMinutes(minutes));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private EndpointDevice saveDevice(UUID tenant, DeviceStatus status, Instant lastSeenAt) {
        EndpointDevice device = new EndpointDevice();
        device.setTenantId(tenant);
        device.setHostname("PC-" + UUID.randomUUID());
        device.setOsType(OsType.WINDOWS);
        device.setOsVersion("Windows 11");
        device.setAgentVersion("0.3.0");
        device.setMachineFingerprint("fp-" + UUID.randomUUID());
        device.setDomainName("corp.local");
        device.setStatus(status);
        device.setLastSeenAt(lastSeenAt);
        return deviceRepository.saveAndFlush(device);
    }

    private String saveCredential(EndpointDevice device, boolean active) {
        EndpointDeviceCredential c = new EndpointDeviceCredential();
        c.setDevice(device);
        String keyId = "kid-" + UUID.randomUUID();
        c.setCredentialKeyId(keyId);
        c.setEncryptedSecret("ciphertext-not-used");
        c.setActive(active);
        credentialRepository.saveAndFlush(c);
        return keyId;
    }

    private static DeviceCredentialRequest request(String keyId) {
        return new DeviceCredentialRequest(null, keyId, "sig-" + UUID.randomUUID(), Instant.now(),
                "nonce-" + UUID.randomUUID(), "POST\n/api/v1/agent/heartbeat\n\n");
    }

    private static AutoEnrollmentRequest enrollRequest(String fingerprint) {
        return new AutoEnrollmentRequest(fingerprint, "DESKTOP-TEST", "windows", "10.0.26200", "26200",
                "acik.local", "amd64", "0.1.0", 1);
    }

    private DeviceStatus status(EndpointDevice d) {
        return deviceRepository.findById(d.getId()).orElseThrow().getStatus();
    }

    private List<EndpointAuditEvent> events(UUID tenant, EndpointDevice d, String type) {
        return auditRepository.findByTenantIdAndEventHashIsNotNullOrderByOccurredAtAscIdAsc(tenant).stream()
                .filter(e -> e.getDevice() != null && d.getId().equals(e.getDevice().getId()))
                .filter(e -> type == null || type.equals(e.getEventType()))
                .toList();
    }
}
