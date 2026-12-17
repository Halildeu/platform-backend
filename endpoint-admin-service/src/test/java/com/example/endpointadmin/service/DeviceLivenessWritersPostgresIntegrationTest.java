package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.PgAdvisoryAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.dto.v1.admin.UpdateDeviceRolloutRequest;
import com.example.endpointadmin.dto.v1.agent.AgentHeartbeatRequest;
import com.example.endpointadmin.dto.v1.agent.AutoEnrollmentRequest;
import com.example.endpointadmin.model.DeploymentRing;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.model.OsType;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointHeartbeatRepository;
import com.example.endpointadmin.repository.EndpointMachineCertRepository;
import com.example.endpointadmin.security.DeviceCredentialResult;
import com.example.endpointadmin.security.TestX509Certs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.cert.X509Certificate;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * platform-k8s-gitops#2802 — independent-review findings, on real PostgreSQL:
 * <ul>
 *   <li><b>F1</b> every writer of a device's liveness keeps the newest contact: an entity loaded before a
 *       poll or a reconcile cannot silently write its stale status/lastSeen back (the bulk updates honour
 *       the JPA {@code @Version} contract), and a heartbeat never moves {@code lastSeenAt} backwards;</li>
 *   <li><b>F2</b> with the agent's regular 30 s poll, {@code lastSeenAt} advances on every poll (the
 *       #2802 acceptance: "advance within one poll interval"), while bursts and retry storms stay capped.
 *       Successful writes are counted by a test-only row trigger, not inferred from the final value;</li>
 *   <li><b>F3</b> a machine cert bound to a device of another tenant authenticates nothing, so neither a
 *       liveness write nor a claim can follow.</li>
 * </ul>
 */
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({TimeConfig.class, EndpointDeviceService.class, EndpointAuditService.class, PgAdvisoryAuditChainLock.class})
class DeviceLivenessWritersPostgresIntegrationTest {

    private static final String SCHEMA = "endpoint_admin_service";
    private static final String DEVICES = SCHEMA + ".endpoint_devices";
    private static final String WRITE_LOG = SCHEMA + ".gitops2802_device_write_log";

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

    @Autowired private EndpointDeviceRepository deviceRepository;
    @Autowired private EndpointHeartbeatRepository heartbeatRepository;
    @Autowired private EndpointMachineCertRepository certRepository;
    @Autowired private EndpointDeviceService deviceService;
    @Autowired private EndpointAuditService auditService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager txManager;

    private static volatile boolean writeLogReady;

    /** Test-only row trigger: one log row per successful UPDATE of a device row (independent write count). */
    @BeforeEach
    void installWriteCounter() {
        if (writeLogReady) {
            return;
        }
        jdbc.execute("CREATE TABLE IF NOT EXISTS " + WRITE_LOG + " (device_id uuid NOT NULL)");
        jdbc.execute("CREATE OR REPLACE FUNCTION " + SCHEMA + ".gitops2802_log_device_write() RETURNS trigger AS $$ "
                + "BEGIN INSERT INTO " + WRITE_LOG + " (device_id) VALUES (NEW.id); RETURN NEW; END; $$ LANGUAGE plpgsql");
        jdbc.execute("DROP TRIGGER IF EXISTS gitops2802_count_device_writes ON " + DEVICES);
        jdbc.execute("CREATE TRIGGER gitops2802_count_device_writes AFTER UPDATE ON " + DEVICES
                + " FOR EACH ROW EXECUTE FUNCTION " + SCHEMA + ".gitops2802_log_device_write()");
        writeLogReady = true;
    }

    // ------------------------------------------------------------------ helpers

    private static Instant micros(Instant i) {
        return i.truncatedTo(ChronoUnit.MICROS);
    }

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

    private long version(UUID id) {
        return jdbc.queryForObject("SELECT version FROM " + DEVICES + " WHERE id = ?", Long.class, id);
    }

    private int writes(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM " + WRITE_LOG + " WHERE device_id = ?", Integer.class, id);
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(txManager);
    }

    private TransactionTemplate requiresNew() {
        TransactionTemplate t = new TransactionTemplate(txManager);
        t.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return t;
    }

    private static DeviceCredentialResult principal(UUID id) {
        return new DeviceCredentialResult(id.toString(), "machine-cert:test", Instant.now());
    }

    private EndpointHeartbeatService service(Clock clock) {
        return new EndpointHeartbeatService(deviceRepository, heartbeatRepository, clock);
    }

    /** A poll through the production service, in its own transaction (as its Spring proxy would run it). */
    private boolean poll(EndpointHeartbeatService s, UUID id) {
        return Boolean.TRUE.equals(requiresNew().execute(st -> s.recordCommandPoll(principal(id))));
    }

    private void reconcile() {
        StaleDeviceReconciler r = new StaleDeviceReconciler(deviceRepository, Clock.systemUTC(),
                Duration.ofMinutes(5), Duration.ofMinutes(30));
        requiresNew().execute(st -> r.reconcile());
    }

    private static AgentHeartbeatRequest heartbeatRequest() {
        return new AgentHeartbeatRequest("install-1", "PC-001", OsType.WINDOWS, null, "amd64", "0.2.0", null,
                "Windows 11 Pro", "ONLINE", List.of("COLLECT_INVENTORY"), Instant.now(), Map.of(), List.of(), Map.of());
    }

    static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void set(Instant now) {
            this.now = now;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    // ------------------------------------------------------------------ F1

    @Test
    void f1_anAdminSaveOfADeviceLoadedBeforeAPoll_cannotRevertItToStale() {
        UUID tenant = UUID.randomUUID();
        Instant old = micros(Instant.now().minus(Duration.ofMinutes(10)));
        UUID d = seed(tenant, DeviceStatus.STALE, old);
        Instant pollTime = micros(Instant.now());
        EndpointHeartbeatService pollService = service(Clock.fixed(pollTime, ZoneOffset.UTC));

        RuntimeException outcome = null;
        try {
            tx().executeWithoutResult(st -> {
                deviceRepository.findById(d).orElseThrow();          // admin read: STALE, version 0
                assertThat(poll(pollService, d)).isTrue();            // poll commits ONLINE in between
                deviceService.updateRolloutAssignment(tenant, d,      // admin save of the stale entity
                        new UpdateDeviceRolloutRequest(DeploymentRing.IT, Set.of("lab")));
            });
        } catch (RuntimeException ex) {
            outcome = ex;
        }

        assertThat(status(d)).as("the poll's ONLINE survives the stale admin save").isEqualTo("ONLINE");
        assertThat(lastSeen(d)).isEqualTo(pollTime);
        assertThat(outcome).as("the stale save is a visible version conflict (409 via GlobalExceptionHandler)")
                .isInstanceOf(OptimisticLockingFailureException.class);
    }

    @Test
    void f1_anAdminSaveOfADeviceLoadedBeforeTheReconciler_cannotRevertItToOnline() {
        UUID tenant = UUID.randomUUID();
        Instant old = micros(Instant.now().minus(Duration.ofMinutes(10)));
        UUID d = seed(tenant, DeviceStatus.ONLINE, old);

        RuntimeException outcome = null;
        try {
            tx().executeWithoutResult(st -> {
                deviceRepository.findById(d).orElseThrow();          // admin read: ONLINE, version 0
                reconcile();                                          // reconciler commits STALE in between
                deviceService.updateRolloutAssignment(tenant, d,
                        new UpdateDeviceRolloutRequest(DeploymentRing.IT, Set.of("lab")));
            });
        } catch (RuntimeException ex) {
            outcome = ex;
        }

        assertThat(status(d)).as("the reconciler's STALE survives the stale admin save").isEqualTo("STALE");
        assertThat(lastSeen(d)).isEqualTo(old);
        assertThat(outcome).isInstanceOf(OptimisticLockingFailureException.class);
    }

    @Test
    void f1_aHeartbeatWhoseClockWasReadBeforeAPoll_neverMovesLastSeenBackwards() throws Exception {
        UUID d = seed(UUID.randomUUID(), DeviceStatus.STALE, micros(Instant.now().minus(Duration.ofMinutes(10))));
        Instant heartbeatTime = micros(Instant.now().minusSeconds(5));
        Instant pollTime = micros(Instant.now());
        EndpointHeartbeatService pollService = service(Clock.fixed(pollTime, ZoneOffset.UTC));
        ExecutorService other = Executors.newSingleThreadExecutor();
        AtomicBoolean pollRan = new AtomicBoolean();
        // The heartbeat reads its clock first; the poll commits before the heartbeat touches the row.
        Clock heartbeatClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() {
                if (pollRan.compareAndSet(false, true)) {
                    try {
                        other.submit(() -> poll(pollService, d)).get(30, TimeUnit.SECONDS);
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                }
                return heartbeatTime;
            }
        };
        try {
            EndpointHeartbeatService heartbeatService = service(heartbeatClock);
            tx().executeWithoutResult(st -> heartbeatService.recordHeartbeat(principal(d), heartbeatRequest(), "10.0.0.1", "hmac"));
        } finally {
            other.shutdownNow();
        }

        assertThat(lastSeen(d)).as("the newer poll contact is kept").isEqualTo(pollTime);
        assertThat(status(d)).isEqualTo("ONLINE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".endpoint_heartbeats WHERE device_id = ?",
                Integer.class, d)).as("the heartbeat itself and its payload are still stored").isEqualTo(1);
    }

    @Test
    void f1_concurrentHeartbeatsAndPolls_neverFail_andLastSeenNeverDecreases() throws Exception {
        UUID d = seed(UUID.randomUUID(), DeviceStatus.STALE, micros(Instant.now().minus(Duration.ofMinutes(10))));
        EndpointHeartbeatService live = service(Clock.systemUTC());
        ExecutorService pool = Executors.newFixedThreadPool(6);
        Instant previous = lastSeen(d);
        try {
            for (int round = 0; round < 15; round++) {
                // force every poll in this round to be eligible to write
                jdbc.update("UPDATE " + DEVICES + " SET last_seen_at = last_seen_at - interval '1 hour' WHERE id = ?", d);
                previous = lastSeen(d);
                CountDownLatch go = new CountDownLatch(1);
                List<Callable<Object>> work = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    work.add(() -> { go.await(); return poll(live, d); });
                    work.add(() -> { go.await(); return tx().execute(st -> live.recordHeartbeat(principal(d),
                            heartbeatRequest(), "10.0.0.1", "hmac")); });
                }
                List<Future<Object>> futures = new ArrayList<>();
                for (Callable<Object> c : work) futures.add(pool.submit(c));
                go.countDown();
                for (Future<Object> f : futures) {
                    f.get(60, TimeUnit.SECONDS);                       // no writer fails (no version conflict)
                }
                Instant now = lastSeen(d);
                assertThat(now).isAfterOrEqualTo(previous);
                assertThat(status(d)).isEqualTo("ONLINE");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ F2

    @Test
    void f2_regular30sPolls_advanceLastSeenOnEveryPoll_oneWriteEach() {
        Instant t0 = micros(Instant.parse("2026-12-16T10:00:00Z"));
        UUID d = seed(UUID.randomUUID(), DeviceStatus.ONLINE, t0);
        MutableClock clock = new MutableClock(t0);
        EndpointHeartbeatService s = service(clock);
        int before = writes(d);
        for (int k = 1; k <= 4; k++) {                                 // +30, +60, +90, +120 s
            Instant t = t0.plusSeconds(30L * k);
            clock.set(t);
            assertThat(poll(s, d)).as("poll at +%d s writes", 30 * k).isTrue();
            assertThat(lastSeen(d)).as("lastSeen after the poll at +%d s", 30 * k).isEqualTo(t);
        }
        assertThat(writes(d) - before).as("successful row writes measured by trigger").isEqualTo(4);
    }

    @Test
    void f2_theRefreshBoundaryIsInclusive() {
        Duration interval = EndpointHeartbeatService.DEFAULT_POLL_REFRESH_INTERVAL;
        assertThat(interval).as("throttle must be below the agent's 30 s poll cadence").isLessThan(Duration.ofSeconds(30));
        Instant t0 = micros(Instant.parse("2026-12-16T11:00:00Z"));
        UUID d = seed(UUID.randomUUID(), DeviceStatus.ONLINE, t0);
        MutableClock clock = new MutableClock(t0);
        EndpointHeartbeatService s = service(clock);
        int before = writes(d);

        clock.set(t0.plus(interval).minusMillis(1));
        assertThat(poll(s, d)).as("1 ms inside the interval: no write").isFalse();
        clock.set(t0.plus(interval));
        assertThat(poll(s, d)).as("exactly at the interval: write").isTrue();
        assertThat(lastSeen(d)).isEqualTo(t0.plus(interval));
        assertThat(writes(d) - before).isEqualTo(1);
    }

    @Test
    void f2_irregularPollGaps_writeOnlyWhenTheIntervalHasElapsed() {
        Instant t0 = micros(Instant.parse("2026-12-16T12:00:00Z"));
        UUID d = seed(UUID.randomUUID(), DeviceStatus.ONLINE, t0);
        MutableClock clock = new MutableClock(t0);
        EndpointHeartbeatService s = service(clock);
        int before = writes(d);
        // offsets in ms from t0, with the expected outcome for a 15 s throttle
        long[] at =        {29_500, 39_500, 45_500, 60_000, 75_500, 76_000, 106_000};
        boolean[] expect = {true,   false,  true,   false,  true,   false,  true};
        Instant lastWrite = t0;
        for (int i = 0; i < at.length; i++) {
            Instant t = t0.plusMillis(at[i]);
            clock.set(t);
            assertThat(poll(s, d)).as("poll at +%d ms", at[i]).isEqualTo(expect[i]);
            if (expect[i]) lastWrite = t;
            assertThat(lastSeen(d)).isEqualTo(lastWrite);
        }
        assertThat(writes(d) - before).isEqualTo(4);
    }

    @Test
    void f2_aRetryStormIsCapped_andConcurrentPollsWriteOnce() throws Exception {
        Instant t0 = micros(Instant.parse("2026-12-16T13:00:00Z"));
        UUID storm = seed(UUID.randomUUID(), DeviceStatus.ONLINE, t0);
        MutableClock clock = new MutableClock(t0);
        EndpointHeartbeatService s = service(clock);
        int before = writes(storm);
        for (int sec = 1; sec <= 60; sec++) {                          // one poll per second for a minute
            clock.set(t0.plusSeconds(sec));
            poll(s, storm);
        }
        assertThat(writes(storm) - before).as("60 polls in 60 s").isEqualTo(4);   // +15, +30, +45, +60
        assertThat(lastSeen(storm)).isEqualTo(t0.plusSeconds(60));

        UUID burst = seed(UUID.randomUUID(), DeviceStatus.ONLINE, t0);
        clock.set(t0.plusSeconds(30));
        int burstBefore = writes(burst);
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                results.add(pool.submit(() -> { go.await(); return poll(s, burst); }));
            }
            go.countDown();
            int reported = 0;
            for (Future<Boolean> f : results) if (f.get(60, TimeUnit.SECONDS)) reported++;
            assertThat(reported).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(writes(burst) - burstBefore).as("10 simultaneous polls").isEqualTo(1);
    }

    // ------------------------------------------------------------------ F3

    @Test
    void f3_aCertBoundToAnotherTenantsDevice_authenticatesNothing_andNoDeviceIsWritten() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());
        MachineCertAutoEnrollService certService =
                new MachineCertAutoEnrollService(certRepository, deviceRepository, auditService, Clock.systemUTC());
        UUID deviceId = tx().execute(st -> certService.autoEnroll(cert, tenantA,
                new AutoEnrollmentRequest("fp-gitops2802-f3", "DESKTOP-F3", "windows", "10.0.26200", "26200",
                        "acik.local", "amd64", "0.1.0", 1)).body().deviceId());
        // inconsistent binding: the cert row stays in tenant A, the bound device row now belongs to tenant B
        jdbc.update("UPDATE " + DEVICES + " SET tenant_id = ?, org_id = ?, status = 'STALE', "
                + "last_seen_at = now() - interval '10 minutes' WHERE id = ?", tenantB, tenantB, deviceId);
        String statusBefore = status(deviceId);
        Instant seenBefore = lastSeen(deviceId);
        long versionBefore = version(deviceId);
        int writesBefore = writes(deviceId);

        // the controller's order: authenticate -> recordCommandPoll -> claimNext
        assertThatThrownBy(() -> {
            DeviceCredentialResult p = tx().execute(st -> certService.authenticateLifecycle(cert, tenantA));
            poll(service(Clock.systemUTC()), UUID.fromString(p.deviceId()));
        }).isInstanceOfSatisfying(ResponseStatusException.class,
                ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

        assertThat(status(deviceId)).isEqualTo(statusBefore);
        assertThat(lastSeen(deviceId)).isEqualTo(seenBefore);
        assertThat(version(deviceId)).isEqualTo(versionBefore);
        assertThat(writes(deviceId)).isEqualTo(writesBefore);
    }

    @Test
    void f3_aConsistentCertStillAuthenticatesAndPolls() {
        UUID tenantA = UUID.randomUUID();
        X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());
        MachineCertAutoEnrollService certService =
                new MachineCertAutoEnrollService(certRepository, deviceRepository, auditService, Clock.systemUTC());
        UUID deviceId = tx().execute(st -> certService.autoEnroll(cert, tenantA,
                new AutoEnrollmentRequest("fp-gitops2802-f3ok", "DESKTOP-F3OK", "windows", "10.0.26200", "26200",
                        "acik.local", "amd64", "0.1.0", 1)).body().deviceId());
        jdbc.update("UPDATE " + DEVICES + " SET status = 'STALE', last_seen_at = now() - interval '10 minutes' WHERE id = ?", deviceId);

        DeviceCredentialResult p = tx().execute(st -> certService.authenticateLifecycle(cert, tenantA));
        assertThat(p.deviceId()).isEqualTo(deviceId.toString());
        assertThat(poll(service(Clock.systemUTC()), deviceId)).isTrue();
        assertThat(status(deviceId)).isEqualTo("ONLINE");
    }

    // ------------------------------------------------------------------ r3: F1 re-enrollment, F3 autoEnroll

    private String hostname(UUID id) {
        return jdbc.queryForObject("SELECT hostname FROM " + DEVICES + " WHERE id = ?", String.class, id);
    }

    private int auditRowsFor(UUID deviceId) {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".endpoint_audit_events WHERE device_id = ?",
                Integer.class, deviceId);
    }

    private static com.example.endpointadmin.dto.v1.agent.ConsumeEnrollmentRequest consume(String hostname) {
        return new com.example.endpointadmin.dto.v1.agent.ConsumeEnrollmentRequest("token", hostname, OsType.WINDOWS,
                "Windows 11 Pro", "0.2.0", null, "fp-" + hostname, "acik.local");
    }

    private static AutoEnrollmentRequest autoRequest(String fingerprint, String hostname) {
        return new AutoEnrollmentRequest(fingerprint, hostname, "windows", "10.0.26200", "26200",
                "acik.local", "amd64", "0.1.0", 1);
    }

    @Test
    void f1r3_aReEnrollmentWhoseClockWasReadBeforeAPoll_keepsTheNewerLastSeen() {
        UUID tenant = UUID.randomUUID();
        UUID d = seed(tenant, DeviceStatus.STALE, micros(Instant.now().minus(Duration.ofMinutes(10))));
        Instant enrollmentClock = micros(Instant.now().minusSeconds(5));   // read before the device row
        Instant pollTime = micros(Instant.now());
        assertThat(poll(service(Clock.fixed(pollTime, ZoneOffset.UTC)), d)).isTrue();   // poll commits first

        tx().executeWithoutResult(st -> deviceService.upsertFromEnrollment(tenant, consume(hostname(d)), enrollmentClock));

        assertThat(lastSeen(d)).as("the newer poll contact is kept").isEqualTo(pollTime);
        assertThat(status(d)).isEqualTo("ONLINE");
    }

    @Test
    void f1r3_aReEnrollmentOfADeviceChangedAfterItsRead_isStillAVersionConflict() {
        UUID tenant = UUID.randomUUID();
        UUID d = seed(tenant, DeviceStatus.STALE, micros(Instant.now().minus(Duration.ofMinutes(10))));
        Instant pollTime = micros(Instant.now());
        RuntimeException outcome = null;
        try {
            tx().executeWithoutResult(st -> {
                deviceRepository.findById(d).orElseThrow();                          // read: version 0
                assertThat(poll(service(Clock.fixed(pollTime, ZoneOffset.UTC)), d)).isTrue();
                deviceService.upsertFromEnrollment(tenant, consume(hostname(d)), micros(Instant.now()));
            });
        } catch (RuntimeException ex) {
            outcome = ex;
        }
        assertThat(outcome).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(lastSeen(d)).isEqualTo(pollTime);
    }

    @Test
    void f1r3_aMachineCertAdoptionWhoseClockWasReadBeforeAPoll_keepsTheNewerLastSeen() {
        UUID tenant = UUID.randomUUID();
        UUID d = seed(tenant, DeviceStatus.STALE, micros(Instant.now().minus(Duration.ofMinutes(10))));
        Instant enrollmentClock = micros(Instant.now().minusSeconds(5));
        Instant pollTime = micros(Instant.now());
        assertThat(poll(service(Clock.fixed(pollTime, ZoneOffset.UTC)), d)).isTrue();

        MachineCertAutoEnrollService certService = new MachineCertAutoEnrollService(certRepository, deviceRepository,
                auditService, Clock.fixed(enrollmentClock, ZoneOffset.UTC));
        X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());
        UUID adopted = tx().execute(st -> certService.autoEnroll(cert, tenant,
                autoRequest("fp-adopt-" + d, hostname(d))).body().deviceId());

        assertThat(adopted).as("the existing device is adopted by hostname").isEqualTo(d);
        assertThat(lastSeen(d)).as("the newer poll contact is kept").isEqualTo(pollTime);
        assertThat(status(d)).isEqualTo("ONLINE");
    }

    @Test
    void f3r3_autoEnrollAndLifecycle_refuseACertBoundToAnotherTenantsDevice_alike_activeOrDecommissioned() {
        for (String boundStatus : List.of("STALE", "ONLINE", "DECOMMISSIONED")) {
            UUID tenantA = UUID.randomUUID();
            UUID tenantB = UUID.randomUUID();
            X509Certificate cert = TestX509Certs.validClientCert(UUID.randomUUID());
            MachineCertAutoEnrollService certService =
                    new MachineCertAutoEnrollService(certRepository, deviceRepository, auditService, Clock.systemUTC());
            String fp = "fp-r3-" + UUID.randomUUID();
            UUID deviceId = tx().execute(st -> certService.autoEnroll(cert, tenantA,
                    autoRequest(fp, "DESKTOP-" + fp.substring(6, 14))).body().deviceId());
            jdbc.update("UPDATE " + DEVICES + " SET tenant_id = ?, org_id = ?, status = ?, "
                    + "last_seen_at = now() - interval '10 minutes' WHERE id = ?", tenantB, tenantB, boundStatus, deviceId);
            String statusBefore = status(deviceId);
            Instant seenBefore = lastSeen(deviceId);
            long versionBefore = version(deviceId);
            int writesBefore = writes(deviceId);
            int auditBefore = auditRowsFor(deviceId);

            assertThatThrownBy(() -> tx().execute(st -> certService.autoEnroll(cert, tenantA,
                    autoRequest(fp, "DESKTOP-" + fp.substring(6, 14)))))
                    .as("autoEnroll, bound device %s", boundStatus)
                    .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                        assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getReason()).isEqualTo("TENANT_BOUNDARY");
                        assertThat(ex.getMessage()).doesNotContain(deviceId.toString());
                    });
            assertThatThrownBy(() -> tx().execute(st -> certService.authenticateLifecycle(cert, tenantA)))
                    .as("lifecycle, bound device %s", boundStatus)
                    .isInstanceOfSatisfying(ResponseStatusException.class, ex -> {
                        assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getReason()).isEqualTo("TENANT_BOUNDARY");
                    });

            assertThat(status(deviceId)).isEqualTo(statusBefore);
            assertThat(lastSeen(deviceId)).isEqualTo(seenBefore);
            assertThat(version(deviceId)).isEqualTo(versionBefore);
            assertThat(writes(deviceId)).isEqualTo(writesBefore);
            assertThat(auditRowsFor(deviceId)).as("no success audit linked to the foreign device").isEqualTo(auditBefore);
        }
    }

    // ------------------------------------------------------------------ r4: fingerprint-conflict audit, tenant boundary

    /** Runs autoEnroll and commits its failure audit as the production noRollbackFor would, returning the refusal. */
    private ResponseStatusException refusedAndCommitted(MachineCertAutoEnrollService certService, X509Certificate cert,
                                                        UUID tenant, AutoEnrollmentRequest request) {
        return tx().execute(st -> {
            try {
                certService.autoEnroll(cert, tenant, request);
                return null;
            } catch (ResponseStatusException ex) {
                return ex;                                    // commit: the failure audit row stays
            }
        });
    }

    private String auditListText(UUID tenant) {
        Object events = tx().execute(st -> auditService.listEvents(tenant, null, null,
                MachineCertAutoEnrollService.EVENT_FAILED, 200));
        return String.valueOf(events);
    }

    @Test
    void f3r4_aFingerprintConflictNeverPutsAnotherTenantsDeviceIdIntoTheAudit_newEnrollment() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        MachineCertAutoEnrollService certService =
                new MachineCertAutoEnrollService(certRepository, deviceRepository, auditService, Clock.systemUTC());
        String fp = "fp-r4-new-" + UUID.randomUUID();
        UUID foreign = tx().execute(st -> certService.autoEnroll(TestX509Certs.validClientCert(UUID.randomUUID()), tenantA,
                autoRequest(fp, "DESKTOP-R4A")).body().deviceId());
        // inconsistent binding: the active cert stays in tenant A, its device now belongs to tenant B
        jdbc.update("UPDATE " + DEVICES + " SET tenant_id = ?, org_id = ? WHERE id = ?", tenantB, tenantB, foreign);

        ResponseStatusException refusal = refusedAndCommitted(certService, TestX509Certs.validClientCert(UUID.randomUUID()),
                tenantA, autoRequest(fp, "DESKTOP-R4B"));

        assertThat(refusal).as("the conflict is still refused").isNotNull();
        assertThat(refusal.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refusal.getReason()).isEqualTo("FINGERPRINT_CONFLICT");
        assertThat(refusal.getMessage()).doesNotContain(foreign.toString());
        String audit = auditListText(tenantA);
        assertThat(audit).contains("FINGERPRINT_CONFLICT");
        assertThat(audit).as("committed failure audit of tenant A").doesNotContain(foreign.toString());
    }

    @Test
    void f3r4_aFingerprintConflictNeverPutsAnotherTenantsDeviceIdIntoTheAudit_rotation() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        MachineCertAutoEnrollService certService =
                new MachineCertAutoEnrollService(certRepository, deviceRepository, auditService, Clock.systemUTC());
        UUID guid = UUID.randomUUID();
        String fpOwn = "fp-r4-own-" + UUID.randomUUID();
        String fpOther = "fp-r4-oth-" + UUID.randomUUID();
        tx().execute(st -> certService.autoEnroll(TestX509Certs.builder().objectGuid(guid).clientAuth(true)
                .validForDays(30).build(), tenantA, autoRequest(fpOwn, "DESKTOP-R4C")));
        UUID foreign = tx().execute(st -> certService.autoEnroll(TestX509Certs.validClientCert(UUID.randomUUID()), tenantA,
                autoRequest(fpOther, "DESKTOP-R4D")).body().deviceId());
        jdbc.update("UPDATE " + DEVICES + " SET tenant_id = ?, org_id = ? WHERE id = ?", tenantB, tenantB, foreign);

        // same SAN, renewed cert, presenting the other device's fingerprint: rotation conflict
        ResponseStatusException refusal = refusedAndCommitted(certService, TestX509Certs.builder().objectGuid(guid)
                .clientAuth(true).validForDays(60).build(), tenantA, autoRequest(fpOther, "DESKTOP-R4C"));

        assertThat(refusal).isNotNull();
        assertThat(refusal.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refusal.getReason()).isEqualTo("FINGERPRINT_CONFLICT");
        String audit = auditListText(tenantA);
        assertThat(audit).contains("FINGERPRINT_CONFLICT");
        assertThat(audit).doesNotContain(foreign.toString());
    }

    @Test
    void f3r4_aSameTenantFingerprintConflictStillNamesTheConflictingDevice() {
        UUID tenantA = UUID.randomUUID();
        MachineCertAutoEnrollService certService =
                new MachineCertAutoEnrollService(certRepository, deviceRepository, auditService, Clock.systemUTC());
        String fp = "fp-r4-same-" + UUID.randomUUID();
        UUID own = tx().execute(st -> certService.autoEnroll(TestX509Certs.validClientCert(UUID.randomUUID()), tenantA,
                autoRequest(fp, "DESKTOP-R4E")).body().deviceId());

        ResponseStatusException refusal = refusedAndCommitted(certService, TestX509Certs.validClientCert(UUID.randomUUID()),
                tenantA, autoRequest(fp, "DESKTOP-R4F"));

        assertThat(refusal.getReason()).isEqualTo("FINGERPRINT_CONFLICT");
        assertThat(auditListText(tenantA)).as("same-tenant conflicts keep the forensic device id").contains(own.toString());
    }

    @SuppressWarnings("unused")
    private static EndpointDevice unused() { return null; }
}
