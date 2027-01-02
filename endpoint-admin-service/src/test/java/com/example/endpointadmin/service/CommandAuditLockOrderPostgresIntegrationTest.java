package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.AuditChainLock;
import com.example.endpointadmin.audit.AuditIntegrityVerifier;
import com.example.endpointadmin.audit.PgAdvisoryAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.dto.v1.admin.ApproveEndpointCommandRequest;
import com.example.endpointadmin.dto.v1.admin.CreateEndpointCommandRequest;
import com.example.endpointadmin.dto.v1.admin.CreateLocalPasswordChangeRequest;
import com.example.endpointadmin.dto.v1.admin.SetDisplayPolicyRequest;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResponse;
import com.example.endpointadmin.dto.v1.agent.AgentCommandResultRequest;
import com.example.endpointadmin.model.ApprovalDecision;
import com.example.endpointadmin.model.CommandResultStatus;
import com.example.endpointadmin.model.CommandType;
import com.example.endpointadmin.model.DisplayPolicyOperation;
import com.example.endpointadmin.repository.EndpointCommandRepository;
import com.example.endpointadmin.security.AdminTenantContext;
import com.example.endpointadmin.security.AesGcmDeviceSecretProtector;
import com.example.endpointadmin.security.DeviceCredentialResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AUDIT-002 - the claim and the result now append to the tenant audit chain, so
 * every path that holds the chain lock and still wants a command row can meet
 * them the wrong way round. Real services on real PostgreSQL; the interleaving
 * is forced at the chain lock and released once PostgreSQL itself reports the
 * other transaction as waiting, so no result depends on a sleep.
 *
 * <p>A transaction that PostgreSQL aborts (40P01) is a failure here, never an
 * accepted outcome. Only a {@link ResponseStatusException} is a business answer.
 */
@Testcontainers
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
        CommandAuditLockOrderPostgresIntegrationTest.Gates.class,
        TimeConfig.class,
        PgAdvisoryAuditChainLock.class,
        AuditIntegrityVerifier.class,
        EndpointAuditService.class,
        EndpointAdminCommandService.class,
        EndpointInstallPreflightService.class,
        EndpointDisplayPolicyService.class,
        DisplayPolicyAssetService.class,
        DisplayPolicyApprovalListener.class,
        EndpointDeviceLifecycleService.class,
        EndpointDeviceLifecycleCascade.class,
        EndpointDeviceService.class,
        EndpointAgentCommandService.class,
        EndpointAgentCommandMetrics.class,
        EndpointSoftwareInventoryService.class,
        com.example.endpointadmin.security.SoftwareInventoryPayloadPolicy.class,
        com.example.endpointadmin.security.WinGetEgressPayloadPolicy.class,
        com.example.endpointadmin.security.InstallEvidencePayloadPolicy.class,
        EndpointInstallAuditService.class,
        com.example.endpointadmin.security.HardwareInventoryPayloadPolicy.class,
        EndpointHardwareInventoryService.class,
        com.example.endpointadmin.security.DeviceHealthPayloadPolicy.class,
        EndpointDeviceHealthService.class,
        com.example.endpointadmin.security.OutdatedSoftwarePayloadPolicy.class,
        EndpointOutdatedSoftwareService.class,
        com.example.endpointadmin.security.HotfixPosturePayloadPolicy.class,
        EndpointHotfixPostureService.class,
        com.example.endpointadmin.security.DiagnosticsPayloadPolicy.class,
        EndpointDiagnosticsService.class,
        com.example.endpointadmin.security.ServicesPayloadPolicy.class,
        EndpointServicesService.class,
        com.example.endpointadmin.security.StartupExposurePayloadPolicy.class,
        EndpointStartupExposureService.class,
        com.example.endpointadmin.security.AppControlPayloadPolicy.class,
        EndpointAppControlService.class,
        com.example.endpointadmin.security.SecurityNetworkPayloadPolicy.class,
        com.example.endpointadmin.security.BackupDryRunManifestPayloadPolicy.class,
        com.example.endpointadmin.security.UninstallEvidencePayloadPolicy.class,
        EndpointUninstallAuditService.class,
        EndpointCommandSecretService.class,
        AesGcmDeviceSecretProtector.class
})
class CommandAuditLockOrderPostgresIntegrationTest {

    private static final String PROPOSER = "proposer";
    private static final String APPROVER = "approver";

    @MockitoBean
    private EndpointEnrollmentService enrollmentService;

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
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "24");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.show-sql", () -> "false");
        registry.add("spring.flyway.default-schema", () -> "public");
        registry.add("spring.flyway.schemas", () -> "public");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "public");
        registry.add("endpoint-admin.secrets.encryption-key", () -> "test-endpoint-command-secret-key");
        registry.add("endpoint-admin.display-policy.enabled", () -> "true");
        registry.add("endpoint-admin.commands.admin-creatable-types", () -> "COLLECT_INVENTORY,LOCK_USER_LOGIN");
    }

    /** The production lock with one-shot hooks for the calling thread, before and after it is taken. */
    static class ChainGate implements AuditChainLock {
        private final PgAdvisoryAuditChainLock real;
        private final ThreadLocal<Runnable> before = new ThreadLocal<>();
        private final ThreadLocal<Runnable> after = new ThreadLocal<>();

        ChainGate(PgAdvisoryAuditChainLock real) {
            this.real = real;
        }

        @Override
        public void lockTenantChain(UUID tenantId) {
            runOnce(before);
            real.lockTenantChain(tenantId);
            runOnce(after);
        }

        @Override
        public void lockDeviceReference(UUID deviceId) {
            real.lockDeviceReference(deviceId);
        }

        private static void runOnce(ThreadLocal<Runnable> hook) {
            Runnable action = hook.get();
            hook.remove();
            if (action != null) {
                action.run();
            }
        }
    }

    @TestConfiguration
    static class Gates {
        @Bean
        @Primary
        ChainGate chainGate(PgAdvisoryAuditChainLock real) {
            return new ChainGate(real);
        }
    }

    @Autowired private ChainGate gate;
    @Autowired private EndpointAgentCommandService agentService;
    @Autowired private EndpointAdminCommandService adminService;
    @Autowired private EndpointDisplayPolicyService displayPolicyService;
    @Autowired private EndpointDeviceLifecycleService lifecycleService;
    @Autowired private EndpointCommandRepository commandRepository;
    @Autowired private AuditIntegrityVerifier verifier;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;

    private ExecutorService pool;
    private UUID tenant;
    private UUID device;

    @BeforeEach
    void setUp() {
        pool = Executors.newCachedThreadPool();
        tenant = UUID.randomUUID();
        device = seedDevice(tenant);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        pool.shutdownNow();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }

    // -- display-policy approval against the claim -----------------------------

    @Test
    void anApprovalThatHoldsTheChainSupersedesTheQueuedCommandTheAgentIsClaiming() throws Exception {
        UUID old = approvedPolicy(600);
        UUID proposed = proposePolicy(900);

        Race race = race(Hold.AFTER_CHAIN, () -> approve(proposed), this::claim);

        race.assertNoTechnicalAbort();
        assertThat(race.first.error()).isNull();
        assertThat(race.second.error()).isNull();
        assertThat(race.second.value()).isNull();
        assertThat(status(old)).isEqualTo("CANCELLED");
        assertThat(events(old)).containsExactlyInAnyOrder("ENDPOINT_DISPLAY_POLICY_ENFORCE_PROPOSED",
                "ENDPOINT_COMMAND_APPROVED", "ENDPOINT_DISPLAY_POLICY_COMMAND_SUPERSEDED");
        assertThat(claim().commandId()).isEqualTo(proposed);
        assertThat(events(proposed)).containsExactlyInAnyOrder("ENDPOINT_DISPLAY_POLICY_ENFORCE_PROPOSED",
                "ENDPOINT_COMMAND_APPROVED", "ENDPOINT_COMMAND_CLAIM_ISSUED");
        assertChain(tenant);
    }

    @Test
    void aClaimOfTheQueuedCommandComesFirstAndTheApprovalIsRefusedWithoutATrace() throws Exception {
        UUID old = approvedPolicy(600);
        UUID proposed = proposePolicy(900);

        Race race = race(Hold.BEFORE_CHAIN, this::claim, () -> approve(proposed));

        race.assertNoTechnicalAbort();
        AgentCommandResponse claim = (AgentCommandResponse) race.first.value();
        assertThat(claim.commandId()).isEqualTo(old);
        assertRefusedWithoutATrace(race.second, proposed);
        assertThat(count(old, "ENDPOINT_COMMAND_CLAIM_ISSUED")).isEqualTo(1);

        submit(claim);
        approve(proposed);
        assertThat(claim().commandId()).isEqualTo(proposed);
        assertChain(tenant);
    }

    @Test
    void aRedeliveryOfTheDeliveredCommandComesFirstAndTheApprovalIsRefused() throws Exception {
        UUID old = approvedPolicy(600);
        AgentCommandResponse first = claim();
        jdbc.update("UPDATE endpoint_commands SET locked_until = now() - interval '1 minute' WHERE id = ?", old);
        UUID proposed = proposePolicy(900);

        Race race = race(Hold.BEFORE_CHAIN, this::claim, () -> approve(proposed));

        race.assertNoTechnicalAbort();
        AgentCommandResponse second = (AgentCommandResponse) race.first.value();
        assertThat(second.commandId()).isEqualTo(old);
        assertThat(second.claimId()).isNotEqualTo(first.claimId());
        assertRefusedWithoutATrace(race.second, proposed);
        assertThat(count(old, "ENDPOINT_COMMAND_CLAIM_ISSUED")).isEqualTo(2);
        assertChain(tenant);
    }

    @Test
    void anApprovalMeetsTheRedeliveryOfADeliveredCommandAndOnlyTheApprovalIsRefused() throws Exception {
        UUID old = approvedPolicy(600);
        claim();
        jdbc.update("UPDATE endpoint_commands SET locked_until = now() - interval '1 minute' WHERE id = ?", old);
        UUID proposed = proposePolicy(900);

        Race race = race(Hold.AFTER_CHAIN, () -> approve(proposed), this::claim);

        race.assertNoTechnicalAbort();
        assertRefusedWithoutATrace(race.first, proposed);
        assertThat(race.second.error()).isNull();
        assertThat(((AgentCommandResponse) race.second.value()).commandId()).isEqualTo(old);
        assertThat(count(old, "ENDPOINT_COMMAND_CLAIM_ISSUED")).isEqualTo(2);
        assertChain(tenant);
    }

    // -- display-policy approval against the result ----------------------------

    @Test
    void aResultOfTheDeliveredCommandIsNeverLostToAnApproval() throws Exception {
        UUID old = approvedPolicy(600);
        AgentCommandResponse claim = claim();
        UUID proposed = proposePolicy(900);

        Race race = race(Hold.AFTER_CHAIN, () -> approve(proposed), () -> submit(claim));

        race.assertNoTechnicalAbort();
        assertRefusedWithoutATrace(race.first, proposed);
        assertThat(race.second.error()).isNull();
        assertStoredOnce(old);
        approve(proposed);
        assertThat(claim().commandId()).isEqualTo(proposed);
        assertChain(tenant);
    }

    @Test
    void aResultThatIsBeingStoredKeepsItsPlaceWhileAnApprovalWaits() throws Exception {
        UUID old = approvedPolicy(600);
        AgentCommandResponse claim = claim();
        UUID proposed = proposePolicy(900);

        Race race = race(Hold.BEFORE_CHAIN, () -> submit(claim), () -> approve(proposed));

        race.assertNoTechnicalAbort();
        assertThat(race.first.error()).isNull();
        assertStoredOnce(old);
        assertRefusedWithoutATrace(race.second, proposed);
        approve(proposed);
        assertThat(claim().commandId()).isEqualTo(proposed);
        assertChain(tenant);
    }

    // -- decommission against the result ---------------------------------------

    @Test
    void aDecommissionThatClearedASecretStillReachesTheCommandWhoseResultArrives() throws Exception {
        UUID password = passwordCommand();
        UUID lock = approvedLock();
        AgentCommandResponse claim = claim();
        assertThat(claim.commandId()).isEqualTo(lock);

        Race race = race(Hold.AFTER_CHAIN, this::decommission, () -> submit(claim));

        race.assertNoTechnicalAbort();
        assertThat(race.first.error()).isNull();
        assertThat(statusOf(race.second)).isEqualTo(HttpStatus.CONFLICT);
        assertThat(status(password)).isEqualTo("CANCELLED");
        assertThat(status(lock)).isEqualTo("CANCELLED");
        assertThat(count(password, "ENDPOINT_COMMAND_SECRET_CLEARED")).isEqualTo(1);
        assertThat(count(lock, "ENDPOINT_COMMAND_RESULT_RECORDED")).isZero();
        assertThat(results(lock)).isZero();
        assertChain(tenant);
    }

    @Test
    void aResultThatIsBeingStoredSurvivesADecommission() throws Exception {
        UUID password = passwordCommand();
        UUID lock = approvedLock();
        AgentCommandResponse claim = claim();

        Race race = race(Hold.BEFORE_CHAIN, () -> submit(claim), this::decommission);

        race.assertNoTechnicalAbort();
        assertThat(race.first.error()).isNull();
        assertThat(race.second.error()).isNull();
        assertStoredOnce(lock);
        assertThat(status(password)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM endpoint_devices WHERE id = ?", String.class, device))
                .isEqualTo("DECOMMISSIONED");
        assertChain(tenant);
    }

    @Test
    void aRefusedResultAndADecommissionThatClearedASecretDoNotBlockEachOther() throws Exception {
        UUID password = passwordCommand();
        UUID inventory = inventoryCommand();
        AgentCommandResponse claim = claim();
        assertThat(claim.commandId()).isEqualTo(inventory);

        Race race = race(Hold.AFTER_CHAIN, this::decommission, () -> submitForbidden(claim));

        race.assertNoTechnicalAbort();
        assertThat(race.first.error()).isNull();
        assertThat(statusOf(race.second)).isEqualTo(HttpStatus.CONFLICT);
        assertThat(status(password)).isEqualTo("CANCELLED");
        assertThat(status(inventory)).isEqualTo("CANCELLED");
        assertThat(count(inventory, "ENDPOINT_COMMAND_RESULT_REJECTED")).isZero();
        assertChain(tenant);
    }

    @Test
    void aRefusedResultThatIsBeingRecordedSurvivesADecommission() throws Exception {
        passwordCommand();
        UUID inventory = inventoryCommand();
        AgentCommandResponse claim = claim();

        Race race = race(Hold.BEFORE_CHAIN, () -> submitForbidden(claim), this::decommission);

        race.assertNoTechnicalAbort();
        assertThat(statusOf(race.first)).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(race.second.error()).isNull();
        assertThat(status(inventory)).isEqualTo("FAILED");
        assertThat(count(inventory, "ENDPOINT_COMMAND_RESULT_REJECTED")).isEqualTo(1);
        assertThat(results(inventory)).isZero();
        assertChain(tenant);
    }

    // -- tenants and load ------------------------------------------------------

    @Test
    void anotherTenantAndAnEmptyPollDoNotWaitForAHeldChain() throws Exception {
        approvedPolicy(600);
        UUID proposed = proposePolicy(900);
        UUID idleDevice = seedDevice(tenant);
        UUID otherTenant = UUID.randomUUID();
        UUID otherDevice = seedDevice(otherTenant);
        UUID other = approvedPolicy(otherTenant, otherDevice, 600);

        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<Outcome> approval = pool.submit(() -> {
            gate.after.set(() -> {
                held.countDown();
                await(release);
            });
            return attempt(() -> approve(proposed));
        });
        try {
            assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
            AgentCommandResponse claim = pool.submit(() -> claim(otherDevice)).get(20, TimeUnit.SECONDS);
            assertThat(claim.commandId()).isEqualTo(other);
            pool.submit(() -> submit(otherDevice, claim)).get(20, TimeUnit.SECONDS);
            assertThat(pool.submit(() -> claim(idleDevice)).get(20, TimeUnit.SECONDS)).isNull();
            assertThat(approval.isDone()).isFalse();
        } finally {
            release.countDown();
        }
        assertThat(approval.get(30, TimeUnit.SECONDS).error()).isNull();
        assertChain(tenant);
        assertChain(otherTenant);
    }

    @Test
    void devicesOfOneTenantClaimReportAndApproveTogetherWithoutAnAbortOrADuplicate() throws Exception {
        List<UUID> devices = new ArrayList<>(List.of(device));
        for (int i = 1; i < 6; i++) {
            devices.add(seedDevice(tenant));
        }
        for (UUID each : devices) {
            approvedPolicy(tenant, each, 600);
        }
        List<Outcome> outcomes = new ArrayList<>();
        for (int round = 1; round <= 4; round++) {
            List<Callable<Outcome>> work = new ArrayList<>();
            for (UUID each : devices) {
                UUID proposed = proposePolicy(tenant, each, 600 + round * 60);
                work.add(() -> attempt(() -> approve(proposed)));
                work.add(() -> attempt(() -> {
                    AgentCommandResponse claim = claim(each);
                    return claim == null ? null : submit(each, claim);
                }));
            }
            for (Future<Outcome> done : pool.invokeAll(work)) {
                outcomes.add(done.get());
            }
            assertNoTechnicalAbort(outcomes);
            // a refused approval is retried once nothing is in flight, so the next round can propose
            for (UUID each : devices) {
                AgentCommandResponse left = claim(each);
                if (left != null) {
                    submit(each, left);
                }
                for (UUID pending : jdbc.queryForList("SELECT id FROM endpoint_commands WHERE device_id = ? "
                        + "AND approval_status = 'PENDING'", UUID.class, each)) {
                    approve(pending);
                }
            }
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint_commands c WHERE c.tenant_id = ? AND "
                + "(SELECT count(*) FROM endpoint_audit_events e WHERE e.command_id = c.id "
                + "AND e.event_type = 'ENDPOINT_COMMAND_CLAIM_ISSUED') <> c.attempt_count", Integer.class, tenant))
                .as("commands whose claim events differ from their attempts").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint_commands c WHERE c.tenant_id = ? AND "
                + "(SELECT count(*) FROM endpoint_audit_events e WHERE e.command_id = c.id "
                + "AND e.event_type = 'ENDPOINT_COMMAND_RESULT_RECORDED') <> "
                + "(SELECT count(*) FROM endpoint_command_results r WHERE r.command_id = c.id)", Integer.class, tenant))
                .as("commands whose result events differ from their results").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint_commands c WHERE c.tenant_id = ? AND "
                + "(SELECT count(*) FROM endpoint_audit_events e WHERE e.command_id = c.id "
                + "AND e.event_type = 'ENDPOINT_DISPLAY_POLICY_COMMAND_SUPERSEDED') <> "
                + "CASE WHEN c.status = 'CANCELLED' THEN 1 ELSE 0 END", Integer.class, tenant))
                .as("superseded commands without exactly one event").isZero();
        assertChain(tenant);
    }

    @Test
    void olderPolicyCommandsAreLockedInTheOrderAClaimLocksThem() {
        UUID later = approvedPolicy(600);
        UUID proposed = proposePolicy(900);
        UUID earlier = UUID.randomUUID();
        jdbc.update("INSERT INTO endpoint_commands (id, tenant_id, org_id, device_id, command_type, idempotency_key, "
                + "status, approval_status, payload, priority, attempt_count, max_attempts, visible_after_at, "
                + "issued_by_subject, issued_at, created_at, updated_at, version) "
                + "SELECT ?, tenant_id, org_id, device_id, command_type, 'earlier-' || id, status, approval_status, "
                + "payload, priority, attempt_count, max_attempts, visible_after_at, issued_by_subject, "
                + "issued_at - interval '1 hour', created_at, updated_at, version FROM endpoint_commands WHERE id = ?",
                earlier, later);

        assertThat(commandRepository.findActiveDisplayPolicyCommandIdsForDevice(device, proposed))
                .containsExactly(earlier, later);
    }

    // -- race harness ----------------------------------------------------------

    private enum Hold { BEFORE_CHAIN, AFTER_CHAIN }

    private record Outcome(Object value, Throwable error) {
    }

    private record Race(Outcome first, Outcome second) {
        void assertNoTechnicalAbort() {
            CommandAuditLockOrderPostgresIntegrationTest.assertNoTechnicalAbort(List.of(first, second));
        }
    }

    /**
     * Runs {@code first} up to the chain lock, starts {@code second}, and lets
     * {@code first} go on when PostgreSQL shows a session waiting for a lock. If
     * {@code first} ends without reaching the chain, {@code second} just follows.
     */
    private Race race(Hold hold, Callable<?> first, Callable<?> second) throws Exception {
        CountDownLatch startSecond = new CountDownLatch(1);
        Future<Outcome> one = pool.submit(() -> {
            Runnable hook = () -> {
                startSecond.countDown();
                awaitAWaitingSession();
            };
            (hold == Hold.BEFORE_CHAIN ? gate.before : gate.after).set(hook);
            try {
                return attempt(first);
            } finally {
                startSecond.countDown();
            }
        });
        Future<Outcome> two = pool.submit(() -> {
            await(startSecond);
            return attempt(second);
        });
        return new Race(one.get(60, TimeUnit.SECONDS), two.get(60, TimeUnit.SECONDS));
    }

    private static Outcome attempt(Callable<?> work) {
        try {
            return new Outcome(work.call(), null);
        } catch (Exception ex) {
            return new Outcome(null, ex);
        }
    }

    private static void assertNoTechnicalAbort(List<Outcome> outcomes) {
        assertThat(outcomes.stream().map(Outcome::error)
                .filter(error -> error != null && !(error instanceof ResponseStatusException))
                .map(CommandAuditLockOrderPostgresIntegrationTest::describe))
                .as("transactions that ended for a technical reason").isEmpty();
    }

    private static String describe(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return "SQLState " + sql.getSQLState() + ": " + sql.getMessage();
            }
        }
        return error.toString();
    }

    private void awaitAWaitingSession() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT count(*) FROM pg_stat_activity "
                         + "WHERE datname = current_database() AND wait_event_type = 'Lock'")) {
                rows.next();
                if (rows.getInt(1) > 0) {
                    return;
                }
                Thread.sleep(20);
            } catch (SQLException | InterruptedException ex) {
                throw new IllegalStateException(ex);
            }
        }
        throw new AssertionError("the other transaction never waited for a lock");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(40, TimeUnit.SECONDS)) {
                throw new AssertionError("the other thread never got there");
            }
        } catch (InterruptedException ex) {
            throw new IllegalStateException(ex);
        }
    }

    // -- assertions ------------------------------------------------------------

    private void assertRefusedWithoutATrace(Outcome approval, UUID proposed) {
        assertThat(statusOf(approval)).isEqualTo(HttpStatus.CONFLICT);
        assertThat(approval.error()).hasMessageContaining("currently being applied");
        assertThat(jdbc.queryForObject("SELECT approval_status || '/' || status FROM endpoint_commands WHERE id = ?",
                String.class, proposed)).isEqualTo("PENDING/QUEUED");
        assertThat(events(proposed)).containsExactly("ENDPOINT_DISPLAY_POLICY_ENFORCE_PROPOSED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint_command_approvals WHERE command_id = ?",
                Integer.class, proposed)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint_display_policies p "
                + "JOIN endpoint_display_policy_revisions r ON r.id = p.current_revision_id WHERE r.command_id = ?",
                Integer.class, proposed)).isZero();
    }

    private static org.springframework.http.HttpStatusCode statusOf(Outcome outcome) {
        assertThat(outcome.error()).isInstanceOf(ResponseStatusException.class);
        return ((ResponseStatusException) outcome.error()).getStatusCode();
    }

    private void assertStoredOnce(UUID command) {
        assertThat(status(command)).isEqualTo("SUCCEEDED");
        assertThat(results(command)).isEqualTo(1);
        assertThat(count(command, "ENDPOINT_COMMAND_RESULT_RECORDED")).isEqualTo(1);
    }

    private void assertChain(UUID tenantId) {
        assertThat(verifier.verifyTenant(tenantId).valid()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) - count(DISTINCT coalesce(prev_event_hash, '')) "
                + "FROM endpoint_audit_events WHERE tenant_id = ?", Integer.class, tenantId))
                .as("forks in the chain").isZero();
    }

    private int results(UUID command) {
        return jdbc.queryForObject("SELECT count(*) FROM endpoint_command_results WHERE command_id = ?",
                Integer.class, command);
    }

    private String status(UUID command) {
        return jdbc.queryForObject("SELECT status FROM endpoint_commands WHERE id = ?", String.class, command);
    }

    private List<String> events(UUID command) {
        return jdbc.queryForList("SELECT event_type FROM endpoint_audit_events WHERE command_id = ? "
                + "ORDER BY occurred_at", String.class, command);
    }

    private long count(UUID command, String eventType) {
        return events(command).stream().filter(eventType::equals).count();
    }

    // -- real service calls ----------------------------------------------------

    private Object approve(UUID command) {
        return adminService.approveCommand(new AdminTenantContext(tenant, APPROVER), command,
                new ApproveEndpointCommandRequest(ApprovalDecision.APPROVE, null));
    }

    private Object decommission() {
        return lifecycleService.decommission(tenant, APPROVER, device, "retired");
    }

    private UUID approvedPolicy(int timeoutSeconds) {
        return approvedPolicy(tenant, device, timeoutSeconds);
    }

    private UUID approvedPolicy(UUID tenantId, UUID deviceId, int timeoutSeconds) {
        UUID command = proposePolicy(tenantId, deviceId, timeoutSeconds);
        adminService.approveCommand(new AdminTenantContext(tenantId, APPROVER), command,
                new ApproveEndpointCommandRequest(ApprovalDecision.APPROVE, null));
        return command;
    }

    private UUID proposePolicy(int timeoutSeconds) {
        return proposePolicy(tenant, device, timeoutSeconds);
    }

    private UUID proposePolicy(UUID tenantId, UUID deviceId, int timeoutSeconds) {
        return displayPolicyService.enforce(new AdminTenantContext(tenantId, PROPOSER), deviceId,
                new SetDisplayPolicyRequest(DisplayPolicyOperation.ENFORCE, "kiosk",
                        new SetDisplayPolicyRequest.Screensaver(true, timeoutSeconds, true,
                                "c:\\windows\\system32\\scrnsave.scr"),
                        null)).openProposal().commandId();
    }

    private UUID passwordCommand() {
        return adminService.createLocalPasswordChange(new AdminTenantContext(tenant, PROPOSER), device,
                new CreateLocalPasswordChangeRequest("local.admin", null, "recovery", null, null)).command().id();
    }

    private UUID approvedLock() {
        UUID command = adminService.createCommand(new AdminTenantContext(tenant, PROPOSER), device,
                new CreateEndpointCommandRequest(CommandType.LOCK_USER_LOGIN, null, "lock",
                        Map.of("username", "someone"), 200, 3, null, null, null)).id();
        approve(command);
        return command;
    }

    private AgentCommandResponse claim() {
        return claim(device);
    }

    private AgentCommandResponse claim(UUID deviceId) {
        return agentService.claimNext(principal(deviceId)).orElse(null);
    }

    private Object submit(AgentCommandResponse claim) {
        return submit(device, claim);
    }

    private Object submit(UUID deviceId, AgentCommandResponse claim) {
        agentService.submitResult(principal(deviceId), claim.commandId(), new AgentCommandResultRequest(
                claim.claimId(), claim.attemptNumber(), CommandResultStatus.SUCCEEDED, "done",
                null, null, null, 0, Instant.now(), Instant.now()));
        return claim;
    }

    private UUID inventoryCommand() {
        return adminService.createCommand(new AdminTenantContext(tenant, PROPOSER), device,
                new CreateEndpointCommandRequest(CommandType.COLLECT_INVENTORY, null, "inventory",
                        null, 200, 3, null, null, null)).id();
    }

    private Object submitForbidden(AgentCommandResponse claim) {
        agentService.submitResult(principal(device), claim.commandId(), new AgentCommandResultRequest(
                claim.claimId(), claim.attemptNumber(), CommandResultStatus.SUCCEEDED, "done",
                Map.of("inventory", Map.of("software", Map.of("licenseKey", "x"))),
                null, null, 0, Instant.now(), Instant.now()));
        return claim;
    }

    private static DeviceCredentialResult principal(UUID deviceId) {
        return new DeviceCredentialResult(deviceId.toString(), UUID.randomUUID().toString(), Instant.now());
    }

    private UUID seedDevice(UUID tenantId) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO endpoint_devices (id, tenant_id, org_id, hostname, machine_fingerprint, status, "
                        + "os_type, os_version, agent_version, last_seen_at, enrolled_at, created_at, updated_at, version) "
                        + "VALUES (?, ?, ?, ?, ?, 'ONLINE', 'WINDOWS', 'Windows 11', '1.0.0', ?, ?, ?, ?, 0)",
                id, tenantId, tenantId, "host-" + id, "fp-" + id, now, now, now, now);
        jdbc.update("INSERT INTO endpoint_heartbeats (id, tenant_id, device_id, received_at, payload) "
                        + "VALUES (?, ?, ?, ?, ?::jsonb)",
                UUID.randomUUID(), tenantId, id, now, "{\"capabilities\":[\"SET_DISPLAY_POLICY\"]}");
        return id;
    }
}
