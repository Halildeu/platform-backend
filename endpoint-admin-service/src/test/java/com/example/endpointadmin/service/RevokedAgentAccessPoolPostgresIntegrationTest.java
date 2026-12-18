package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.PgAdvisoryAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointAuditEvent;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.model.EndpointDeviceCredential;
import com.example.endpointadmin.model.OsType;
import com.example.endpointadmin.repository.EndpointAuditEventRepository;
import com.example.endpointadmin.repository.EndpointDeviceCredentialRepository;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.security.DeviceCredentialException;
import com.example.endpointadmin.security.DeviceCredentialRequest;
import com.example.endpointadmin.security.DeviceSecretProtector;
import com.example.endpointadmin.security.HmacDeviceCredentialProvider;
import com.example.endpointadmin.security.RevokedAgentAccessAuditor;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * BE-014 B3 r2 — the revoked-identity audit must never ask for a second pooled connection while the
 * authentication transaction still holds one. Real PostgreSQL, a pool of
 * {@value #POOL} connections and a short connection timeout.
 *
 * <p>Each simulated request holds its connection for the authentication work (barrier: every
 * connection of the pool is taken at once), is rejected, then runs the request-end audit step, as
 * the production filter does. Measured per scenario: rejections, events written, time per request
 * and threads still waiting for a connection.
 */
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
        TimeConfig.class,
        EndpointAuditService.class,
        PgAdvisoryAuditChainLock.class,
        HmacDeviceCredentialProvider.class,
        RevokedAgentAccessAuditor.class
})
class RevokedAgentAccessPoolPostgresIntegrationTest {

    private static final String SCHEMA = "endpoint_admin_service";
    private static final int POOL = 4;
    private static final long CONNECTION_TIMEOUT_MS = 1_500;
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
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> String.valueOf(POOL));
        registry.add("spring.datasource.hikari.connection-timeout", () -> String.valueOf(CONNECTION_TIMEOUT_MS));
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.default-schema", () -> SCHEMA);
        registry.add("spring.flyway.schemas", () -> SCHEMA);
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @Autowired
    private HmacDeviceCredentialProvider hmacProvider;

    @Autowired
    private RevokedAgentAccessAuditor auditor;

    @MockitoSpyBean
    private EndpointAuditService auditService;

    @MockitoBean
    private DeviceSecretProtector secretProtector;

    @Autowired
    private EndpointDeviceRepository deviceRepository;

    @Autowired
    private EndpointDeviceCredentialRepository credentialRepository;

    @Autowired
    private EndpointAuditEventRepository auditRepository;

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private DataSource dataSource;

    @Test
    void asManyRevokedAttemptsAsThePoolHas_atOnce_areAllAudited_andNoneWaitsForAConnection() throws Exception {
        List<String> keys = new ArrayList<>();
        List<EndpointDevice> devices = new ArrayList<>();
        for (int i = 0; i < POOL; i++) {
            EndpointDevice d = saveDecommissioned(UUID.randomUUID());
            devices.add(d);
            keys.add(saveCredential(d));
        }

        List<Result> results = runConcurrently(keys, true);

        assertThat(results).as("every request is rejected exactly as before")
                .allSatisfy(r -> assertThat(r.errorCode()).isEqualTo("DEVICE_DECOMMISSIONED"));
        assertThat(results).as("no request waits for a connection timeout")
                .allSatisfy(r -> assertThat(r.millis()).isLessThan(CONNECTION_TIMEOUT_MS));
        for (EndpointDevice d : devices) {
            assertThat(events(d)).as("first attempt of each device audited").hasSize(1);
        }
        assertThat(waitingForConnection()).isZero();
    }

    @Test
    void twiceThePoolSize_atOnce_allAudited() throws Exception {
        List<String> keys = new ArrayList<>();
        List<EndpointDevice> devices = new ArrayList<>();
        for (int i = 0; i < 2 * POOL; i++) {
            EndpointDevice d = saveDecommissioned(UUID.randomUUID());
            devices.add(d);
            keys.add(saveCredential(d));
        }

        List<Result> results = runConcurrently(keys, false);

        assertThat(results).allSatisfy(r -> assertThat(r.errorCode()).isEqualTo("DEVICE_DECOMMISSIONED"));
        assertThat(devices.stream().mapToInt(d -> events(d).size()).sum()).isEqualTo(2 * POOL);
        assertThat(waitingForConnection()).isZero();
    }

    @Test
    void theSameDeviceAtOnce_isAuditedOnce() throws Exception {
        EndpointDevice d = saveDecommissioned(UUID.randomUUID());
        String key = saveCredential(d);
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < POOL; i++) {
            keys.add(key);
        }

        List<Result> results = runConcurrently(keys, true);

        assertThat(results).allSatisfy(r -> assertThat(r.errorCode()).isEqualTo("DEVICE_DECOMMISSIONED"));
        assertThat(events(d)).as("one event per device per window").hasSize(1);
    }

    @Test
    void aFailingAuditWrite_leavesTheRejectionUnchanged() throws Exception {
        UUID tenant = UUID.randomUUID();
        EndpointDevice d = saveDecommissioned(tenant);
        String key = saveCredential(d);
        new TransactionTemplate(txManager).executeWithoutResult(s -> doThrow(new IllegalStateException("audit down"))
                .when(auditService).record(eq(tenant), any(), any(), eq(REVOKED), any(), any(), any(), any(), any(), any()));

        List<Result> results = runConcurrently(List.of(key), false);

        assertThat(results).singleElement().satisfies(r -> assertThat(r.errorCode()).isEqualTo("DEVICE_DECOMMISSIONED"));
        assertThat(events(d)).isEmpty();
    }

    // ------------------------------------------------------------------ helpers

    private record Result(String errorCode, long millis) {
    }

    /**
     * One request per key, concurrently. With {@code holdPool}, every request first takes a pooled
     * connection for its authentication transaction and all wait until the whole pool is taken.
     */
    private List<Result> runConcurrently(List<String> keys, boolean holdPool) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(keys.size());
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        TransactionTemplate tx = new TransactionTemplate(txManager);
        ExecutorService pool = Executors.newFixedThreadPool(keys.size());
        try {
            List<Future<Result>> futures = new ArrayList<>();
            for (String key : keys) {
                futures.add(pool.submit(() -> {
                    MockHttpServletRequest req = new MockHttpServletRequest();
                    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
                    long t0 = System.nanoTime();
                    String code = "NONE";
                    try {
                        tx.executeWithoutResult(s -> {
                            if (holdPool) {
                                jdbc.queryForObject("select 1", Integer.class);   // this request's connection
                                await(barrier);
                            }
                            hmacProvider.authenticate(request(key));
                        });
                    } catch (DeviceCredentialException ex) {
                        code = ex.getErrorCode();
                    } finally {
                        RequestContextHolder.resetRequestAttributes();
                        auditor.writePending(req);                                  // request-end step
                    }
                    return new Result(code, (System.nanoTime() - t0) / 1_000_000);
                }));
            }
            List<Result> results = new ArrayList<>();
            for (Future<Result> f : futures) {
                results.add(f.get(60, TimeUnit.SECONDS));
            }
            // measurement line, kept in the surefire output as evidence
            System.out.println("POOL-MEASURE pool=" + POOL + " requests=" + keys.size() + " holdPool=" + holdPool
                    + " maxMillis=" + results.stream().mapToLong(Result::millis).max().orElse(0)
                    + " codes=" + results.stream().map(Result::errorCode).distinct().toList());
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int waitingForConnection() throws java.sql.SQLException {
        return dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().getThreadsAwaitingConnection();
    }

    private EndpointDevice saveDecommissioned(UUID tenant) {
        EndpointDevice device = new EndpointDevice();
        device.setTenantId(tenant);
        device.setHostname("PC-" + UUID.randomUUID());
        device.setOsType(OsType.WINDOWS);
        device.setOsVersion("Windows 11");
        device.setAgentVersion("0.3.0");
        device.setMachineFingerprint("fp-" + UUID.randomUUID());
        device.setDomainName("corp.local");
        device.setStatus(DeviceStatus.DECOMMISSIONED);
        device.setLastSeenAt(Instant.now());
        return deviceRepository.saveAndFlush(device);
    }

    private String saveCredential(EndpointDevice device) {
        EndpointDeviceCredential c = new EndpointDeviceCredential();
        c.setDevice(device);
        String keyId = "kid-" + UUID.randomUUID();
        c.setCredentialKeyId(keyId);
        c.setEncryptedSecret("ciphertext-not-used");
        c.setActive(true);
        credentialRepository.saveAndFlush(c);
        return keyId;
    }

    private static DeviceCredentialRequest request(String keyId) {
        return new DeviceCredentialRequest(null, keyId, "sig-" + UUID.randomUUID(), Instant.now(),
                "nonce-" + UUID.randomUUID(), "POST\n/api/v1/agent/heartbeat\n\n");
    }

    private List<EndpointAuditEvent> events(EndpointDevice d) {
        return auditRepository.findByTenantIdAndEventHashIsNotNullOrderByOccurredAtAscIdAsc(d.getTenantId()).stream()
                .filter(e -> REVOKED.equals(e.getEventType()))
                .filter(e -> e.getDevice() != null && d.getId().equals(e.getDevice().getId()))
                .toList();
    }
}
