package com.example.endpointadmin.service;

import com.example.endpointadmin.model.CommandType;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.model.EndpointHeartbeat;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointHeartbeatRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Evaluates one device for the sweeper in its own bounded transaction (ADR rev 4 §1, §4):
 * <ol>
 *   <li>REQUIRES_NEW with a transaction timeout, plus PostgreSQL {@code SET LOCAL}
 *       lock/statement timeouts, so no single device can hold the round forever;</li>
 *   <li>takes the device row lock first — the same first lock as the heartbeat path,
 *       so the R1 lock order is unchanged — and, under it, re-reads the latest
 *       heartbeat ({@code received_at DESC, id DESC}) and re-checks freshness and the
 *       capability with the same rule as the window;</li>
 *   <li>only then runs the unchanged service decision in the same transaction
 *       (snapshot, deliverability/expiry, server-time backoff, idempotency, audit).</li>
 * </ol>
 * The heartbeat path does not need step 2: the heartbeat it reacts to has just committed.
 */
final class InitialInventorySweepEvaluator implements InitialInventorySweepRound.Evaluator {

    private final InitialInventoryAutoCollectService service;
    private final EndpointDeviceRepository deviceRepository;
    private final EndpointHeartbeatRepository heartbeatRepository;
    private final PlatformTransactionManager transactionManager;
    private final PostgresLocalTimeouts timeouts;
    private final Clock clock;
    private final Duration evaluationTimeout;
    private final Duration lockTimeout;
    private final Duration freshness;
    private final Duration clockSkew;

    InitialInventorySweepEvaluator(InitialInventoryAutoCollectService service,
                                   EndpointDeviceRepository deviceRepository,
                                   EndpointHeartbeatRepository heartbeatRepository,
                                   PlatformTransactionManager transactionManager,
                                   JdbcTemplate jdbc,
                                   Clock clock,
                                   Duration evaluationTimeout,
                                   Duration lockTimeout,
                                   Duration freshness,
                                   Duration clockSkew) {
        this.service = service;
        this.deviceRepository = deviceRepository;
        this.heartbeatRepository = heartbeatRepository;
        this.transactionManager = transactionManager;
        this.timeouts = new PostgresLocalTimeouts(jdbc);
        this.clock = clock;
        this.evaluationTimeout = evaluationTimeout;
        this.lockTimeout = lockTimeout;
        this.freshness = freshness;
        this.clockSkew = clockSkew;
    }

    @Override
    public void evaluate(UUID tenantId, UUID deviceId) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setTimeout((int) Math.max(1, evaluationTimeout.toSeconds()));
        tx.execute(status -> {
            timeouts.apply(lockTimeout, evaluationTimeout);
            EndpointDevice device = deviceRepository.findVisibleToOrgAndIdForUpdate(tenantId, deviceId).orElse(null);
            if (device == null || device.getStatus() == DeviceStatus.DECOMMISSIONED) {
                return Optional.<UUID>empty();
            }
            Optional<EndpointHeartbeat> latest =
                    heartbeatRepository.findFirstByDevice_IdOrderByReceivedAtDescIdDesc(deviceId);
            if (latest.isEmpty() || !stillEligible(latest.get())) {
                return Optional.<UUID>empty();
            }
            return service.enqueueInCallerTransaction(tenantId, deviceId);
        });
    }

    private boolean stillEligible(EndpointHeartbeat heartbeat) {
        Map<String, Object> payload = heartbeat.getPayload();
        Object capabilities = payload == null ? null : payload.get("capabilities");
        return InitialInventorySweepRound.isFresh(heartbeat.getReceivedAt(), clock.instant(), freshness, clockSkew)
                && HeartbeatCapabilities.advertises(capabilities, CommandType.COLLECT_INVENTORY);
    }
}
