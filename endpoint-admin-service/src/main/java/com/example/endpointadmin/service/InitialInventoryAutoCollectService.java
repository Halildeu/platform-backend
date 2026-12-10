package com.example.endpointadmin.service;

import com.example.endpointadmin.config.ConditionalOnPrimaryEndpointPlane;
import com.example.endpointadmin.model.ApprovalStatus;
import com.example.endpointadmin.model.CommandStatus;
import com.example.endpointadmin.model.CommandType;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointCommand;
import com.example.endpointadmin.model.EndpointCommandResult;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.repository.EndpointCommandRepository;
import com.example.endpointadmin.repository.EndpointCommandResultRepository;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointSoftwareInventorySnapshotRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * platform-backend#1206 — a newly enrolled device gets its first inventory
 * without an admin pressing "Envanteri Şimdi Topla".
 *
 * <p>Called after every committed heartbeat of a {@code COLLECT_INVENTORY}
 * capable agent (see {@link InitialInventoryAutoCollectListener}). It queues one
 * system-issued full {@code COLLECT_INVENTORY} — the same payload the İşlemler
 * tab sends — only while the device:
 * <ul>
 *   <li>has no software-inventory snapshot yet, i.e. nothing has reached the
 *       device drawer;</li>
 *   <li>has no {@code COLLECT_INVENTORY} that can still be delivered, whoever
 *       issued it; and</li>
 *   <li>is past the retry backoff of its previous collect, if there was one.</li>
 * </ul>
 * Once the first snapshot exists it never fires again for that device; later
 * collections stay operator-initiated, as before.
 *
 * <p>Still deliverable (Cross-AI review F1): a command blocks a new one only
 * while it can make progress — its claim lease is live, or the claim query
 * could still hand it out (not past {@code expiresAt}, attempts left). A
 * command the claim query will never return again (lease gone and attempts
 * used up, or past its expiry) no longer blocks. If it was issued by this
 * service it is moved to the existing terminal {@code EXPIRED} state, with an
 * audit row, under the same row lock the claim and result paths take; operator
 * commands are never modified here.
 *
 * <p>Retry: the n-th collect for a device waits {@code retryBase * 2^(n-1)},
 * capped at {@code retryMax}, after the previous one settled. "Settled" is a
 * server time (Cross-AI review F3): when the server stored the result, or when
 * the command stopped being deliverable — never the agent-reported finish time,
 * which only describes the agent's own clock. A device that can never produce
 * a snapshot therefore costs at most one command per {@code retryMax}, not one
 * per heartbeat. The command carries no expiry, so an offline device receives
 * it when it reconnects instead of getting a new one.
 */
@Service
@ConditionalOnPrimaryEndpointPlane
public class InitialInventoryAutoCollectService {

    static final String SYSTEM_SUBJECT = "system:auto-initial-inventory";
    static final String REASON = "Automatic first inventory after enrollment";
    static final String AUDIT_ACTION = "AUTO_INITIAL_INVENTORY";
    static final String EXPIRED_AUDIT_ACTION = "AUTO_INITIAL_INVENTORY_EXPIRED";
    static final String EXPIRED_EVENT_TYPE = "ENDPOINT_COMMAND_EXPIRED";
    private static final String IDEMPOTENCY_PREFIX = "auto-initial-inventory:";
    private static final int DEFAULT_PRIORITY = 100;
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final Set<CommandStatus> NOT_TERMINAL = EnumSet.of(
            CommandStatus.QUEUED,
            CommandStatus.DELIVERED,
            CommandStatus.ACKED,
            CommandStatus.RUNNING);

    private final EndpointSoftwareInventorySnapshotRepository snapshotRepository;
    private final EndpointDeviceRepository deviceRepository;
    private final EndpointCommandRepository commandRepository;
    private final EndpointCommandResultRepository resultRepository;
    private final EndpointAuditService auditService;
    private final Clock clock;
    private final boolean enabled;
    private final Duration retryBase;
    private final Duration retryMax;

    public InitialInventoryAutoCollectService(
            EndpointSoftwareInventorySnapshotRepository snapshotRepository,
            EndpointDeviceRepository deviceRepository,
            EndpointCommandRepository commandRepository,
            EndpointCommandResultRepository resultRepository,
            EndpointAuditService auditService,
            Clock clock,
            @Value("${endpoint-admin.commands.auto-initial-inventory.enabled:true}") boolean enabled,
            @Value("${endpoint-admin.commands.auto-initial-inventory.retry-base:PT15M}") Duration retryBase,
            @Value("${endpoint-admin.commands.auto-initial-inventory.retry-max:PT24H}") Duration retryMax) {
        this.snapshotRepository = snapshotRepository;
        this.deviceRepository = deviceRepository;
        this.commandRepository = commandRepository;
        this.resultRepository = resultRepository;
        this.auditService = auditService;
        this.clock = clock;
        this.enabled = enabled;
        this.retryBase = positiveOr(retryBase, Duration.ofMinutes(15));
        this.retryMax = positiveOr(retryMax, Duration.ofHours(24));
    }

    /**
     * Feature flag, deliberately not transactional: callers check it before the
     * transactional entry point so a switched-off feature opens no transaction
     * and asks the pool for no connection (Cross-AI review F2).
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Queue the device's first inventory collection if it still has none.
     *
     * @return the id of the queued command, or empty when nothing was needed
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<UUID> enqueueIfNeeded(UUID tenantId, UUID deviceId) {
        if (!enabled || tenantId == null || deviceId == null) {
            return Optional.empty();
        }
        // Every heartbeat of every device reaches this line, so the common case
        // (inventory already present) must stay a single indexed lookup.
        if (snapshotRepository.existsByDevice_Id(deviceId)) {
            return Optional.empty();
        }
        // Same PESSIMISTIC_WRITE the admin command path takes: serialises this
        // against concurrent heartbeats of the device and against a decommission
        // cascade, so neither a duplicate nor an orphan command can slip in.
        EndpointDevice device = deviceRepository.findVisibleToOrgAndIdForUpdate(tenantId, deviceId)
                .orElse(null);
        if (device == null || device.getStatus() == DeviceStatus.DECOMMISSIONED) {
            return Optional.empty();
        }
        // A result may have committed while this transaction waited for the lock.
        if (snapshotRepository.existsByDevice_Id(deviceId)) {
            return Optional.empty();
        }

        // Row-locked (PESSIMISTIC_WRITE, like claimNext and submitResult): a
        // claim or a result that holds a row is waited for and its committed
        // state is what gets judged below. Lock order is device row, then
        // command rows — the same order as the admin and decommission paths;
        // the agent paths take command rows only.
        List<EndpointCommand> collects = commandRepository
                .findByDevice_IdAndCommandTypeOrderByIssuedAtDesc(deviceId, CommandType.COLLECT_INVENTORY);
        Instant now = Instant.now(clock);
        if (collects.stream().anyMatch(command -> isStillDeliverable(command, now))) {
            return Optional.empty();
        }
        int attempt = collects.size();
        Instant lastSettled = attempt > 0 ? settledAt(collects.get(0), now) : null;
        expireUndeliverableSystemCommands(tenantId, device, collects, now);
        if (attempt > 0 && now.isBefore(lastSettled.plus(backoff(attempt)))) {
            return Optional.empty();
        }

        String idempotencyKey = CommandIdempotencyKeys.build(
                IDEMPOTENCY_PREFIX + deviceId + ":", Integer.toString(attempt), 16);
        Map<String, Object> payload = new LinkedHashMap<>();
        EndpointAdminCommandService.applyCollectInventoryOptIns(payload);
        payload.put("reason", REASON);

        EndpointCommand command = new EndpointCommand();
        command.setTenantId(tenantId);
        command.setDevice(device);
        command.setCommandType(CommandType.COLLECT_INVENTORY);
        command.setIdempotencyKey(idempotencyKey);
        command.setStatus(CommandStatus.QUEUED);
        command.setApprovalStatus(ApprovalStatus.NOT_REQUIRED);
        command.setPayload(payload);
        command.setPriority(DEFAULT_PRIORITY);
        command.setAttemptCount(0);
        command.setMaxAttempts(DEFAULT_MAX_ATTEMPTS);
        command.setVisibleAfterAt(now);
        command.setIssuedBySubject(SYSTEM_SUBJECT);
        command.setIssuedAt(now);
        EndpointCommand saved = commandRepository.saveAndFlush(command);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("commandType", CommandType.COLLECT_INVENTORY.name());
        metadata.put("idempotencyKey", idempotencyKey);
        metadata.put("priority", DEFAULT_PRIORITY);
        metadata.put("maxAttempts", DEFAULT_MAX_ATTEMPTS);
        metadata.put("requiresApproval", false);
        metadata.put("approvalStatus", ApprovalStatus.NOT_REQUIRED.name());
        metadata.put("issuerSubject", SYSTEM_SUBJECT);
        metadata.put("reason", REASON);
        metadata.put("attempt", attempt);
        auditService.record(
                tenantId,
                device,
                saved,
                "ENDPOINT_COMMAND_CREATED",
                AUDIT_ACTION,
                SYSTEM_SUBJECT,
                idempotencyKey,
                metadata,
                null,
                Map.of("status", saved.getStatus().name(),
                        "approvalStatus", saved.getApprovalStatus().name()));
        return Optional.of(saved.getId());
    }

    /** Wait before the {@code attempt}-th collect (1-based count of earlier ones). */
    Duration backoff(int attempt) {
        Duration wait = retryBase.multipliedBy(1L << Math.min(Math.max(attempt - 1, 0), 20));
        return wait.compareTo(retryMax) > 0 ? retryMax : wait;
    }

    /**
     * Can the claim path still hand this command to the agent, or is the agent
     * working on it right now? Mirrors {@code findClaimCandidatesForDevice}: a
     * live lease always counts (the agent holds it, even on its last attempt);
     * otherwise the command must not be past its expiry and must have attempts
     * left.
     */
    static boolean isStillDeliverable(EndpointCommand command, Instant now) {
        if (!NOT_TERMINAL.contains(command.getStatus())) {
            return false;
        }
        if (command.getLockedUntil() != null && command.getLockedUntil().isAfter(now)) {
            return true;
        }
        boolean expired = command.getExpiresAt() != null && !command.getExpiresAt().isAfter(now);
        boolean attemptsLeft = safeInt(command.getAttemptCount()) < safeInt(command.getMaxAttempts());
        return !expired && attemptsLeft;
    }

    /**
     * Moves this service's own commands that can no longer be delivered to the
     * existing terminal {@code EXPIRED} state, one audit row each. The rows are
     * already locked by the collect query, so a concurrent claim or result
     * submission is serialised with this; a late result for an expired command
     * is rejected by {@code validateResultSubmission} like any terminal one.
     * Operator-issued commands are left exactly as they are.
     */
    private void expireUndeliverableSystemCommands(UUID tenantId,
                                                   EndpointDevice device,
                                                   List<EndpointCommand> collects,
                                                   Instant now) {
        for (EndpointCommand command : collects) {
            if (!NOT_TERMINAL.contains(command.getStatus())
                    || isStillDeliverable(command, now)
                    || !SYSTEM_SUBJECT.equals(command.getIssuedBySubject())) {
                continue;
            }
            String previousStatus = command.getStatus().name();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("commandType", CommandType.COLLECT_INVENTORY.name());
            metadata.put("reason", undeliverableReason(command, now));
            metadata.put("attemptCount", safeInt(command.getAttemptCount()));
            metadata.put("maxAttempts", safeInt(command.getMaxAttempts()));
            command.setStatus(CommandStatus.EXPIRED);
            command.setLockedBy(null);
            command.setLockedUntil(null);
            EndpointCommand saved = commandRepository.saveAndFlush(command);
            auditService.record(
                    tenantId,
                    device,
                    saved,
                    EXPIRED_EVENT_TYPE,
                    EXPIRED_AUDIT_ACTION,
                    SYSTEM_SUBJECT,
                    saved.getIdempotencyKey(),
                    metadata,
                    Map.of("status", previousStatus),
                    Map.of("status", CommandStatus.EXPIRED.name()));
        }
    }

    private static String undeliverableReason(EndpointCommand command, Instant now) {
        if (command.getExpiresAt() != null && !command.getExpiresAt().isAfter(now)) {
            return "expired-before-delivery";
        }
        return "lease-expired-attempts-exhausted";
    }

    /**
     * Server-side moment the previous collect stopped being in progress. Uses
     * only times the server wrote: the stored result's {@code reportedAt}
     * (immutable once written), the cancel time, the lease end or expiry of a
     * command that can no longer be delivered, else the row's last update. The
     * agent-reported {@code completedAt} keeps its own meaning and is not used.
     */
    private Instant settledAt(EndpointCommand command, Instant now) {
        CommandStatus status = command.getStatus();
        if (status == CommandStatus.SUCCEEDED || status == CommandStatus.FAILED) {
            Optional<Instant> received = resultRepository.findByCommand_Id(command.getId())
                    .map(EndpointCommandResult::getReportedAt);
            if (received.isPresent()) {
                return received.get();
            }
            return lastServerWrite(command);
        }
        if (status == CommandStatus.CANCELLED && command.getCancelledAt() != null) {
            return command.getCancelledAt();
        }
        if (NOT_TERMINAL.contains(status)) {
            Instant undeliverableSince = null;
            if (command.getLockedUntil() != null && !command.getLockedUntil().isAfter(now)) {
                undeliverableSince = command.getLockedUntil();
            }
            if (command.getExpiresAt() != null && !command.getExpiresAt().isAfter(now)
                    && (undeliverableSince == null || command.getExpiresAt().isAfter(undeliverableSince))) {
                undeliverableSince = command.getExpiresAt();
            }
            if (undeliverableSince != null) {
                return undeliverableSince;
            }
        }
        return lastServerWrite(command);
    }

    private static Instant lastServerWrite(EndpointCommand command) {
        return command.getUpdatedAt() != null ? command.getUpdatedAt() : command.getIssuedAt();
    }

    private static int safeInt(Integer value) {
        return value == null ? 0 : value;
    }

    private static Duration positiveOr(Duration value, Duration fallback) {
        return value == null || value.isZero() || value.isNegative() ? fallback : value;
    }
}
