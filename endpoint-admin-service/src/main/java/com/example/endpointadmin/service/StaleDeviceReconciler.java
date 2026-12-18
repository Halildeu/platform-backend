package com.example.endpointadmin.service;

import com.example.endpointadmin.config.ConditionalOnPrimaryEndpointPlane;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointDeviceRepository.StaleDeviceCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Faz 22.6 #2290 — device-staleness reconciler.
 *
 * <p><b>Silent-failure class this closes.</b> The heartbeat handler
 * ({@link EndpointHeartbeatService}) sets a device {@code ONLINE} + stamps
 * {@code lastSeenAt} on every heartbeat, but nothing ever demotes it. When the
 * heartbeat lane stops — the device powers off, loses network, or its machine
 * cert channel breaks — the row stays {@code status=ONLINE} forever and only
 * {@code lastSeenAt} freezes. The fleet dashboard then reports a false-ONLINE
 * device indefinitely, and downstream freshness gates (e.g. {@code UPDATE_AGENT}
 * dispatch 424 on stale heartbeat) fail invisibly.
 *
 * <p><b>Transition.</b> Two-stage, run on a fixed schedule:
 * <ol>
 *   <li>{@code STALE -> OFFLINE} when {@code lastSeenAt} is older than
 *       {@code offline-ttl} (default 30m);</li>
 *   <li>{@code ONLINE -> STALE} when {@code lastSeenAt} is older than
 *       {@code stale-ttl} (default 5m — the platform's established
 *       {@code heartbeat-freshness-ttl}).</li>
 * </ol>
 * OFFLINE runs first so a freshly-stale device dwells in {@code STALE} for at
 * least one cycle before {@code OFFLINE} (a graded signal, not a cliff). The
 * demotion is one-way and self-heals: a returning heartbeat sets the device
 * back to {@code ONLINE}. Terminal/pre-lifecycle states
 * ({@code DECOMMISSIONED}, {@code PENDING_ENROLLMENT}) are never touched.
 *
 * <p>Runs only on the primary endpoint plane (single writer; not the read
 * replica / prod-mirror plane) via {@link ConditionalOnPrimaryEndpointPlane}.
 */
@Component
@ConditionalOnPrimaryEndpointPlane
public class StaleDeviceReconciler {

    private static final Logger log = LoggerFactory.getLogger(StaleDeviceReconciler.class);
    private static final Duration DEFAULT_STALE_TTL = Duration.ofMinutes(5);
    private static final Duration DEFAULT_OFFLINE_TTL = Duration.ofMinutes(30);

    /** BE-014 — audit events of a heartbeat-loss transition (one per real transition). */
    static final String EVENT_STALE = "DEVICE_HEARTBEAT_STALE";
    static final String EVENT_LOST = "DEVICE_HEARTBEAT_LOST";
    static final String ACTION = "RECONCILE_DEVICE_LIVENESS";
    static final String ACTOR = "system:device-staleness-reconciler";

    private final EndpointDeviceRepository deviceRepository;
    private final Clock clock;
    private final Duration staleTtl;
    private final Duration offlineTtl;
    private final EndpointAuditService auditService;
    private final TransactionTemplate perDeviceTx;

    /** Without audit (tests that only exercise the demotion itself); each device in the caller's transaction. */
    public StaleDeviceReconciler(EndpointDeviceRepository deviceRepository, Clock clock,
                                 Duration staleTtl, Duration offlineTtl) {
        this(deviceRepository, clock, staleTtl, offlineTtl, null, null);
    }

    @Autowired
    public StaleDeviceReconciler(
            EndpointDeviceRepository deviceRepository,
            Clock clock,
            @Value("${endpoint-admin.device-staleness.stale-ttl:PT5M}") Duration staleTtl,
            @Value("${endpoint-admin.device-staleness.offline-ttl:PT30M}") Duration offlineTtl,
            EndpointAuditService auditService,
            PlatformTransactionManager transactionManager) {
        this.deviceRepository = deviceRepository;
        this.clock = clock;
        this.auditService = auditService;
        if (transactionManager == null) {
            this.perDeviceTx = null;
        } else {
            this.perDeviceTx = new TransactionTemplate(transactionManager);
            this.perDeviceTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
        // Fail-safe: never let a mis-config drive a non-positive or inverted TTL. A
        // non-positive TTL would demote live devices; offline must be >= stale so the
        // OFFLINE tier can never fire before the STALE tier.
        this.staleTtl = (staleTtl == null || staleTtl.isNegative() || staleTtl.isZero())
                ? DEFAULT_STALE_TTL : staleTtl;
        Duration off = (offlineTtl == null || offlineTtl.isNegative() || offlineTtl.isZero())
                ? DEFAULT_OFFLINE_TTL : offlineTtl;
        this.offlineTtl = off.compareTo(this.staleTtl) < 0 ? this.staleTtl : off;
    }

    /**
     * Demote stale devices; returns the counts for observability + tests. Idempotent:
     * a run with nothing stale is a no-op.
     *
     * <p>BE-014: each device is demoted by its own conditional update and, in the same
     * short transaction, its audit event is written. The update re-checks the stale
     * condition, so a poll or heartbeat that refreshed the device first leaves it (and
     * the audit) untouched; if the audit write fails, that device's transition rolls back
     * and the next run retries it. So an event is recorded exactly for each real
     * transition, never without one and never twice. Each transaction holds one device
     * row and then one tenant chain lock, the same order as other writers.
     */
    @Scheduled(
            fixedDelayString = "${endpoint-admin.device-staleness.reconcile-interval-ms:60000}",
            initialDelayString = "${endpoint-admin.device-staleness.reconcile-initial-delay-ms:60000}"
    )
    public ReconcileResult reconcile() {
        Instant now = Instant.now(clock);
        int markedOffline = demote(DeviceStatus.STALE, DeviceStatus.OFFLINE, now.minus(offlineTtl), offlineTtl, EVENT_LOST);
        int markedStale = demote(DeviceStatus.ONLINE, DeviceStatus.STALE, now.minus(staleTtl), staleTtl, EVENT_STALE);
        if (markedStale > 0 || markedOffline > 0) {
            log.info("device-staleness reconcile: {} ONLINE->STALE (>{}), {} STALE->OFFLINE (>{})",
                    markedStale, staleTtl, markedOffline, offlineTtl);
        }
        return new ReconcileResult(markedStale, markedOffline);
    }

    private int demote(DeviceStatus from, DeviceStatus to, Instant threshold, Duration ttl, String eventType) {
        int done = 0;
        for (StaleDeviceCandidate candidate : deviceRepository.findStaleDeviceCandidates(from, threshold)) {
            try {
                if (Boolean.TRUE.equals(inOwnTransaction(() -> demoteOne(candidate, from, to, threshold, ttl, eventType)))) {
                    done++;
                }
            } catch (RuntimeException ex) {
                // the transition and its audit rolled back together; the next run retries the device
                log.warn("device-staleness reconcile: {} {}->{} not applied ({}); retried on the next run",
                        candidate.getId(), from, to, ex.getClass().getSimpleName());
            }
        }
        return done;
    }

    private boolean demoteOne(StaleDeviceCandidate candidate, DeviceStatus from, DeviceStatus to,
                              Instant threshold, Duration ttl, String eventType) {
        if (deviceRepository.demoteStaleDevice(candidate.getId(), from, to, threshold) != 1) {
            return false;   // refreshed (or demoted) by someone else in the meantime: no transition here
        }
        if (auditService != null) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("fromStatus", from.name());
            metadata.put("toStatus", to.name());
            metadata.put("lastSeenAt", candidate.getLastSeenAt().toString());
            metadata.put("thresholdSeconds", ttl.getSeconds());
            auditService.record(candidate.getTenantId(), deviceRepository.getReferenceById(candidate.getId()), null,
                    eventType, ACTION, ACTOR, null, metadata,
                    Map.of("status", from.name()), Map.of("status", to.name()));
        }
        return true;
    }

    private <T> T inOwnTransaction(Supplier<T> work) {
        return perDeviceTx == null ? work.get() : perDeviceTx.execute(status -> work.get());
    }

    /** Reconcile counts for one run (observability + tests). */
    public record ReconcileResult(int markedStale, int markedOffline) {
    }
}
