package com.example.endpointadmin.service;

import com.example.endpointadmin.config.ConditionalOnPrimaryEndpointPlane;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bridges a committed heartbeat to {@link InitialInventoryAutoCollectService}
 * (platform-backend#1206). Mirrors {@code RolloutFailureAutoIngestListener}:
 * runs AFTER_COMMIT, so the heartbeat is durable whatever happens here, and
 * never turns an accepted heartbeat into an error for the agent.
 *
 * <p>Cross-AI review F2: the heartbeat is the hottest request path, so the
 * check-and-queue work does not run on the request thread. An AFTER_COMMIT
 * callback still holds the heartbeat's connection, and a REQUIRES_NEW there
 * asks the pool for a second one — enough concurrent heartbeats then wait on
 * each other until the pool times out. Instead:
 * <ul>
 *   <li>the feature flag is read before any transactional call, so a
 *       switched-off feature costs nothing;</li>
 *   <li>the work is handed to a small bounded worker of its own, so at most
 *       {@code worker-threads} extra connections are used however many
 *       heartbeats arrive;</li>
 *   <li>a device already waiting in the queue is not queued twice, and a
 *       device checked a moment ago is not checked again until
 *       {@code recheck-interval} has passed, so devices that are already
 *       served cannot keep a full queue to themselves and starve the
 *       others;</li>
 *   <li>the heartbeat thread never runs the work itself and never touches the
 *       database; it only takes a short lock to place the trigger.</li>
 * </ul>
 *
 * <p>Cross-AI review R2 — rotating admission with bounded backpressure.
 * When the worker queue is full a trigger waits in a small admission area in
 * front of the worker (as large as the worker queue), drained into the worker
 * whenever it has room. Which waiter goes next is decided by a cursor that
 * rotates over a fixed ring of device positions (a mixed hash of the device
 * id): the waiter closest after the cursor is admitted and the cursor moves to
 * it. When the area is full a newcomer closer to the cursor than the farthest
 * waiter takes that waiter's place (the waiter is dropped); otherwise the
 * newcomer is dropped. A device just admitted sits right behind the cursor,
 * the farthest position, so devices that were served cannot keep the area to
 * themselves; and as the cursor sweeps the ring every position comes up in
 * turn whatever order the heartbeats arrive in. So in a finite fleet whose
 * devices keep sending heartbeats every device is admitted, at the pace the
 * workers allow; nothing per device is remembered beyond the area itself,
 * which stays strictly bounded. A dropped trigger is not lost for good: the
 * state lives in the database and the next heartbeat triggers again, which is
 * safe because the service is idempotent under the device row lock. All of
 * this is per instance; uniqueness across instances is the database's.
 * The event carries only the tenant and device ids taken from the authenticated
 * device record, so the worker needs no request or security context.
 */
@Component
@ConditionalOnPrimaryEndpointPlane
public class InitialInventoryAutoCollectListener implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(InitialInventoryAutoCollectListener.class);

    private final InitialInventoryAutoCollectService service;
    private final ThreadPoolExecutor worker;
    private final Set<UUID> queuedDevices = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> lastCheckedNanos = new ConcurrentHashMap<>();
    private final AtomicLong lastPruneNanos = new AtomicLong(System.nanoTime());
    private final AtomicLong sweeps = new AtomicLong();
    private final long recheckIntervalNanos;
    private final AtomicLong droppedTriggers = new AtomicLong();
    /**
     * Guards the admission area and the cursor. Held for a scan of at most
     * {@code waitingCapacity} entries and non-blocking {@code execute} calls.
     */
    private final Object admission = new Object();
    private final ArrayList<Trigger> waiting = new ArrayList<>();
    private final int waitingCapacity;
    /** Ring position of the last waiter admitted to the worker; only moves forward around the ring. */
    private long cursor;
    private final AtomicLong failedRuns = new AtomicLong();

    @Autowired
    public InitialInventoryAutoCollectListener(
            InitialInventoryAutoCollectService service,
            @Value("${endpoint-admin.commands.auto-initial-inventory.worker-threads:2}") int workerThreads,
            @Value("${endpoint-admin.commands.auto-initial-inventory.queue-capacity:500}") int queueCapacity,
            @Value("${endpoint-admin.commands.auto-initial-inventory.recheck-interval:PT1M}") Duration recheckInterval) {
        this(service, newWorker(workerThreads, queueCapacity), recheckInterval);
    }

    InitialInventoryAutoCollectListener(InitialInventoryAutoCollectService service, ThreadPoolExecutor worker) {
        this(service, worker, Duration.ZERO);
    }

    InitialInventoryAutoCollectListener(InitialInventoryAutoCollectService service,
                                        ThreadPoolExecutor worker,
                                        Duration recheckInterval) {
        this.service = service;
        this.worker = worker;
        this.recheckIntervalNanos = recheckInterval == null || recheckInterval.isNegative()
                ? 0L : recheckInterval.toNanos();
        this.waitingCapacity = Math.max(1, worker.getQueue().remainingCapacity());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onHeartbeatRecorded(DeviceHeartbeatRecordedEvent event) {
        if (!event.collectInventoryCapable() || !service.isEnabled()) {
            return;
        }
        UUID tenantId = event.tenantId();
        UUID deviceId = event.deviceId();
        if (tenantId == null || deviceId == null || checkedRecently(deviceId) || !queuedDevices.add(deviceId)) {
            return;
        }
        // Re-check after claiming the slot: a worker remembers a finished check
        // before it releases the device, so a heartbeat that read the map just
        // before that and claimed the slot just after it must not check again.
        if (checkedRecently(deviceId)) {
            queuedDevices.remove(deviceId);
            return;
        }
        admit(new Trigger(tenantId, deviceId, ringPosition(deviceId)));
    }

    private void admit(Trigger trigger) {
        Trigger dropped = null;
        synchronized (admission) {
            if (worker.isShutdown()) {
                dropped = trigger;
            } else if (waiting.isEmpty() && tryExecute(trigger)) {
                return;
            } else if (waiting.size() < waitingCapacity) {
                waiting.add(trigger);
            } else {
                int farthest = farthestWaiter();
                if (Long.compareUnsigned(distance(trigger), distance(waiting.get(farthest))) < 0) {
                    dropped = waiting.set(farthest, trigger);
                } else {
                    dropped = trigger;
                }
            }
            promoteWaiting();
        }
        if (dropped != null) {
            drop(dropped);
        }
    }

    /**
     * Moves waiters into the worker while it accepts them, closest after the
     * cursor first, advancing the cursor to each one. Hold {@code admission}.
     */
    private void promoteWaiting() {
        while (!waiting.isEmpty()) {
            int nearest = nearestWaiter();
            Trigger next = waiting.get(nearest);
            if (!tryExecute(next)) {
                return;
            }
            removeWaiter(nearest);
            cursor = next.ringPosition();
        }
    }

    /** Distance on the ring from just after the cursor; the device at the cursor itself is farthest. */
    private long distance(Trigger trigger) {
        return trigger.ringPosition() - cursor - 1;
    }

    private int nearestWaiter() {
        int best = 0;
        for (int i = 1; i < waiting.size(); i++) {
            if (Long.compareUnsigned(distance(waiting.get(i)), distance(waiting.get(best))) < 0) {
                best = i;
            }
        }
        return best;
    }

    private int farthestWaiter() {
        int worst = 0;
        for (int i = 1; i < waiting.size(); i++) {
            if (Long.compareUnsigned(distance(waiting.get(i)), distance(waiting.get(worst))) > 0) {
                worst = i;
            }
        }
        return worst;
    }

    private void removeWaiter(int index) {
        int last = waiting.size() - 1;
        waiting.set(index, waiting.get(last));
        waiting.remove(last);
    }

    /**
     * Fixed ring position of a device: a 64-bit mix (SplitMix64 finaliser) of its
     * id, so positions are spread evenly even for time-ordered ids.
     */
    static long ringPosition(UUID deviceId) {
        long z = deviceId.getMostSignificantBits() * 0x9E3779B97F4A7C15L ^ deviceId.getLeastSignificantBits();
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private boolean tryExecute(Trigger trigger) {
        try {
            worker.execute(() -> run(trigger.tenantId(), trigger.deviceId()));
            return true;
        } catch (RejectedExecutionException full) {
            return false;
        }
    }

    private void drop(Trigger trigger) {
        UUID deviceId = trigger.deviceId();
        queuedDevices.remove(deviceId);
        long dropped = droppedTriggers.incrementAndGet();
        log.warn("First inventory trigger dropped for device {} (admission full or stopping; "
                + "the next heartbeat retries; dropped so far: {})", deviceId, dropped);
    }

    private void run(UUID tenantId, UUID deviceId) {
        // This task left the worker queue: make room for whoever is waiting.
        synchronized (admission) {
            promoteWaiting();
        }
        try {
            service.enqueueIfNeeded(tenantId, deviceId)
                    .ifPresent(commandId -> log.info(
                            "Queued first inventory collection {} for device {} (no snapshot yet)",
                            commandId, deviceId));
            rememberChecked(deviceId);
        } catch (RuntimeException ex) {
            long failed = failedRuns.incrementAndGet();
            // Exception type only: messages of persistence errors can carry row values.
            log.warn("Could not queue first inventory collection for device {} ({}); next heartbeat retries; "
                    + "failed so far: {}", deviceId, ex.getClass().getSimpleName(), failed);
        } finally {
            queuedDevices.remove(deviceId);
        }
    }

    /** A completed check is not repeated for the same device within the recheck interval. */
    private boolean checkedRecently(UUID deviceId) {
        if (recheckIntervalNanos == 0L) {
            return false;
        }
        Long checkedAt = lastCheckedNanos.get(deviceId);
        return checkedAt != null && System.nanoTime() - checkedAt < recheckIntervalNanos;
    }

    private void rememberChecked(UUID deviceId) {
        if (recheckIntervalNanos == 0L) {
            return;
        }
        long now = System.nanoTime();
        lastCheckedNanos.put(deviceId, now);
        // Entries only matter for one interval. Sweep at most once per interval
        // (one caller wins the CAS), so the map holds roughly the devices checked
        // in the last two intervals and the sweep costs O(n) per interval, not per
        // heartbeat. A device that stays silent longer than that is forgotten and
        // is checked on its very next heartbeat.
        long lastPrune = lastPruneNanos.get();
        if (now - lastPrune >= recheckIntervalNanos && lastPruneNanos.compareAndSet(lastPrune, now)) {
            lastCheckedNanos.values().removeIf(at -> now - at >= recheckIntervalNanos);
            sweeps.incrementAndGet();
        }
    }

    /** How often the remembered devices were swept (at most once per recheck interval). */
    long sweeps() {
        return sweeps.get();
    }

    /** Devices currently remembered by the recheck interval (bounded by the devices of ~2 intervals). */
    int rememberedDevices() {
        return lastCheckedNanos.size();
    }

    /** Triggers waiting in the admission area; strictly bounded by the worker queue capacity. */
    int waitingDevices() {
        synchronized (admission) {
            return waiting.size();
        }
    }

    /** Triggers dropped because the admission area was full or the listener stopping. */
    long droppedTriggers() {
        return droppedTriggers.get();
    }

    /** Worker runs that ended in an exception (the next heartbeat retries). */
    long failedRuns() {
        return failedRuns.get();
    }

    /** Test hook: waits until nothing is queued or running. */
    boolean awaitIdle(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (queuedDevices.isEmpty() && waitingDevices() == 0
                    && worker.getQueue().isEmpty() && worker.getActiveCount() == 0) {
                return true;
            }
            Thread.sleep(10);
        }
        return false;
    }

    @Override
    public void destroy() throws InterruptedException {
        synchronized (admission) {
            worker.shutdown();
            for (Trigger parked : waiting) {
                queuedDevices.remove(parked.deviceId());
            }
            waiting.clear();
        }
        if (!worker.awaitTermination(5, TimeUnit.SECONDS)) {
            worker.shutdownNow();
        }
    }

    static ThreadPoolExecutor newWorker(int threads, int queueCapacity) {
        int size = Math.max(1, threads);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(size, size, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(Math.max(1, queueCapacity)), new WorkerThreads(),
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private record Trigger(UUID tenantId, UUID deviceId, long ringPosition) {
    }

    private static final class WorkerThreads implements ThreadFactory {
        private final AtomicInteger counter = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "auto-initial-inventory-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
