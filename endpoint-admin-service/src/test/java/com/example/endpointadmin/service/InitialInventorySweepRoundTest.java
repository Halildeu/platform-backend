package com.example.endpointadmin.service;

import com.example.endpointadmin.model.DeviceStatus;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * platform-backend#1206, ADR rev 4 — the sweeper round rules without a database: raw
 * paging, safe cursor, attempt budget, min-one rule, lease checks and fencing, failure
 * isolation, and a seeded property check of the progress bound.
 */
class InitialInventorySweepRoundTest {

    private static final Instant T0 = Instant.parse("2026-12-11T12:00:00Z");
    private static final Duration FRESH = Duration.ofMinutes(5);
    private static final Duration SKEW = Duration.ofSeconds(30);

    /** PostgreSQL compares UUIDs byte-wise (unsigned); Java's UUID.compareTo does not. */
    static final Comparator<UUID> PG_ORDER = Comparator
            .comparing((UUID u) -> u.getMostSignificantBits(), Long::compareUnsigned)
            .thenComparing(UUID::getLeastSignificantBits, Long::compareUnsigned);

    // ---- fakes -------------------------------------------------------------------------

    /** Simulated time: the DB clock (lease/quota) and the monotonic clock advance together. */
    static final class Time {
        long nanos;

        Instant now() {
            return T0.plusNanos(nanos);
        }

        void advance(Duration d) {
            nanos += d.toNanos();
        }
    }

    /** Checkpoint with the real V84 conditions evaluated against the simulated DB clock. */
    static final class FakeCheckpoint implements InitialInventorySweepRound.Checkpoint {
        final Time time;
        UUID cursor;
        UUID token;
        Instant leaseUntil;
        Instant nextRunAt = T0;
        int finishesWritten;
        int claims;
        boolean renewFails;
        boolean finishFails;
        int renewsWritten;
        /** Pool wait + SQL of every short checkpoint call (Codex N2: each call borrows anew). */
        Duration callCost = Duration.ZERO;

        FakeCheckpoint(Time time) {
            this.time = time;
        }

        @Override
        public Optional<InitialInventorySweepRound.Claim> claim(UUID t, Duration lease) {
            Instant now = time.now();
            if (nextRunAt.isAfter(now) || (leaseUntil != null && leaseUntil.isAfter(now))) {
                return Optional.empty();
            }
            token = t;
            leaseUntil = now.plus(lease);
            claims++;
            return Optional.of(new InitialInventorySweepRound.Claim(cursor));
        }

        @Override
        public boolean renew(UUID t, UUID c, Duration lease) {
            time.advance(callCost);
            Instant now = time.now();
            if (renewFails || !t.equals(token) || leaseUntil == null || !leaseUntil.isAfter(now)) {
                return false;   // same fencing as finish: wrong token OR lease already expired
            }
            leaseUntil = now.plus(lease);
            cursor = c;
            renewsWritten++;
            return true;
        }

        @Override
        public boolean finish(UUID t, UUID c, boolean writeCursor, Duration period) {
            time.advance(callCost);
            Instant now = time.now();
            if (finishFails || !t.equals(token) || leaseUntil == null || !leaseUntil.isAfter(now)) {
                return false;   // fencing: wrong token OR lease already expired
            }
            if (writeCursor) {
                cursor = c;
            }
            nextRunAt = now.plus(period);
            token = null;
            leaseUntil = null;
            finishesWritten++;
            return true;
        }
    }

    record Device(UUID id, boolean eligible) {
    }

    static final class FakeWindow implements InitialInventorySweepRound.Window {
        final List<Device> devices;
        final Time time;
        Duration readCost = Duration.ZERO;
        boolean fail;
        int reads;

        FakeWindow(List<Device> devices, Time time) {
            this.devices = new ArrayList<>(devices);
            this.devices.sort(Comparator.comparing(Device::id, PG_ORDER));
            this.time = time;
        }

        @Override
        public List<InitialInventorySweepRound.Row> read(UUID cursor, int limit, Instant at) {
            reads++;
            time.advance(readCost);
            if (fail) {
                throw new IllegalStateException("window down");
            }
            List<InitialInventorySweepRound.Row> rows = new ArrayList<>();
            for (Device d : devices) {
                if (cursor != null && PG_ORDER.compare(d.id(), cursor) <= 0) {
                    continue;
                }
                rows.add(row(d, time.now()));
                if (rows.size() == limit) {
                    break;
                }
            }
            return rows;
        }

        static InitialInventorySweepRound.Row row(Device d, Instant now) {
            return d.eligible()
                    ? new InitialInventorySweepRound.Row(d.id(), UUID.randomUUID(), DeviceStatus.ONLINE, false, false,
                            now.minusSeconds(10), List.of("collect_inventory"))
                    : new InitialInventorySweepRound.Row(d.id(), UUID.randomUUID(), DeviceStatus.ONLINE, true, false,
                            now.minusSeconds(10), List.of("COLLECT_INVENTORY"));
        }
    }

    static final class FakeEvaluator implements InitialInventorySweepRound.Evaluator {
        final Time time;
        final List<UUID> attempted = new ArrayList<>();
        final Set<UUID> failing = new HashSet<>();
        Duration cost = Duration.ofMillis(50);
        Runnable during = () -> { };

        FakeEvaluator(Time time) {
            this.time = time;
        }

        @Override
        public void evaluate(UUID tenantId, UUID deviceId) {
            attempted.add(deviceId);
            time.advance(cost);
            during.run();
            if (failing.contains(deviceId)) {
                throw new IllegalStateException("device " + deviceId + " broken (row value)");
            }
        }
    }

    private static InitialInventorySweepRound round(FakeCheckpoint cp, FakeWindow w, FakeEvaluator ev, Time time,
                                                    int window, int attempts, Duration budget) {
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return time.now(); }
        };
        LongSupplier nanos = () -> time.nanos;
        return new InitialInventorySweepRound(cp, w, ev, clock, nanos, UUID::randomUUID,
                new InitialInventorySweepRound.Settings(window, attempts, budget, Duration.ofSeconds(120),
                        Duration.ofSeconds(60), FRESH, SKEW));
    }

    private static List<Device> fleet(int n, java.util.function.IntPredicate eligible) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ids.add(UUID.randomUUID());
        }
        ids.sort(PG_ORDER);
        List<Device> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new Device(ids.get(i), eligible.test(i)));
        }
        return out;
    }

    // ---- D1 ---------------------------------------------------------------------------

    @Test
    void aFullRawPageWithoutCandidatesIsNotTheEndOfTheTable() {
        Time time = new Time();
        List<Device> devices = fleet(8, i -> i == 5);   // first raw page (4) has no candidate
        FakeCheckpoint cp = new FakeCheckpoint(time);
        FakeWindow w = new FakeWindow(devices, time);
        FakeEvaluator ev = new FakeEvaluator(time);
        InitialInventorySweepRound r = round(cp, w, ev, time, 4, 4, Duration.ofSeconds(20));

        InitialInventorySweepRound.Outcome first = r.run();
        assertThat(first.kind()).isEqualTo(InitialInventorySweepRound.Kind.PROGRESS);
        assertThat(cp.cursor).as("cursor moved past the 4 ineligible rows").isEqualTo(devices.get(3).id());
        time.advance(Duration.ofSeconds(61));
        r.run();
        assertThat(ev.attempted).containsExactly(devices.get(5).id());
    }

    @Test
    void whenTheAttemptBudgetIsSpentTheCursorStopsAtTheLastAttempt() {
        Time time = new Time();
        List<Device> devices = fleet(10, i -> true);
        FakeCheckpoint cp = new FakeCheckpoint(time);
        FakeEvaluator ev = new FakeEvaluator(time);
        InitialInventorySweepRound r = round(cp, new FakeWindow(devices, time), ev, time, 10, 3,
                Duration.ofSeconds(20));

        r.run();
        assertThat(ev.attempted).hasSize(3);
        assertThat(cp.cursor).isEqualTo(devices.get(2).id());
        time.advance(Duration.ofSeconds(61));
        r.run();
        assertThat(ev.attempted.subList(3, 6)).containsExactly(devices.get(3).id(), devices.get(4).id(),
                devices.get(5).id());
    }

    @Test
    void anEmptyRawWindowWrapsToTheStart() {
        Time time = new Time();
        List<Device> devices = fleet(2, i -> false);
        FakeCheckpoint cp = new FakeCheckpoint(time);
        cp.cursor = devices.get(1).id();
        InitialInventorySweepRound.Outcome o = round(cp, new FakeWindow(devices, time), new FakeEvaluator(time),
                time, 4, 4, Duration.ofSeconds(20)).run();
        assertThat(o.kind()).isEqualTo(InitialInventorySweepRound.Kind.END_OF_TABLE);
        assertThat(cp.cursor).isNull();
    }

    @Test
    void aFailedWindowKeepsTheCursorAndIsNotProgress() {
        Time time = new Time();
        List<Device> devices = fleet(4, i -> true);
        FakeCheckpoint cp = new FakeCheckpoint(time);
        cp.cursor = devices.get(0).id();
        FakeWindow w = new FakeWindow(devices, time);
        w.fail = true;
        InitialInventorySweepRound.Outcome o = round(cp, w, new FakeEvaluator(time), time, 4, 4,
                Duration.ofSeconds(20)).run();
        assertThat(o.kind()).isEqualTo(InitialInventorySweepRound.Kind.WINDOW_FAILED);
        assertThat(o.progressed()).isFalse();
        assertThat(cp.cursor).isEqualTo(devices.get(0).id());
        assertThat(cp.finishesWritten).as("start slot still spent").isEqualTo(1);
    }

    // ---- D3/D4: zero progress, budget, failures --------------------------------------------

    @Test
    void aSlowConnectionAndQueryCanNeverTurnARoundIntoZeroProgress() {
        // Codex: 15 s waiting for a connection + 6 s query = 21 s > the 20 s budget.
        Time time = new Time();
        List<Device> devices = fleet(5, i -> true);
        FakeCheckpoint cp = new FakeCheckpoint(time);
        FakeWindow w = new FakeWindow(devices, time);
        w.readCost = Duration.ofSeconds(21);
        FakeEvaluator ev = new FakeEvaluator(time);
        ev.cost = Duration.ofSeconds(10);
        InitialInventorySweepRound r = round(cp, w, ev, time, 5, 100, Duration.ofSeconds(20));

        for (int i = 0; i < 10; i++) {
            InitialInventorySweepRound.Outcome o = r.run();
            if (o.kind() == InitialInventorySweepRound.Kind.END_OF_TABLE) {
                assertThat(o.progressed()).isTrue();
                break;   // one full lap done
            }
            assertThat(o.progressed()).as("round %d progressed", i).isTrue();
            if (o.kind() != InitialInventorySweepRound.Kind.END_OF_TABLE) {
                // min-one: a round that found a candidate always attempts it despite the 21 s overrun
                assertThat(o.attempts()).as("round %d attempts", i).isGreaterThanOrEqualTo(1);
            }
            time.advance(Duration.ofSeconds(61));
        }
        assertThat(ev.attempted).containsExactlyElementsOf(devices.stream().map(Device::id).toList());
    }

    @Test
    void failuresAndNoOpsSpendTheBudgetAndABrokenDeviceBlocksNobody() {
        Time time = new Time();
        List<Device> devices = fleet(6, i -> true);
        FakeCheckpoint cp = new FakeCheckpoint(time);
        FakeEvaluator ev = new FakeEvaluator(time);
        ev.failing.add(devices.get(1).id());
        InitialInventorySweepRound r = round(cp, new FakeWindow(devices, time), ev, time, 6, 2,
                Duration.ofSeconds(20));

        InitialInventorySweepRound.Outcome first = r.run();
        assertThat(first.attempts()).isEqualTo(2);
        assertThat(first.failures()).isEqualTo(1);
        for (int i = 0; i < 3; i++) {
            time.advance(Duration.ofSeconds(61));
            r.run();
        }
        assertThat(ev.attempted).containsExactlyElementsOf(devices.stream().map(Device::id).toList());
    }

    // ---- Z1: lease ---------------------------------------------------------------------

    @Test
    void anExpiredLeaseCannotFinishEvenWithoutANewOwner() {
        Time time = new Time();
        List<Device> devices = fleet(3, i -> true);
        FakeCheckpoint cp = new FakeCheckpoint(time);
        FakeEvaluator ev = new FakeEvaluator(time);
        ev.cost = Duration.ofSeconds(125);  // one evaluation outlives the 120 s lease (e.g. a long pause)
        InitialInventorySweepRound r = round(cp, new FakeWindow(devices, time), ev, time, 3, 3,
                Duration.ofHours(1));

        InitialInventorySweepRound.Outcome o = r.run();
        assertThat(o.kind()).isEqualTo(InitialInventorySweepRound.Kind.LEASE_LOST);
        assertThat(cp.cursor).as("checkpoint untouched").isNull();
        assertThat(cp.finishesWritten).isZero();
        assertThat(ev.attempted).as("no new attempt once the lease could not be renewed").hasSize(1);
    }

    @Test
    void anOldWorkerStartsNoNewWorkAfterLosingTheLeaseAndCannotWriteTheCheckpoint() {
        Time time = new Time();
        List<Device> devices = fleet(4, i -> true);
        FakeCheckpoint cp = new FakeCheckpoint(time);
        FakeEvaluator ev = new FakeEvaluator(time);
        // During the first evaluation the lease expires and another instance claims it.
        ev.during = () -> {
            if (ev.attempted.size() == 1) {
                time.advance(Duration.ofSeconds(121));
                assertThat(cp.claim(UUID.randomUUID(), Duration.ofSeconds(120))).isPresent();
            }
        };
        InitialInventorySweepRound.Outcome o = round(cp, new FakeWindow(devices, time), ev, time, 4, 4,
                Duration.ofHours(1)).run();
        assertThat(ev.attempted).hasSize(1);
        assertThat(o.kind()).isEqualTo(InitialInventorySweepRound.Kind.LEASE_LOST);
        assertThat(cp.cursor).isNull();
        assertThat(cp.token).as("the new owner's lease is intact").isNotNull();
    }

    @Test
    void theStartQuotaHoldsUntilNextRunAt() {
        Time time = new Time();
        FakeCheckpoint cp = new FakeCheckpoint(time);
        InitialInventorySweepRound r = round(cp, new FakeWindow(fleet(3, i -> true), time),
                new FakeEvaluator(time), time, 3, 3, Duration.ofSeconds(20));
        assertThat(r.run().kind()).isNotEqualTo(InitialInventorySweepRound.Kind.SKIPPED);
        time.advance(Duration.ofSeconds(30));
        assertThat(r.run().kind()).isEqualTo(InitialInventorySweepRound.Kind.SKIPPED);
        time.advance(Duration.ofSeconds(31));
        assertThat(r.run().kind()).isNotEqualTo(InitialInventorySweepRound.Kind.SKIPPED);
        assertThat(cp.claims).isEqualTo(2);
    }

    // ---- Z3: clock / eligibility -------------------------------------------------------

    @Test
    void freshnessUsesOneClockWithAnExplicitSkewAllowance() {
        Instant now = T0;
        assertThat(InitialInventorySweepRound.isFresh(now.minus(FRESH), now, FRESH, SKEW)).isTrue();
        assertThat(InitialInventorySweepRound.isFresh(now.minus(FRESH).minusSeconds(1), now, FRESH, SKEW)).isFalse();
        assertThat(InitialInventorySweepRound.isFresh(now.plusSeconds(30), now, FRESH, SKEW))
                .as("writer clock up to 30 s ahead").isTrue();
        assertThat(InitialInventorySweepRound.isFresh(now.plusSeconds(31), now, FRESH, SKEW))
                .as("further in the future: fail closed").isFalse();
        assertThat(InitialInventorySweepRound.isFresh(null, now, FRESH, SKEW)).isFalse();
    }

    @Test
    void eligibilityMatchesTheHeartbeatRule() {
        Instant now = T0;
        UUID id = UUID.randomUUID();
        assertThat(InitialInventorySweepRound.isCandidate(new InitialInventorySweepRound.Row(id, id,
                DeviceStatus.ONLINE, false, false, now, List.of(" ", "Collect_Inventory")), now, FRESH, SKEW)).isTrue();
        assertThat(InitialInventorySweepRound.isCandidate(new InitialInventorySweepRound.Row(id, id,
                DeviceStatus.ONLINE, false, false, null, null), now, FRESH, SKEW)).as("never sent a heartbeat").isFalse();
        assertThat(InitialInventorySweepRound.isCandidate(new InitialInventorySweepRound.Row(id, id,
                DeviceStatus.DECOMMISSIONED, false, false, now, List.of("COLLECT_INVENTORY")), now, FRESH, SKEW)).isFalse();
        assertThat(InitialInventorySweepRound.isCandidate(new InitialInventorySweepRound.Row(id, id,
                DeviceStatus.ONLINE, true, false, now, List.of("COLLECT_INVENTORY")), now, FRESH, SKEW)).isFalse();
        assertThat(InitialInventorySweepRound.isCandidate(new InitialInventorySweepRound.Row(id, id,
                DeviceStatus.ONLINE, false, false, now, "COLLECT_INVENTORY"), now, FRESH, SKEW))
                .as("not a list: not advertised").isFalse();
        assertThat(InitialInventorySweepRound.isCandidate(new InitialInventorySweepRound.Row(id, id,
                DeviceStatus.ONLINE, false, true, now, List.of("COLLECT_INVENTORY")), now, FRESH, SKEW))
                .as("a collect that can still be delivered makes the evaluation a no-op").isFalse();
    }

    // ---- Codex 5th review N2: separate pool waits per call -------------------------------

    @Test
    void separatePoolWaitsPerCallMustNotPinTheCursorOnAFailingFirstDevice() {
        // Codex trace (L=120, T=20, Hikari connection-timeout 30 s), every wait < 30 s:
        // WINDOW 29+9 -> 38, lease check 29+1 -> 68, evaluation 29+5 (fails) -> 102,
        // FINISH 29+1 -> 132 > 120. Each call is bounded, yet the checkpoint never moves
        // and the same first device is retried every round.
        Time time = new Time();
        List<Device> devices = fleet(6, i -> true);
        FakeCheckpoint cp = new FakeCheckpoint(time);
        cp.callCost = Duration.ofSeconds(30);
        FakeWindow w = new FakeWindow(devices, time);
        w.readCost = Duration.ofSeconds(38);
        FakeEvaluator ev = new FakeEvaluator(time);
        ev.cost = Duration.ofSeconds(34);
        ev.failing.add(devices.get(0).id());
        InitialInventorySweepRound r = round(cp, w, ev, time, 6, 100, Duration.ofSeconds(20));

        for (int i = 0; i < 6; i++) {
            r.run();
            time.advance(Duration.ofSeconds(121));
        }
        assertThat(cp.cursor).as("persistent checkpoint advanced").isNotNull();
        assertThat(ev.attempted).as("devices after the failing first one were reached")
                .contains(devices.get(1).id(), devices.get(2).id());
        assertThat(ev.attempted.stream().filter(devices.get(0).id()::equals).count())
                .as("the failing first device is not retried every round").isLessThan(6);
    }

    @Test
    void progressPersistedByRenewalsSurvivesALostFinish() {
        Time time = new Time();
        List<Device> devices = fleet(6, i -> true);
        FakeCheckpoint cp = new FakeCheckpoint(time);
        cp.finishFails = true;   // e.g. FINISH cannot get a connection before the lease ends
        FakeEvaluator ev = new FakeEvaluator(time);
        InitialInventorySweepRound r = round(cp, new FakeWindow(devices, time), ev, time, 6, 3,
                Duration.ofSeconds(20));

        InitialInventorySweepRound.Outcome o = r.run();
        assertThat(o.kind()).isEqualTo(InitialInventorySweepRound.Kind.LEASE_LOST_AFTER_PROGRESS);
        assertThat(o.progressed()).isTrue();
        assertThat(cp.cursor).as("persisted before the 3rd attempt").isEqualTo(devices.get(1).id());

        cp.finishFails = false;
        time.advance(Duration.ofSeconds(121));   // lost lease expires; next claim resumes
        r.run();
        assertThat(ev.attempted.subList(3, 6)).as("only the last unconfirmed attempt is repeated")
                .containsExactly(devices.get(2).id(), devices.get(3).id(), devices.get(4).id());
    }

    @Test
    void anExpiredOrSupersededHolderCannotRenewOrMoveTheCursor() {
        Time time = new Time();
        FakeCheckpoint cp = new FakeCheckpoint(time);
        UUID old = UUID.randomUUID();
        assertThat(cp.claim(old, Duration.ofSeconds(120))).isPresent();
        time.advance(Duration.ofSeconds(121));
        assertThat(cp.renew(old, UUID.randomUUID(), Duration.ofSeconds(120))).as("expired, no new owner").isFalse();
        assertThat(cp.cursor).isNull();
        UUID fresh = UUID.randomUUID();
        assertThat(cp.claim(fresh, Duration.ofSeconds(120))).isPresent();
        assertThat(cp.renew(old, UUID.randomUUID(), Duration.ofSeconds(120))).as("superseded").isFalse();
        assertThat(cp.cursor).isNull();
        assertThat(cp.token).isEqualTo(fresh);
    }

    @Test
    void theLeaseContractCoversTwoConnectionWaitsPerStep() {
        Duration acq = Duration.ofSeconds(30);
        Duration ten = Duration.ofSeconds(10);
        Duration two = Duration.ofSeconds(2);
        // defaults: 2*30 + 10 + 2 + 5 = 77 <= 120
        assertThat(InitialInventorySweeper.leaseContractViolation(Duration.ofSeconds(120), acq, ten, ten, two)).isNull();
        assertThat(InitialInventorySweeper.leaseContractViolation(Duration.ofSeconds(77), acq, ten, ten, two)).isNull();
        assertThat(InitialInventorySweeper.leaseContractViolation(Duration.ofSeconds(76), acq, ten, ten, two))
                .contains("sweeper-lease");
        assertThat(InitialInventorySweeper.leaseContractViolation(Duration.ofSeconds(90), acq,
                Duration.ofSeconds(30), ten, two)).as("the slower of window / evaluation counts: 2*30+30+2+5 s").contains("PT1M37S");
    }

    // ---- property check ----------------------------------------------------------------

    @Test
    void seededPropertyEveryStableCandidateIsReachedWithinTheBound() {
        Random random = new Random(1206);
        for (int iteration = 0; iteration < 2_000; iteration++) {
            Time time = new Time();
            int n = 1 + random.nextInt(40);
            double density = random.nextDouble();
            List<Device> devices = fleet(n, i -> random.nextDouble() < density);
            int window = 1 + random.nextInt(8);
            int attempts = 1 + random.nextInt(window);
            FakeCheckpoint cp = new FakeCheckpoint(time);
            if (random.nextBoolean() && n > 0) {
                cp.cursor = devices.get(random.nextInt(n)).id();   // arbitrary persisted start
            }
            FakeWindow w = new FakeWindow(devices, time);
            w.readCost = Duration.ofSeconds(random.nextInt(25));   // includes Codex's 21 s case
            FakeEvaluator ev = new FakeEvaluator(time);
            ev.cost = Duration.ofSeconds(random.nextInt(12));
            for (Device d : devices) {
                if (d.eligible() && random.nextInt(5) == 0) {
                    ev.failing.add(d.id());
                }
            }
            InitialInventorySweepRound r = round(cp, w, ev, time, window, attempts, Duration.ofSeconds(20));
            Set<UUID> candidates = new HashSet<>();
            devices.stream().filter(Device::eligible).forEach(d -> candidates.add(d.id()));
            int bound = (int) Math.ceil(n / (double) window) + candidates.size() + 2;   // a >= 1 (min-one)
            int progressed = 0;
            Set<UUID> lap = new HashSet<>();
            while (!ev.attempted.containsAll(candidates) && progressed <= bound) {
                int before = ev.attempted.size();
                InitialInventorySweepRound.Outcome o = r.run();
                for (UUID a : ev.attempted.subList(before, ev.attempted.size())) {
                    assertThat(lap.add(a)).as("no revisit inside one lap (iteration %d)", iteration).isTrue();
                }
                if (o.kind() == InitialInventorySweepRound.Kind.END_OF_TABLE) {
                    lap.clear();
                }
                if (o.progressed()) {
                    progressed++;
                }
                time.advance(Duration.ofSeconds(61));
            }
            assertThat(ev.attempted).as("iteration %d: n=%d W=%d B=%d", iteration, n, window, attempts)
                    .containsAll(candidates);
            assertThat(progressed).isLessThanOrEqualTo(bound);
        }
    }
}
