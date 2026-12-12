package com.example.endpointadmin.service;

import com.example.endpointadmin.model.CommandType;
import com.example.endpointadmin.model.DeviceStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * One round of the initial-inventory sweeper (platform-backend#1206, ADR rev 4 §3).
 * Pure decision logic over three ports, so the cursor/budget/lease rules can be
 * tested without a database.
 *
 * <ol>
 *   <li>CLAIM a lease on the persistent checkpoint (cluster-wide start quota).</li>
 *   <li>Read one RAW window of at most {@code window} devices after the cursor.
 *       Only an empty raw window is the end of the table (wrap).</li>
 *   <li>Walk it in id order. An eligible row costs one attempt whatever the
 *       outcome (queued, no-op, failure, timeout). Before each new attempt the
 *       lease is RENEWED atomically (token + still valid by the database clock) and
 *       the progress so far is written with it, so every attempt starts with a full
 *       lease and a lost FINISH only loses the last attempt (Codex 5th review N2:
 *       each short call may wait for its own pooled connection). The time budget
 *       starts when the window has been read, and the FIRST attempt is exempt
 *       from it, so a slow connection or query can never turn into a round that
 *       claims and finishes without progress.</li>
 *   <li>FINISH writes the cursor only past rows that were attempted or seen to be
 *       ineligible, and only while the lease is still valid (fencing).</li>
 * </ol>
 */
final class InitialInventorySweepRound {

    private static final Logger log = LoggerFactory.getLogger(InitialInventorySweepRound.class);

    /** Persistent checkpoint (V84). All time checks use the database clock. */
    interface Checkpoint {
        Optional<Claim> claim(UUID token, Duration lease);

        /**
         * Atomically, while {@code token} still holds an unexpired lease: extend it to
         * {@code lease} from now and persist {@code cursor} (progress so far). An expired
         * or superseded holder changes nothing and gets {@code false}.
         */
        boolean renew(UUID token, UUID cursor, Duration lease);

        /**
         * Write the round's result if the lease is still valid. {@code writeCursor=false}
         * keeps the cursor (no-progress round) but still releases the lease and sets the
         * next start time.
         */
        boolean finish(UUID token, UUID cursor, boolean writeCursor, Duration period);
    }

    /** Raw keyset window: every device row after the cursor, with eligibility inputs. */
    interface Window {
        List<Row> read(UUID cursorOrNull, int limit, Instant now);
    }

    /** One device evaluation in its own bounded transaction. */
    interface Evaluator {
        void evaluate(UUID tenantId, UUID deviceId);
    }

    record Claim(UUID cursor) {
    }

    record Row(UUID id, UUID tenantId, DeviceStatus status, boolean hasSnapshot,
               boolean hasDeliverableCollect, Instant heartbeatReceivedAt, Object heartbeatCapabilities) {
    }

    record Settings(int window, int maxAttempts, Duration evaluationBudget, Duration lease,
                    Duration period, Duration freshness, Duration clockSkew) {
    }

    /**
     * {@code LEASE_LOST_AFTER_PROGRESS}: FINISH was refused, but renewals had already
     * persisted a cursor past the round's start.
     */
    enum Kind { SKIPPED, PROGRESS, END_OF_TABLE, WINDOW_FAILED, LEASE_LOST, LEASE_LOST_AFTER_PROGRESS, NO_PROGRESS }

    record Outcome(Kind kind, int attempts, int failures, UUID cursor) {
        boolean progressed() {
            return kind == Kind.PROGRESS || kind == Kind.END_OF_TABLE || kind == Kind.LEASE_LOST_AFTER_PROGRESS;
        }
    }

    private final Checkpoint checkpoint;
    private final Window window;
    private final Evaluator evaluator;
    private final Clock clock;
    private final LongSupplier nanoTime;
    private final Supplier<UUID> tokens;
    private final Settings settings;

    InitialInventorySweepRound(Checkpoint checkpoint, Window window, Evaluator evaluator, Clock clock,
                               LongSupplier nanoTime, Supplier<UUID> tokens, Settings settings) {
        this.checkpoint = checkpoint;
        this.window = window;
        this.evaluator = evaluator;
        this.clock = clock;
        this.nanoTime = nanoTime;
        this.tokens = tokens;
        this.settings = settings;
    }

    Outcome run() {
        UUID token = tokens.get();
        Optional<Claim> claim = checkpoint.claim(token, settings.lease());
        if (claim.isEmpty()) {
            return new Outcome(Kind.SKIPPED, 0, 0, null);
        }
        UUID start = claim.get().cursor();
        List<Row> rows;
        try {
            rows = window.read(start, settings.window(), clock.instant());
        } catch (RuntimeException ex) {
            // A failed window is not an empty one: keep the cursor, spend the start slot.
            log.warn("Initial-inventory sweep: window read failed ({}); cursor kept", ex.getClass().getSimpleName());
            checkpoint.finish(token, start, false, settings.period());
            return new Outcome(Kind.WINDOW_FAILED, 0, 0, start);
        }
        if (rows.isEmpty()) {
            boolean written = checkpoint.finish(token, null, true, settings.period());
            return new Outcome(written ? Kind.END_OF_TABLE : Kind.LEASE_LOST, 0, 0, written ? null : start);
        }
        long budgetStart = nanoTime.getAsLong();
        long budget = settings.evaluationBudget().toNanos();
        UUID safe = start;
        UUID persisted = start;
        int attempts = 0;
        int failures = 0;
        for (Row row : rows) {
            if (attempts >= settings.maxAttempts()) {
                break;
            }
            if (attempts > 0 && nanoTime.getAsLong() - budgetStart >= budget) {
                break;
            }
            if (isCandidate(row, clock.instant(), settings.freshness(), settings.clockSkew())) {
                if (!renewSafely(token, safe)) {
                    return leaseLost(start, persisted, attempts, failures);
                }
                persisted = safe;
                attempts++;
                try {
                    evaluator.evaluate(row.tenantId(), row.id());
                } catch (RuntimeException ex) {
                    failures++;
                    // Exception type only: persistence messages can carry row values.
                    log.warn("Initial-inventory sweep: evaluation failed for device {} ({})",
                            row.id(), ex.getClass().getSimpleName());
                }
            }
            safe = row.id();
        }
        boolean written = checkpoint.finish(token, safe, true, settings.period());
        if (!written) {
            return leaseLost(start, persisted, attempts, failures);
        }
        boolean moved = attempts > 0 || !Objects.equals(safe, start);
        return new Outcome(moved ? Kind.PROGRESS : Kind.NO_PROGRESS, attempts, failures, safe);
    }

    private boolean renewSafely(UUID token, UUID cursor) {
        try {
            return checkpoint.renew(token, cursor, settings.lease());
        } catch (RuntimeException ex) {
            log.warn("Initial-inventory sweep: lease renewal failed ({})", ex.getClass().getSimpleName());
            return false;
        }
    }

    private static Outcome leaseLost(UUID start, UUID persisted, int attempts, int failures) {
        boolean moved = !Objects.equals(persisted, start);
        log.warn("Initial-inventory sweep: lease lost or expired; {}",
                moved ? "progress kept up to the last renewal" : "cursor not written");
        return new Outcome(moved ? Kind.LEASE_LOST_AFTER_PROGRESS : Kind.LEASE_LOST, attempts, failures, persisted);
    }

    /**
     * Same eligibility as the heartbeat path (ADR rev 4 §4): not decommissioned, no
     * snapshot, a latest heartbeat that is fresh by the application clock within the
     * explicit skew contract, and that advertises COLLECT_INVENTORY.
     */
    static boolean isCandidate(Row row, Instant now, Duration freshness, Duration skew) {
        return row.status() != DeviceStatus.DECOMMISSIONED
                && !row.hasSnapshot()
                && !row.hasDeliverableCollect()
                && isFresh(row.heartbeatReceivedAt(), now, freshness, skew)
                && HeartbeatCapabilities.advertises(row.heartbeatCapabilities(), CommandType.COLLECT_INVENTORY);
    }

    /**
     * Fresh iff {@code -skew <= now - receivedAt <= freshness}. Both instants come from
     * the application clock (the heartbeat writer uses it too). A record further in the
     * future than the skew allowance is NOT fresh (fail closed).
     */
    static boolean isFresh(Instant receivedAt, Instant now, Duration freshness, Duration skew) {
        if (receivedAt == null) {
            return false;
        }
        Duration age = Duration.between(receivedAt, now);
        return age.compareTo(skew.negated()) >= 0 && age.compareTo(freshness) <= 0;
    }
}
