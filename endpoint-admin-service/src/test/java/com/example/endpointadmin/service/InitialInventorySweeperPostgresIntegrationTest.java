package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.PgAdvisoryAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointHeartbeatRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * platform-backend#1206, ADR rev 4, against real PostgreSQL + Flyway (V84): the lease is
 * claimed atomically, an expired lease cannot finish even with no new owner, a new owner
 * fences the old token, the start quota holds, progress survives a "restart", and the
 * sweeper's eligibility matches the heartbeat rule (case, no heartbeat, stale, future,
 * decommissioned, snapshot, tenant) while listener + sweeper on one device give one command.
 */
@Testcontainers
@DataJpaTest(properties = {
        "endpoint-admin.commands.auto-initial-inventory.sweeper-tick=PT0S",
        "endpoint-admin.commands.auto-initial-inventory.sweeper-period=PT0S"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(JacksonAutoConfiguration.class)
@Import({
        TimeConfig.class,
        InitialInventoryAutoCollectService.class,
        InitialInventorySweeper.class,
        EndpointAuditService.class,
        PgAdvisoryAuditChainLock.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class InitialInventorySweeperPostgresIntegrationTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("endpoint_admin").withUsername("test").withPassword("test");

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
    private static final UUID OTHER_TENANT = UUID.fromString("bbbbbbbb-1206-1206-1206-bbbbbbbbbbbb");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private InitialInventorySweeper sweeper;
    @Autowired private InitialInventoryAutoCollectService service;
    @Autowired private EndpointDeviceRepository deviceRepository;
    @Autowired private EndpointHeartbeatRepository heartbeatRepository;

    private JdbcInitialInventorySweepStore store() {
        return new JdbcInitialInventorySweepStore(jdbc, transactionManager, new ObjectMapper(),
                Duration.ofSeconds(2), Duration.ofSeconds(10), "public");
    }

    @BeforeEach
    void resetCheckpoint() {
        jdbc.update("UPDATE endpoint_scheduler_checkpoints SET cursor_id = NULL, lease_token = NULL, "
                + "lease_until = NULL, next_run_at = clock_timestamp() - interval '1 second' "
                + "WHERE name = 'auto-initial-inventory'");
    }

    // ---- checkpoint / lease / quota -------------------------------------------------------

    @Test
    void concurrentClaimsHaveExactlyOneWinner() throws Exception {
        JdbcInitialInventorySweepStore store = store();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return store.claim(UUID.randomUUID(), Duration.ofSeconds(120)).isPresent();
                }));
            }
            go.countDown();
            int winners = 0;
            for (Future<Boolean> r : results) {
                winners += r.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertThat(winners).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void anExpiredLeaseCannotFinishEvenWithoutANewOwner() throws Exception {
        JdbcInitialInventorySweepStore store = store();
        UUID token = UUID.randomUUID();
        UUID someCursor = UUID.randomUUID();
        assertThat(store.claim(token, Duration.ofMillis(800))).isPresent();
        Thread.sleep(1_200);
        assertThat(store.finish(token, someCursor, true, Duration.ofSeconds(60))).isFalse();
        assertThat(jdbc.queryForObject("SELECT cursor_id FROM endpoint_scheduler_checkpoints", UUID.class)).isNull();
    }

    @Test
    void aNewOwnerFencesTheOldToken() throws Exception {
        JdbcInitialInventorySweepStore store = store();
        UUID oldToken = UUID.randomUUID();
        UUID newToken = UUID.randomUUID();
        assertThat(store.claim(oldToken, Duration.ofMillis(800))).isPresent();
        Thread.sleep(1_200);
        assertThat(store.claim(newToken, Duration.ofSeconds(120))).isPresent();
        assertThat(store.renew(oldToken, UUID.randomUUID(), Duration.ofSeconds(120))).as("superseded").isFalse();
        assertThat(store.finish(oldToken, UUID.randomUUID(), true, Duration.ofSeconds(60))).isFalse();
        UUID mine = UUID.randomUUID();
        assertThat(store.finish(newToken, mine, true, Duration.ofSeconds(60))).isTrue();
        assertThat(jdbc.queryForObject("SELECT cursor_id FROM endpoint_scheduler_checkpoints", UUID.class))
                .isEqualTo(mine);
    }

    @Test
    void renewExtendsAValidLeaseAndPersistsProgress_butNeverForAnExpiredOrForeignToken() throws Exception {
        JdbcInitialInventorySweepStore store = store();
        UUID token = UUID.randomUUID();
        UUID progress = UUID.randomUUID();
        assertThat(store.claim(token, Duration.ofMillis(800))).isPresent();
        assertThat(store.renew(UUID.randomUUID(), progress, Duration.ofSeconds(120))).as("foreign").isFalse();
        assertThat(store.renew(token, progress, Duration.ofSeconds(2))).isTrue();
        assertThat(jdbc.queryForObject("SELECT cursor_id FROM endpoint_scheduler_checkpoints", UUID.class))
                .as("progress persisted by the renewal").isEqualTo(progress);
        Thread.sleep(1_200);   // past the ORIGINAL 800 ms lease, inside the renewed one
        assertThat(store.finish(token, progress, true, Duration.ZERO)).as("renewed lease still valid").isTrue();

        UUID late = UUID.randomUUID();
        assertThat(store.claim(late, Duration.ofMillis(800))).isPresent();
        Thread.sleep(1_200);
        assertThat(store.renew(late, UUID.randomUUID(), Duration.ofSeconds(120)))
                .as("expired, even with no new owner").isFalse();
        assertThat(jdbc.queryForObject("SELECT cursor_id FROM endpoint_scheduler_checkpoints", UUID.class))
                .isEqualTo(progress);
    }

    @Test
    void theStartQuotaIsThePersistedNextRunAtNotTheLock() throws Exception {
        JdbcInitialInventorySweepStore store = store();
        UUID first = UUID.randomUUID();
        assertThat(store.claim(first, Duration.ofSeconds(120))).isPresent();
        assertThat(store.finish(first, null, true, Duration.ofMillis(1_500))).isTrue();
        assertThat(store.claim(UUID.randomUUID(), Duration.ofSeconds(120)))
                .as("no lease held, but next_run_at not reached").isEmpty();
        Thread.sleep(1_800);
        assertThat(store.claim(UUID.randomUUID(), Duration.ofSeconds(120))).isPresent();
    }

    @Test
    void progressSurvivesARestart() {
        UUID token = UUID.randomUUID();
        UUID cursor = UUID.randomUUID();
        JdbcInitialInventorySweepStore before = store();
        assertThat(before.claim(token, Duration.ofSeconds(120))).isPresent();
        assertThat(before.finish(token, cursor, true, Duration.ZERO)).isTrue();

        JdbcInitialInventorySweepStore afterRestart = store();   // a new instance / process
        Optional<InitialInventorySweepRound.Claim> claim = afterRestart.claim(UUID.randomUUID(), Duration.ofSeconds(120));
        assertThat(claim).isPresent();
        assertThat(claim.get().cursor()).isEqualTo(cursor);
    }

    // ---- eligibility end to end ------------------------------------------------------------

    @Test
    void theSweeperQueuesExactlyTheDevicesTheHeartbeatRuleAccepts() {
        Instant now = Instant.now();
        UUID lowercase = device(TENANT, "ONLINE");
        heartbeat(lowercase, TENANT, now.minusSeconds(20), "[\"collect_inventory\"]");
        UUID noHeartbeat = device(TENANT, "ONLINE");                       // enrolled, never sent one
        UUID stale = device(TENANT, "ONLINE");
        heartbeat(stale, TENANT, now.minus(Duration.ofMinutes(10)), "[\"COLLECT_INVENTORY\"]");
        UUID future = device(TENANT, "ONLINE");
        heartbeat(future, TENANT, now.plus(Duration.ofMinutes(5)), "[\"COLLECT_INVENTORY\"]");
        UUID decommissioned = device(TENANT, "DECOMMISSIONED");
        heartbeat(decommissioned, TENANT, now.minusSeconds(20), "[\"COLLECT_INVENTORY\"]");
        UUID withSnapshot = device(TENANT, "ONLINE");
        heartbeat(withSnapshot, TENANT, now.minusSeconds(20), "[\"COLLECT_INVENTORY\"]");
        snapshot(withSnapshot, TENANT);
        UUID otherTenant = device(OTHER_TENANT, "ONLINE");
        heartbeat(otherTenant, OTHER_TENANT, now.minusSeconds(20), "[\"Collect_Inventory\"]");
        UUID oldCapable = device(TENANT, "ONLINE");                         // newer heartbeat drops capability
        heartbeat(oldCapable, TENANT, now.minusSeconds(60), "[\"COLLECT_INVENTORY\"]");
        heartbeat(oldCapable, TENANT, now.minusSeconds(10), "[\"LIST_LOCAL_USERS\"]");

        for (int i = 0; i < 20 && sweeper.runOnce().kind() != InitialInventorySweepRound.Kind.END_OF_TABLE; i++) {
            // walk the whole table once
        }

        assertThat(collects(lowercase)).isEqualTo(1);
        assertThat(tenantOfCollect(lowercase)).isEqualTo(TENANT);
        assertThat(collects(otherTenant)).isEqualTo(1);
        assertThat(tenantOfCollect(otherTenant)).as("written with the device's own tenant").isEqualTo(OTHER_TENANT);
        assertThat(collects(noHeartbeat)).isZero();
        assertThat(collects(stale)).isZero();
        assertThat(collects(future)).as("future beyond the skew allowance: fail closed").isZero();
        assertThat(collects(decommissioned)).isZero();
        assertThat(collects(withSnapshot)).isZero();
        assertThat(collects(oldCapable)).as("capability comes from the LATEST heartbeat").isZero();
    }

    @Test
    void listenerPathAndSweeperOnTheSameDeviceGiveOneCommand() throws Exception {
        UUID id = device(TENANT, "ONLINE");
        heartbeat(id, TENANT, Instant.now().minusSeconds(5), "[\"COLLECT_INVENTORY\"]");
        InitialInventorySweepEvaluator evaluator = new InitialInventorySweepEvaluator(service, deviceRepository,
                heartbeatRepository, transactionManager, jdbc, Clock.systemUTC(), Duration.ofSeconds(10),
                Duration.ofSeconds(5), Duration.ofMinutes(5), Duration.ofSeconds(30));
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> calls = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                boolean viaSweeper = i % 2 == 0;
                calls.add(pool.submit(() -> {
                    go.await();
                    if (viaSweeper) {
                        evaluator.evaluate(TENANT, id);
                    } else {
                        service.enqueueIfNeeded(TENANT, id);
                    }
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> f : calls) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(collects(id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint_audit_events a "
                + "JOIN endpoint_commands c ON c.id = a.command_id "
                + "WHERE c.device_id = ? AND a.action = 'AUTO_INITIAL_INVENTORY'", Integer.class, id)).isEqualTo(1);
    }

    @Test
    void aCollectThatCanStillBeDeliveredIsPassedOverUntilItCanNoLongerBe() {
        UUID id = device(TENANT, "ONLINE");
        heartbeat(id, TENANT, Instant.now().minusSeconds(5), "[\"COLLECT_INVENTORY\"]");
        assertThat(windowRow(id).hasDeliverableCollect()).isFalse();
        assertThat(service.enqueueIfNeeded(TENANT, id)).isPresent();
        assertThat(windowRow(id).hasDeliverableCollect()).as("queued, attempts left").isTrue();

        jdbc.update("UPDATE endpoint_commands SET expires_at = now() - interval '1 hour' WHERE device_id = ?", id);
        assertThat(windowRow(id).hasDeliverableCollect()).as("expired: evaluate it again (F1 expiry path)").isFalse();
        jdbc.update("UPDATE endpoint_commands SET locked_until = now() + interval '1 hour' WHERE device_id = ?", id);
        assertThat(windowRow(id).hasDeliverableCollect()).as("a live lease always counts").isTrue();
        jdbc.update("UPDATE endpoint_commands SET locked_until = NULL, expires_at = now() + interval '1 hour', "
                + "attempt_count = max_attempts WHERE device_id = ?", id);
        assertThat(windowRow(id).hasDeliverableCollect()).as("no attempts left").isFalse();
        jdbc.update("UPDATE endpoint_commands SET attempt_count = 0, status = 'SUCCEEDED' WHERE device_id = ?", id);
        assertThat(windowRow(id).hasDeliverableCollect()).as("terminal").isFalse();
    }

    private InitialInventorySweepRound.Row windowRow(UUID id) {
        return store().read(null, 100_000, Instant.now()).stream().filter(r -> r.id().equals(id)).findFirst()
                .orElseThrow();
    }

    // ---- helpers -----------------------------------------------------------------------

    private UUID device(UUID tenant, String status) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO endpoint_devices (id, tenant_id, org_id, hostname, machine_fingerprint, status, "
                        + "os_type, os_version, agent_version, enrolled_at, created_at, updated_at, version) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'WINDOWS', 'Windows 11', 'v0.3.31', ?, ?, ?, 0)",
                id, tenant, tenant, "host-" + id, "fp-" + id, status, now, now, now);
        return id;
    }

    private void heartbeat(UUID deviceId, UUID tenant, Instant receivedAt, String capabilitiesJson) {
        jdbc.update("INSERT INTO endpoint_heartbeats (id, tenant_id, device_id, received_at, payload) "
                        + "VALUES (?, ?, ?, ?, jsonb_build_object('capabilities', ?::jsonb))",
                UUID.randomUUID(), tenant, deviceId, Timestamp.from(receivedAt), capabilitiesJson);
    }

    private void snapshot(UUID deviceId, UUID tenant) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO endpoint_software_inventory_snapshots (id, tenant_id, device_id, schema_version, "
                        + "supported, app_count, truncated, apps_collected_at, apps_available, created_at, updated_at, "
                        + "version) VALUES (?, ?, ?, 1, TRUE, 1, FALSE, ?, TRUE, ?, ?, 0)",
                UUID.randomUUID(), tenant, deviceId, now, now, now);
    }

    private int collects(UUID deviceId) {
        return jdbc.queryForObject("SELECT count(*) FROM endpoint_commands WHERE device_id = ? "
                + "AND command_type = 'COLLECT_INVENTORY'", Integer.class, deviceId);
    }

    private UUID tenantOfCollect(UUID deviceId) {
        return jdbc.queryForObject("SELECT tenant_id FROM endpoint_commands WHERE device_id = ? "
                + "AND command_type = 'COLLECT_INVENTORY'", UUID.class, deviceId);
    }
}
