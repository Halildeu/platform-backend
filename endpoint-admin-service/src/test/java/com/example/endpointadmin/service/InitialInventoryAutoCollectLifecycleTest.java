package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.NoOpAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.model.ApprovalStatus;
import com.example.endpointadmin.model.CommandStatus;
import com.example.endpointadmin.model.CommandType;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointCommand;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.model.OsType;
import com.example.endpointadmin.repository.EndpointCommandRepository;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.testsupport.IsolatedH2DataJpaTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
 * platform-backend#1206 / Cross-AI review findings F1 and F3 — command
 * lifecycle and retry timing of the automatic first inventory, on real
 * committed transactions (H2; the PostgreSQL twins live in
 * {@code InitialInventoryAutoCollectPostgresIntegrationTest}).
 *
 * <p>F1: a COLLECT_INVENTORY that can no longer be delivered (lease gone and
 * attempts exhausted, or past its expiry) must not block the device forever;
 * a command that can still be delivered must keep blocking and must never be
 * expired. Only system-issued commands are terminated; operator commands are
 * left exactly as they are.
 *
 * <p>F3: the retry backoff is measured on server time, never on the
 * agent-reported finish time.
 */
@IsolatedH2DataJpaTest
@Import({
        TimeConfig.class,
        InitialInventoryAutoCollectService.class,
        EndpointAuditService.class,
        NoOpAuditChainLock.class
})
// Upper bound per test: on the unfixed code a pool-starved heartbeat waits for the
// connection timeout again and again; the test must fail, not crawl for hours.
@Timeout(value = 60, unit = java.util.concurrent.TimeUnit.SECONDS)
class InitialInventoryAutoCollectLifecycleTest {

    private static final String SYSTEM = "system:auto-initial-inventory";
    private static final String OPERATOR = "admin@example.test";

    @Autowired private InitialInventoryAutoCollectService service;
    @Autowired private EndpointDeviceRepository deviceRepository;
    @Autowired private EndpointCommandRepository commandRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    // ---------------------------------------------------------------- F1

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void exhaustedDeliveryMustNotBlockInitialInventoryForever() {
        EndpointDevice device = device();
        UUID stale = command(device, SYSTEM, CommandStatus.DELIVERED, 3, 3);
        at(stale, "locked_until", Duration.ofDays(-2));
        at(stale, "issued_at", Duration.ofDays(-2).minusMinutes(5));

        Optional<UUID> queued = service.enqueueIfNeeded(device.getTenantId(), device.getId());

        assertThat(queued).as("exhausted and unclaimable delivery must recover after two days").isPresent();
        assertThat(collectCount(device)).isEqualTo(2);
        assertThat(status(stale)).isEqualTo("EXPIRED");
        assertThat(lockedBy(stale)).isNull();
        assertThat(expiredAudits(stale)).isEqualTo(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void expiredQueuedCollectMustNotBlockInitialInventoryForever() {
        EndpointDevice device = device();
        UUID stale = command(device, SYSTEM, CommandStatus.QUEUED, 0, 3);
        at(stale, "expires_at", Duration.ofDays(-2));
        at(stale, "issued_at", Duration.ofDays(-3));

        Optional<UUID> queued = service.enqueueIfNeeded(device.getTenantId(), device.getId());

        assertThat(queued).as("an expired queued collect must not permanently suppress auto collection").isPresent();
        assertThat(collectCount(device)).isEqualTo(2);
        assertThat(status(stale)).isEqualTo("EXPIRED");
        assertThat(expiredAudits(stale)).isEqualTo(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void anOperatorCommandThatCanNoLongerBeDeliveredIsLeftUntouchedButDoesNotBlock() {
        EndpointDevice device = device();
        UUID manual = command(device, OPERATOR, CommandStatus.QUEUED, 0, 3);
        at(manual, "expires_at", Duration.ofDays(-2));
        at(manual, "issued_at", Duration.ofDays(-3));
        long versionBefore = version(manual);

        Optional<UUID> queued = service.enqueueIfNeeded(device.getTenantId(), device.getId());

        assertThat(queued).isPresent();
        assertThat(status(manual)).as("operator commands keep their lifecycle").isEqualTo("QUEUED");
        assertThat(version(manual)).isEqualTo(versionBefore);
        assertThat(expiredAudits(manual)).isZero();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aDeliveryWithALiveLeaseIsNeverExpiredEvenWithItsAttemptsUsedUp() {
        EndpointDevice device = device();
        UUID live = command(device, SYSTEM, CommandStatus.DELIVERED, 3, 3);
        at(live, "locked_until", Duration.ofMinutes(4));
        long versionBefore = version(live);

        assertThat(service.enqueueIfNeeded(device.getTenantId(), device.getId())).isEmpty();

        assertThat(collectCount(device)).isEqualTo(1);
        assertThat(status(live)).isEqualTo("DELIVERED");
        assertThat(version(live)).isEqualTo(versionBefore);
        assertThat(expiredAudits(live)).isZero();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aDeliveryClaimedJustBeforeItsExpiryKeepsBlockingWhileTheLeaseLasts() {
        // Expiry and claim at the same moment: the claim query accepted the
        // command a moment before expires_at and gave it a fresh lease.
        EndpointDevice device = device();
        UUID claimed = command(device, SYSTEM, CommandStatus.DELIVERED, 1, 3);
        at(claimed, "expires_at", Duration.ofSeconds(-1));
        at(claimed, "locked_until", Duration.ofSeconds(299));

        assertThat(service.enqueueIfNeeded(device.getTenantId(), device.getId())).isEmpty();

        assertThat(collectCount(device)).isEqualTo(1);
        assertThat(status(claimed)).isEqualTo("DELIVERED");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aDeliveryThatCanStillBeReclaimedKeepsBlocking() {
        EndpointDevice device = device();
        UUID reclaimable = command(device, SYSTEM, CommandStatus.DELIVERED, 1, 3);
        at(reclaimable, "locked_until", Duration.ofMinutes(-10));

        assertThat(service.enqueueIfNeeded(device.getTenantId(), device.getId())).isEmpty();

        assertThat(collectCount(device)).isEqualTo(1);
        assertThat(status(reclaimable)).isEqualTo("DELIVERED");
        assertThat(expiredAudits(reclaimable)).isZero();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void repeatedEvaluationExpiresOnceAndQueuesOnce() {
        EndpointDevice device = device();
        UUID stale = command(device, SYSTEM, CommandStatus.DELIVERED, 3, 3);
        at(stale, "locked_until", Duration.ofDays(-2));

        service.enqueueIfNeeded(device.getTenantId(), device.getId());
        service.enqueueIfNeeded(device.getTenantId(), device.getId());
        service.enqueueIfNeeded(device.getTenantId(), device.getId());

        assertThat(collectCount(device)).isEqualTo(2);
        assertThat(expiredAudits(stale)).isEqualTo(1);
        assertThat(createdAudits(device)).isEqualTo(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentEvaluationsOfADeadCommandExpireItOnceAndQueueOneReplacement() throws Exception {
        EndpointDevice device = device();
        UUID stale = command(device, SYSTEM, CommandStatus.DELIVERED, 3, 3);
        at(stale, "locked_until", Duration.ofDays(-2));

        int callers = 6;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    try {
                        return service.enqueueIfNeeded(device.getTenantId(), device.getId()).isPresent();
                    } catch (RuntimeException lockTimeout) {
                        // Another caller held the device lock past the H2 lock
                        // timeout; that caller did the work. Not a duplicate.
                        return false;
                    }
                }));
            }
            start.countDown();
            int queued = 0;
            for (Future<Boolean> result : results) {
                if (result.get(60, TimeUnit.SECONDS)) {
                    queued++;
                }
            }
            assertThat(queued).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(collectCount(device)).isEqualTo(2);
        assertThat(expiredAudits(stale)).isEqualTo(1);
        assertThat(createdAudits(device)).isEqualTo(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aClaimHoldingTheCommandRowIsNeitherWaitedOnNorExpiredNorDuplicated() throws Exception {
        // A claim holds the command row with the PESSIMISTIC_WRITE lock the agent
        // paths use. Cross-AI review R1: the evaluation must NOT wait on that row
        // (waiting on it under the device lock is what formed the deadlock with
        // the real claim query, which also locks the device row). It judges the
        // committed state - still claimable, so it blocks - and writes nothing.
        EndpointDevice device = device();
        UUID command = command(device, SYSTEM, CommandStatus.DELIVERED, 2, 3);
        at(command, "locked_until", Duration.ofDays(-2));

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> claim = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                EndpointCommand row = commandRepository.findByIdAndDeviceIdForUpdate(command, device.getId())
                        .orElseThrow();
                row.setStatus(CommandStatus.DELIVERED);
                row.setAttemptCount(3);
                row.setLockedBy(UUID.randomUUID().toString());
                row.setLockedUntil(Instant.now().plus(Duration.ofMinutes(5)));
                commandRepository.saveAndFlush(row);
                locked.countDown();
                await(release);
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Optional<UUID>> evaluation = pool.submit(
                    () -> service.enqueueIfNeeded(device.getTenantId(), device.getId()));
            assertThat(evaluation.get(5, TimeUnit.SECONDS))
                    .as("finishes while the claim still holds the row: no wait, so no lock cycle").isEmpty();
            assertThat(claim.isDone()).as("the claim was still holding its lock").isFalse();
            release.countDown();
            claim.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(status(command)).isEqualTo("DELIVERED");
        assertThat(expiredAudits(command)).isZero();
        assertThat(collectCount(device)).isEqualTo(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aResultCommittedWhileTheEvaluationWaitedIsRespected() throws Exception {
        EndpointDevice device = device();
        UUID command = command(device, SYSTEM, CommandStatus.DELIVERED, 3, 3);
        at(command, "locked_until", Duration.ofDays(-2));

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> result = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                EndpointCommand row = commandRepository.findByIdAndDeviceIdForUpdate(command, device.getId())
                        .orElseThrow();
                row.setStatus(CommandStatus.SUCCEEDED);
                row.setCompletedAt(Instant.now());
                row.setLockedBy(null);
                row.setLockedUntil(null);
                commandRepository.saveAndFlush(row);
                locked.countDown();
                await(release);
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Optional<UUID>> evaluation = pool.submit(
                    () -> service.enqueueIfNeeded(device.getTenantId(), device.getId()));
            Thread.sleep(300);
            release.countDown();
            result.get(10, TimeUnit.SECONDS);

            assertThat(evaluation.get(10, TimeUnit.SECONDS))
                    .as("the result just landed: back off from it, do not queue again").isEmpty();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(status(command)).as("a delivered result is never overwritten").isEqualTo("SUCCEEDED");
        assertThat(expiredAudits(command)).isZero();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aDeviceOfAnotherTenantIsNeitherExpiredNorCollected() {
        EndpointDevice device = device();
        UUID stale = command(device, SYSTEM, CommandStatus.DELIVERED, 3, 3);
        at(stale, "locked_until", Duration.ofDays(-2));

        assertThat(service.enqueueIfNeeded(UUID.randomUUID(), device.getId())).isEmpty();

        assertThat(status(stale)).isEqualTo("DELIVERED");
        assertThat(expiredAudits(stale)).isZero();
        assertThat(collectCount(device)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- F3

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void agentClockMustNotBypassRetryBackoff() {
        EndpointDevice device = device();
        UUID failed = command(device, SYSTEM, CommandStatus.FAILED, 1, 3);
        at(failed, "issued_at", Duration.ofMinutes(-20));
        at(failed, "completed_at", Duration.ofDays(-2));   // agent clock two days behind
        at(failed, "updated_at", Duration.ZERO);           // the server persisted the failure now

        service.enqueueIfNeeded(device.getTenantId(), device.getId());

        assertThat(collectCount(device))
                .as("failure was persisted now; wait 15 minutes even if agent finishedAt is old").isEqualTo(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aFutureAgentClockMustNotPostponeTheRetry() {
        EndpointDevice device = device();
        UUID failed = command(device, SYSTEM, CommandStatus.FAILED, 1, 3);
        at(failed, "issued_at", Duration.ofMinutes(-30));
        at(failed, "completed_at", Duration.ofDays(2));    // agent clock two days ahead
        at(failed, "updated_at", Duration.ofMinutes(-16)); // the server persisted the failure 16 min ago

        service.enqueueIfNeeded(device.getTenantId(), device.getId());

        assertThat(collectCount(device))
                .as("the 15 minute backoff counts from the server time, not a future agent time").isEqualTo(2);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void theAgentReportedFinishTimeIsKeptUnchanged() {
        EndpointDevice device = device();
        UUID failed = command(device, SYSTEM, CommandStatus.FAILED, 1, 3);
        at(failed, "completed_at", Duration.ofDays(-2));
        at(failed, "updated_at", Duration.ofMinutes(-16));
        Timestamp completedBefore = jdbc.queryForObject(
                "SELECT completed_at FROM endpoint_commands WHERE id = ?", Timestamp.class, failed);

        service.enqueueIfNeeded(device.getTenantId(), device.getId());

        assertThat(jdbc.queryForObject("SELECT completed_at FROM endpoint_commands WHERE id = ?",
                Timestamp.class, failed)).isEqualTo(completedBefore);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void evaluatingDuringTheBackoffDoesNotTouchTheSettledCommand() {
        // If loading a settled command rewrote it (updated_at / version), the
        // backoff would restart on every heartbeat and never elapse.
        EndpointDevice device = device();
        UUID failed = command(device, SYSTEM, CommandStatus.FAILED, 1, 3);
        at(failed, "updated_at", Duration.ofMinutes(-5));
        Timestamp updatedBefore = jdbc.queryForObject(
                "SELECT updated_at FROM endpoint_commands WHERE id = ?", Timestamp.class, failed);
        long versionBefore = version(failed);

        service.enqueueIfNeeded(device.getTenantId(), device.getId());
        service.enqueueIfNeeded(device.getTenantId(), device.getId());

        assertThat(collectCount(device)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT updated_at FROM endpoint_commands WHERE id = ?",
                Timestamp.class, failed)).isEqualTo(updatedBefore);
        assertThat(version(failed)).isEqualTo(versionBefore);
    }

    // ---------------------------------------------------------------- fixtures

    private EndpointDevice device() {
        EndpointDevice device = new EndpointDevice();
        device.setTenantId(UUID.randomUUID());
        device.setHostname("PC-" + UUID.randomUUID());
        device.setOsType(OsType.WINDOWS);
        device.setOsVersion("Windows 11");
        device.setAgentVersion("0.3.31");
        device.setMachineFingerprint("fp-" + UUID.randomUUID());
        device.setStatus(DeviceStatus.ONLINE);
        return deviceRepository.saveAndFlush(device);
    }

    private UUID command(EndpointDevice device, String issuer, CommandStatus status, int attempts, int maxAttempts) {
        EndpointCommand command = new EndpointCommand();
        command.setTenantId(device.getTenantId());
        command.setDevice(device);
        command.setCommandType(CommandType.COLLECT_INVENTORY);
        command.setIdempotencyKey("fixture:" + UUID.randomUUID());
        command.setStatus(status);
        command.setApprovalStatus(ApprovalStatus.NOT_REQUIRED);
        command.setPayload(new HashMap<>(Map.of("includeSoftware", true)));
        command.setPriority(100);
        command.setAttemptCount(attempts);
        command.setMaxAttempts(maxAttempts);
        command.setVisibleAfterAt(Instant.now().minus(Duration.ofDays(3)));
        command.setIssuedBySubject(issuer);
        command.setIssuedAt(Instant.now().minus(Duration.ofDays(3)));
        if (status == CommandStatus.DELIVERED) {
            command.setLockedBy(UUID.randomUUID().toString());
        }
        return commandRepository.saveAndFlush(command).getId();
    }

    private void at(UUID commandId, String column, Duration fromNow) {
        jdbc.update("UPDATE endpoint_commands SET " + column + " = ? WHERE id = ?",
                Timestamp.from(Instant.now().plus(fromNow)), commandId);
    }

    private int collectCount(EndpointDevice device) {
        return jdbc.queryForObject("SELECT count(*) FROM endpoint_commands WHERE device_id = ? "
                + "AND command_type = 'COLLECT_INVENTORY'", Integer.class, device.getId());
    }

    private String status(UUID commandId) {
        return jdbc.queryForObject("SELECT status FROM endpoint_commands WHERE id = ?", String.class, commandId);
    }

    private String lockedBy(UUID commandId) {
        return jdbc.queryForObject("SELECT locked_by FROM endpoint_commands WHERE id = ?", String.class, commandId);
    }

    private long version(UUID commandId) {
        return jdbc.queryForObject("SELECT version FROM endpoint_commands WHERE id = ?", Long.class, commandId);
    }

    private int expiredAudits(UUID commandId) {
        return jdbc.queryForObject("SELECT count(*) FROM endpoint_audit_events WHERE command_id = ? "
                + "AND action = 'AUTO_INITIAL_INVENTORY_EXPIRED' AND performed_by_subject = ?",
                Integer.class, commandId, SYSTEM);
    }

    private int createdAudits(EndpointDevice device) {
        return jdbc.queryForObject("SELECT count(*) FROM endpoint_audit_events WHERE device_id = ? "
                + "AND action = 'AUTO_INITIAL_INVENTORY'", Integer.class, device.getId());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
