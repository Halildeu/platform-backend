package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.PgAdvisoryAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.dto.v1.agent.AgentHeartbeatRequest;
import com.example.endpointadmin.model.OsType;
import com.example.endpointadmin.security.DeviceCredentialResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * platform-backend#1206 against real PostgreSQL + Flyway: a committed heartbeat
 * of a device with no inventory queues exactly one full COLLECT_INVENTORY, the
 * AFTER_COMMIT listener runs its own transaction, retries follow the backoff,
 * everything stops once a snapshot exists, and concurrent callers cannot queue
 * a duplicate.
 */
@Testcontainers
// Each test re-evaluates the same device on purpose, so the listener's per-device
// recheck interval (fairness under load) is switched off here.
@DataJpaTest(properties = "endpoint-admin.commands.auto-initial-inventory.recheck-interval=PT0S")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
        TimeConfig.class,
        EndpointHeartbeatService.class,
        InitialInventoryAutoCollectService.class,
        InitialInventoryAutoCollectListener.class,
        EndpointAuditService.class,
        PgAdvisoryAuditChainLock.class
})
class InitialInventoryAutoCollectPostgresIntegrationTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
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
        registry.add("spring.flyway.default-schema", () -> "public");
        registry.add("spring.flyway.schemas", () -> "public");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "public");
    }

    private static final UUID TENANT = UUID.fromString("aaaaaaaa-1206-1206-1206-aaaaaaaaaaaa");
    private static final List<String> COLLECT_CAPABLE = List.of("COLLECT_INVENTORY", "LIST_LOCAL_USERS");

    @Autowired private EndpointHeartbeatService heartbeatService;
    @Autowired private InitialInventoryAutoCollectService autoCollectService;
    @Autowired private InitialInventoryAutoCollectListener autoCollectListener;
    @Autowired private com.example.endpointadmin.repository.EndpointCommandRepository commandRepository;
    @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void firstHeartbeatQueuesOneFullCollect_andLaterHeartbeatsDoNotDuplicateIt() {
        UUID deviceId = seedDevice();

        heartbeat(deviceId, COLLECT_CAPABLE);
        heartbeat(deviceId, COLLECT_CAPABLE);
        heartbeat(deviceId, COLLECT_CAPABLE);

        List<Map<String, Object>> collects = collects(deviceId);
        assertThat(collects).hasSize(1);
        Map<String, Object> collect = collects.get(0);
        assertThat(collect.get("status")).isEqualTo("QUEUED");
        assertThat(collect.get("approval_status")).isEqualTo("NOT_REQUIRED");
        assertThat(collect.get("issued_by_subject")).isEqualTo("system:auto-initial-inventory");
        assertThat(collect.get("idempotency_key")).isEqualTo("auto-initial-inventory:" + deviceId + ":0");
        assertThat(collect.get("expires_at")).isNull();
        assertThat((String) collect.get("payload"))
                .contains("\"includeSoftware\": true", "\"includeHardware\": true",
                        "\"includeDeviceHealth\": true", "\"includeOutdatedSoftware\": true",
                        "\"includeHotfixPosture\": true", "\"includeDiagnostics\": true",
                        "\"includeServices\": true", "\"includeStartupExposure\": true",
                        "\"includeAppControl\": true", "\"includeSecurityNetwork\": true",
                        "\"includeWinGetEgress\": true");

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM endpoint_audit_events WHERE command_id = ? "
                        + "AND action = 'AUTO_INITIAL_INVENTORY' "
                        + "AND performed_by_subject = 'system:auto-initial-inventory'",
                Integer.class, collect.get("id"))).isEqualTo(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aDeviceWhoseInventoryAlreadyReachedTheSystemIsLeftAlone() {
        UUID deviceId = seedDevice();
        seedSnapshot(deviceId);

        heartbeat(deviceId, COLLECT_CAPABLE);

        assertThat(collects(deviceId)).isEmpty();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void anAgentThatCannotCollectIsLeftAlone() {
        UUID deviceId = seedDevice();

        heartbeat(deviceId, List.of("LIST_LOCAL_USERS"));

        assertThat(collects(deviceId)).isEmpty();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aFailedCollectIsRetriedAfterTheBackoff_untilTheFirstSnapshotLands() {
        UUID deviceId = seedDevice();
        heartbeat(deviceId, COLLECT_CAPABLE);
        UUID first = (UUID) collects(deviceId).get(0).get("id");

        settle(first, "FAILED", Duration.ofMinutes(5));
        heartbeat(deviceId, COLLECT_CAPABLE);
        assertThat(collects(deviceId)).as("5 min after the failure: still inside the 15 min backoff").hasSize(1);

        settle(first, "FAILED", Duration.ofMinutes(16));
        heartbeat(deviceId, COLLECT_CAPABLE);
        List<Map<String, Object>> collects = collects(deviceId);
        assertThat(collects).hasSize(2);
        assertThat(collects.get(1).get("idempotency_key")).isEqualTo("auto-initial-inventory:" + deviceId + ":1");
        assertThat(collects.get(1).get("status")).isEqualTo("QUEUED");

        UUID second = (UUID) collects.get(1).get("id");
        settle(second, "SUCCEEDED", Duration.ofDays(2));
        seedSnapshot(deviceId);
        heartbeat(deviceId, COLLECT_CAPABLE);
        assertThat(collects(deviceId)).as("the snapshot landed: never again").hasSize(2);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentCallersQueueExactlyOneCollect() throws Exception {
        UUID deviceId = seedDevice();
        int callers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Optional<UUID>>> results = new ArrayList<>();
        try {
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return autoCollectService.enqueueIfNeeded(TENANT, deviceId);
                }));
            }
            start.countDown();
            int queued = 0;
            for (Future<Optional<UUID>> result : results) {
                if (result.get(60, TimeUnit.SECONDS).isPresent()) {
                    queued++;
                }
            }
            assertThat(queued).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(collects(deviceId)).hasSize(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void anExhaustedDeliveryNoLongerBlocks_andIsExpiredWithOneAuditRow() {
        // Cross-AI review F1 (PostgreSQL twin): lease gone, 3/3 attempts used.
        UUID deviceId = seedDevice();
        heartbeat(deviceId, COLLECT_CAPABLE);
        UUID first = (UUID) collects(deviceId).get(0).get("id");
        Timestamp leaseEnd = Timestamp.from(Instant.now().minus(Duration.ofHours(1)));
        jdbc.update("UPDATE endpoint_commands SET status = 'DELIVERED', attempt_count = 3, max_attempts = 3, "
                + "locked_by = 'claim-x', locked_until = ?, updated_at = ? WHERE id = ?", leaseEnd, leaseEnd, first);

        heartbeat(deviceId, COLLECT_CAPABLE);
        heartbeat(deviceId, COLLECT_CAPABLE);

        List<Map<String, Object>> collects = collects(deviceId);
        assertThat(collects).hasSize(2);
        assertThat(collects.get(0).get("status")).isEqualTo("EXPIRED");
        assertThat(collects.get(1).get("status")).isEqualTo("QUEUED");
        assertThat(jdbc.queryForObject("SELECT locked_by FROM endpoint_commands WHERE id = ?", String.class, first))
                .isNull();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM endpoint_audit_events WHERE command_id = ? "
                        + "AND action = 'AUTO_INITIAL_INVENTORY_EXPIRED'", Integer.class, first)).isEqualTo(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aLiveLeaseOnTheLastAttemptStillBlocks() {
        UUID deviceId = seedDevice();
        heartbeat(deviceId, COLLECT_CAPABLE);
        UUID first = (UUID) collects(deviceId).get(0).get("id");
        jdbc.update("UPDATE endpoint_commands SET status = 'DELIVERED', attempt_count = 3, max_attempts = 3, "
                + "locked_by = 'claim-x', locked_until = ? WHERE id = ?",
                Timestamp.from(Instant.now().plus(Duration.ofMinutes(4))), first);

        heartbeat(deviceId, COLLECT_CAPABLE);

        List<Map<String, Object>> collects = collects(deviceId);
        assertThat(collects).hasSize(1);
        assertThat(collects.get(0).get("status")).isEqualTo("DELIVERED");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void theAgentClockDoesNotMoveTheRetry() {
        // Cross-AI review F3 (PostgreSQL twin): the agent says it finished 2 days ago,
        // the server stored the failure 1 minute ago -> still inside the backoff.
        UUID deviceId = seedDevice();
        heartbeat(deviceId, COLLECT_CAPABLE);
        UUID first = (UUID) collects(deviceId).get(0).get("id");
        jdbc.update("UPDATE endpoint_commands SET status = 'FAILED', completed_at = ?, updated_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofDays(2))),
                Timestamp.from(Instant.now().minus(Duration.ofMinutes(1))), first);

        heartbeat(deviceId, COLLECT_CAPABLE);

        assertThat(collects(deviceId)).hasSize(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void theAutoCheckAndTheRealClaimQueryNeverDeadlock() throws Exception {
        // Cross-AI review R1 (PostgreSQL, real SQL): the claim query joins the device
        // row and its FOR NO KEY UPDATE locks it too. The auto check holds the device
        // lock; it must not then wait on a command row the claim holds. A gate pauses
        // the auto check right after it took the device lock until the claim is
        // provably blocked on that device row.
        UUID deviceId = seedDevice();
        heartbeat(deviceId, COLLECT_CAPABLE); // one QUEUED collect the claim can take
        CountDownLatch deviceLocked = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        org.aopalliance.intercept.MethodInterceptor gate = invocation -> {
            if (invocation.getMethod().getName().equals("findByDevice_IdAndCommandTypeOrderByIssuedAtDesc")) {
                deviceLocked.countDown();
                go.await(10, TimeUnit.SECONDS);
            }
            return invocation.proceed();
        };
        ((org.springframework.aop.framework.Advised) commandRepository).addAdvice(0, gate);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Optional<UUID>> auto = pool.submit(() -> autoCollectService.enqueueIfNeeded(TENANT, deviceId));
            assertThat(deviceLocked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Integer> claim = pool.submit(() -> new org.springframework.transaction.support.TransactionTemplate(
                    transactionManager).execute(tx -> {
                        jdbc.execute("SET LOCAL application_name = 'cm040_r1_claim'");
                        return commandRepository.findClaimCandidatesForDevice(deviceId,
                                com.example.endpointadmin.model.DeviceStatus.ONLINE,
                                com.example.endpointadmin.model.CommandStatus.QUEUED,
                                com.example.endpointadmin.model.CommandStatus.DELIVERED, Instant.now(),
                                org.springframework.data.domain.PageRequest.of(0, 10)).size();
                    }));
            boolean claimBlocked = false;
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!claimBlocked && System.nanoTime() < until) {
                claimBlocked = Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT count(*) > 0 FROM pg_stat_activity "
                                + "WHERE application_name = 'cm040_r1_claim' AND wait_event_type = 'Lock'",
                        Boolean.class));
                Thread.sleep(10);
            }
            assertThat(claimBlocked).as("the claim really waits on the device row the auto check holds").isTrue();
            go.countDown();

            assertThat(auto.get(20, TimeUnit.SECONDS)).as("the QUEUED collect still blocks a new one").isEmpty();
            assertThat(claim.get(20, TimeUnit.SECONDS)).as("the claim completes, no 40P01").isEqualTo(1);
        } finally {
            go.countDown();
            ((org.springframework.aop.framework.Advised) commandRepository).removeAdvice(gate);
            pool.shutdownNow();
        }
        assertThat(collects(deviceId)).hasSize(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aResultLandingWhileTheAutoCheckExpiresTheCommandWins() throws Exception {
        // R1: the only command row the auto check locks is the one it is about to
        // expire. A result submission holding that row is waited for, and wins.
        UUID deviceId = seedDevice();
        heartbeat(deviceId, COLLECT_CAPABLE);
        UUID first = (UUID) collects(deviceId).get(0).get("id");
        Timestamp leaseEnd = Timestamp.from(Instant.now().minus(Duration.ofHours(1)));
        jdbc.update("UPDATE endpoint_commands SET status = 'DELIVERED', attempt_count = 3, max_attempts = 3, "
                + "locked_by = 'claim-x', locked_until = ?, updated_at = ? WHERE id = ?", leaseEnd, leaseEnd, first);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> result = pool.submit(() -> new org.springframework.transaction.support.TransactionTemplate(
                    transactionManager).executeWithoutResult(tx -> {
                        commandRepository.findByIdAndDeviceIdForUpdate(first, deviceId).orElseThrow();
                        jdbc.update("UPDATE endpoint_commands SET status = 'SUCCEEDED', locked_by = NULL, "
                                + "locked_until = NULL, updated_at = now() WHERE id = ?", first);
                        locked.countDown();
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Optional<UUID>> auto = pool.submit(() -> autoCollectService.enqueueIfNeeded(TENANT, deviceId));
            Thread.sleep(300);
            release.countDown();
            result.get(20, TimeUnit.SECONDS);
            assertThat(auto.get(20, TimeUnit.SECONDS)).as("re-read after the wait: nothing to expire or queue").isEmpty();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT status FROM endpoint_commands WHERE id = ?", String.class, first))
                .isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint_audit_events WHERE command_id = ? "
                + "AND action = 'AUTO_INITIAL_INVENTORY_EXPIRED'", Integer.class, first)).isZero();
        assertThat(collects(deviceId)).hasSize(1);
    }

    private void heartbeat(UUID deviceId, List<String> capabilities) {
        heartbeatService.recordHeartbeat(
                new DeviceCredentialResult(deviceId.toString(), UUID.randomUUID().toString(), Instant.now()),
                new AgentHeartbeatRequest("install-1206", "PC-1206", OsType.WINDOWS, null, "amd64",
                        "v0.3.31", null, "Windows 11 Pro", "ONLINE", capabilities, Instant.now(),
                        Map.of(), List.of(), Map.of()),
                "10.0.0.5",
                "hmac");
        // The listener queues off the heartbeat thread (Cross-AI review F2).
        try {
            assertThat(autoCollectListener.awaitIdle(Duration.ofSeconds(30))).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private List<Map<String, Object>> collects(UUID deviceId) {
        return jdbc.queryForList(
                "SELECT id, status, approval_status, issued_by_subject, idempotency_key, expires_at, "
                        + "payload::text AS payload FROM endpoint_commands "
                        + "WHERE device_id = ? AND command_type = 'COLLECT_INVENTORY' ORDER BY issued_at",
                deviceId);
    }

    private void settle(UUID commandId, String status, Duration ago) {
        Timestamp at = Timestamp.from(Instant.now().minus(ago));
        jdbc.update("UPDATE endpoint_commands SET status = ?, completed_at = ?, updated_at = ? WHERE id = ?",
                status, at, at, commandId);
    }

    private UUID seedDevice() {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update(
                "INSERT INTO endpoint_devices "
                        + "(id, tenant_id, org_id, hostname, machine_fingerprint, status, "
                        + " os_type, os_version, agent_version, enrolled_at, created_at, updated_at, version) "
                        + "VALUES (?, ?, ?, ?, ?, 'ONLINE', 'WINDOWS', 'Windows 11', 'v0.3.31', ?, ?, ?, 0)",
                id, TENANT, TENANT, "host-" + id, "fp-" + id, now, now, now);
        return id;
    }

    private void seedSnapshot(UUID deviceId) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update(
                "INSERT INTO endpoint_software_inventory_snapshots "
                        + "(id, tenant_id, device_id, schema_version, supported, app_count, truncated, "
                        + " apps_collected_at, apps_available, created_at, updated_at, version) "
                        + "VALUES (?, ?, ?, 1, TRUE, 87, FALSE, ?, TRUE, ?, ?, 0)",
                UUID.randomUUID(), TENANT, deviceId, now, now, now);
    }
}
