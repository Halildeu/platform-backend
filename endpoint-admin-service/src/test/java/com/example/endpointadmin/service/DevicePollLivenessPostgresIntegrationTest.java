package com.example.endpointadmin.service;

import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * platform-k8s-gitops#2802 — real PostgreSQL proof of the command-poll
 * liveness update: a STALE/OFFLINE device that polls is restored to ONLINE (so the
 * ONLINE-only claim path serves it again), a DECOMMISSIONED/PENDING device is never
 * touched, an ONLINE device is not rewritten on every poll, other devices are
 * untouched, lastSeenAt never moves backwards, no heartbeat row is created, and
 * concurrent polls racing the staleness reconciler leave a consistent ONLINE row.
 */
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({TimeConfig.class, EndpointHeartbeatService.class})
class DevicePollLivenessPostgresIntegrationTest {

    private static final String SCHEMA = "endpoint_admin_service";
    private static final String DEVICES = SCHEMA + ".endpoint_devices";
    private static final String HEARTBEATS = SCHEMA + ".endpoint_heartbeats";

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
        registry.add("spring.flyway.default-schema", () -> SCHEMA);
        registry.add("spring.flyway.schemas", () -> SCHEMA);
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @Autowired private EndpointHeartbeatService heartbeatService;
    @Autowired private EndpointDeviceRepository deviceRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private org.springframework.transaction.PlatformTransactionManager txManager;

    private UUID seed(UUID tenant, DeviceStatus status, Instant lastSeen) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO " + DEVICES + " (id, tenant_id, hostname, status, os_type, last_seen_at, "
                        + "created_at, updated_at, version) VALUES (?, ?, ?, ?, 'WINDOWS', ?, ?, ?, 0)",
                id, tenant, "host-" + id.toString().substring(0, 8), status.name(),
                lastSeen == null ? null : Timestamp.from(lastSeen), now, now);
        return id;
    }

    private String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM " + DEVICES + " WHERE id = ?", String.class, id);
    }

    private Instant lastSeen(UUID id) {
        Timestamp t = jdbc.queryForObject("SELECT last_seen_at FROM " + DEVICES + " WHERE id = ?", Timestamp.class, id);
        return t == null ? null : t.toInstant();
    }

    private boolean poll(UUID id) {
        return heartbeatService.recordCommandPoll(new DeviceCredentialResult(id.toString(), "machine-cert:test", Instant.now()));
    }

    /** The production reconciler, run in a transaction as its Spring proxy would. */
    private StaleDeviceReconciler.ReconcileResult reconcile() {
        StaleDeviceReconciler r = new StaleDeviceReconciler(deviceRepository, Clock.systemUTC(),
                Duration.ofMinutes(5), Duration.ofMinutes(30));
        return new org.springframework.transaction.support.TransactionTemplate(txManager).execute(s -> r.reconcile());
    }

    @Test
    void aStaleDeviceThatPollsIsOnlineAgain_andTheReconcilerKeepsItOnline() {
        UUID d = seed(UUID.randomUUID(), DeviceStatus.ONLINE, Instant.now().minus(Duration.ofMinutes(10)));
        reconcile();                              // the gitops#2802 situation
        assertThat(status(d)).isEqualTo("STALE");

        Instant before = Instant.now();
        assertThat(poll(d)).isTrue();
        assertThat(status(d)).isEqualTo("ONLINE");
        assertThat(lastSeen(d)).isAfterOrEqualTo(before.minusSeconds(1));

        reconcile();
        assertThat(status(d)).as("a polling device is not demoted again").isEqualTo("ONLINE");
    }

    @Test
    void anOfflineDeviceThatPollsIsOnlineAgain() {
        UUID d = seed(UUID.randomUUID(), DeviceStatus.OFFLINE, Instant.now().minus(Duration.ofHours(2)));
        assertThat(poll(d)).isTrue();
        assertThat(status(d)).isEqualTo("ONLINE");
    }

    @Test
    void decommissionedAndPendingDevicesAreNeverTouched() {
        Instant old = Instant.now().minus(Duration.ofHours(1)).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        UUID gone = seed(UUID.randomUUID(), DeviceStatus.DECOMMISSIONED, old);
        UUID pending = seed(UUID.randomUUID(), DeviceStatus.PENDING_ENROLLMENT, null);
        assertThat(poll(gone)).isFalse();
        assertThat(poll(pending)).isFalse();
        assertThat(status(gone)).isEqualTo("DECOMMISSIONED");
        assertThat(lastSeen(gone)).isEqualTo(old);
        assertThat(status(pending)).isEqualTo("PENDING_ENROLLMENT");
        assertThat(lastSeen(pending)).isNull();
    }

    @Test
    void aFreshOnlineDeviceIsNotRewrittenOnEveryPoll_butAnAgingOneIs() {
        Instant fresh = Instant.now().minusSeconds(10).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        UUID d = seed(UUID.randomUUID(), DeviceStatus.ONLINE, fresh);
        assertThat(poll(d)).as("within the refresh interval: no write").isFalse();
        assertThat(lastSeen(d)).isEqualTo(fresh);

        UUID aging = seed(UUID.randomUUID(), DeviceStatus.ONLINE, Instant.now().minus(Duration.ofMinutes(2)));
        assertThat(poll(aging)).isTrue();
        assertThat(lastSeen(aging)).isAfter(Instant.now().minusSeconds(5));
    }

    @Test
    void onlyThePollingDeviceIsUpdated_otherDevicesAndTenantsAreNot() {
        Instant old = Instant.now().minus(Duration.ofMinutes(10)).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        UUID tenantA = UUID.randomUUID();
        UUID mine = seed(tenantA, DeviceStatus.STALE, old);
        UUID sibling = seed(tenantA, DeviceStatus.STALE, old);
        UUID otherTenant = seed(UUID.randomUUID(), DeviceStatus.STALE, old);
        assertThat(poll(mine)).isTrue();
        assertThat(status(sibling)).isEqualTo("STALE");
        assertThat(lastSeen(sibling)).isEqualTo(old);
        assertThat(status(otherTenant)).isEqualTo("STALE");
        assertThat(lastSeen(otherTenant)).isEqualTo(old);
    }

    @Test
    void lastSeenNeverMovesBackwards() {
        Instant future = Instant.now().plus(Duration.ofHours(1)).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        UUID d = seed(UUID.randomUUID(), DeviceStatus.STALE, future);
        assertThat(poll(d)).isFalse();
        assertThat(lastSeen(d)).isEqualTo(future);
    }

    @Test
    void aPollRecordsNoHeartbeatRow_soHeartbeatFreshnessKeepsItsMeaning() {
        UUID d = seed(UUID.randomUUID(), DeviceStatus.STALE, Instant.now().minus(Duration.ofMinutes(10)));
        Integer before = jdbc.queryForObject("SELECT count(*) FROM " + HEARTBEATS + " WHERE device_id = ?", Integer.class, d);
        assertThat(poll(d)).isTrue();
        Integer after = jdbc.queryForObject("SELECT count(*) FROM " + HEARTBEATS + " WHERE device_id = ?", Integer.class, d);
        assertThat(after).isEqualTo(before);
    }

    @Test
    void concurrentPollsRacingTheReconcilerLeaveOneConsistentOnlineRow() throws Exception {
        UUID d = seed(UUID.randomUUID(), DeviceStatus.STALE, Instant.now().minus(Duration.ofMinutes(10)));
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Object>> work = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                work.add(() -> poll(d));
                if (i % 3 == 0) {
                    work.add(() -> reconcile());
                }
            }
            for (Future<Object> f : pool.invokeAll(work, 60, TimeUnit.SECONDS)) {
                f.get();                                        // no exception from any thread
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(status(d)).isEqualTo("ONLINE");
        assertThat(lastSeen(d)).isAfter(Instant.now().minus(Duration.ofMinutes(1)));
    }
}
