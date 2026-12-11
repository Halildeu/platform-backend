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
import java.util.ArrayDeque;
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
 *   <li>the heartbeat thread never runs the work itself and never waits.</li>
 * </ul>
 *
 * <p>Cross-AI review R2 — fair admission with bounded backpressure. When the
 * worker queue is full a trigger is not simply dropped (that let devices that
 * were already served refill the queue in every later burst while the same
 * tail device never got in). It waits in a small admission area in front of
 * the worker, as large as the worker queue, which is drained into the worker
 * whenever it has room. A newcomer never overtakes a device already waiting.
 * A device whose trigger had to be dropped because that area was also full is
 * remembered (bounded) with the time of its first drop and gets the priority
 * lane next time: it is admitted ahead of ordinary waiters, longest-dropped
 * first, and if the area is full it takes the place of the newest ordinary
 * waiter, or else of a priority waiter that was dropped more recently than
 * itself (which is dropped again, keeping its original drop time). Ordering by
 * drop time rather than by arrival is what keeps the same burst order from
 * shutting out the same tail devices again and again, so a device that keeps
 * sending heartbeats is admitted after a bounded number of bursts. Only a shutdown or a full priority lane drops a trigger outright;
 * the state lives in the database and the next heartbeat triggers again,
 * which is safe because the service is idempotent under the device row lock.
 * All of this is per instance; uniqueness across instances is the database's.
 * The event carries only the tenant and device ids taken from the authenticated
 * device record, so the worker needs no request or security context.
 */
@Component
@ConditionalOnPrimaryEndpointPlane
public class InitialInventoryAutoCollectListener implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(InitialInventoryAutoCollectListener.class);
    /** Remembered dropped devices: at most this many times the admission capacity (min 1,000). */
    private static final int DROPPED_MEMORY_FACTOR = 10;
    /** A remembered drop older than this many recheck intervals is forgotten (device went silent). */
    private static final long DROPPED_MEMORY_INTERVALS = 60;
    private static final long NOT_DROPPED = Long.MIN_VALUE;

    private final InitialInventoryAutoCollectService service;
    private final ThreadPoolExecutor worker;
    private final Set<UUID> queuedDevices = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> lastCheckedNanos = new ConcurrentHashMap<>();
    private final AtomicLong lastPruneNanos = new AtomicLong(System.nanoTime());
    private final AtomicLong sweeps = new AtomicLong();
    private final long recheckIntervalNanos;
    private final AtomicLong droppedTriggers = new AtomicLong();
    /** Guards both waiting lanes; held only for O(1) deque work and a non-blocking execute. */
    private final Object admission = new Object();
    /** Priority lane ordered by first-drop time, oldest first (ties by device id). */
    private final java.util.TreeSet<Trigger> waitingPriority = new java.util.TreeSet<>(
            java.util.Comparator.comparingLong(Trigger::droppedSince).thenComparing(Trigger::deviceId));
    private final ArrayDeque<Trigger> waitingOrdinary = new ArrayDeque<>();
    private final int waitingCapacity;
    /** Devices whose trigger was dropped, with the drop time; bounded, cleared when served or stale. */
    private final Map<UUID, Long> droppedSinceNanos = new ConcurrentHashMap<>();
    private final int droppedMemoryCapacity;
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
        this.droppedMemoryCapacity = Math.max(1_000, DROPPED_MEMORY_FACTOR * waitingCapacity);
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
        Long droppedSince = droppedSinceNanos.get(deviceId);
        admit(new Trigger(tenantId, deviceId, droppedSince == null ? NOT_DROPPED : droppedSince));
    }

    private void admit(Trigger trigger) {
        Trigger dropped = null;
        boolean priority = trigger.droppedSince() != NOT_DROPPED;
        synchronized (admission) {
            if (worker.isShutdown()) {
                dropped = trigger;
            } else if (waitingPriority.isEmpty() && waitingOrdinary.isEmpty() && tryExecute(trigger)) {
                return;
            } else if (waitingPriority.size() + waitingOrdinary.size() < waitingCapacity) {
                if (priority) {
                    waitingPriority.add(trigger);
                } else {
                    waitingOrdinary.addLast(trigger);
                }
            } else if (priority && !waitingOrdinary.isEmpty()) {
                dropped = waitingOrdinary.pollLast();
                waitingPriority.add(trigger);
            } else if (priority && waitingPriority.comparator().compare(trigger, waitingPriority.last()) < 0) {
                dropped = waitingPriority.pollLast();
                waitingPriority.add(trigger);
            } else {
                dropped = trigger;
            }
            promoteWaiting();
        }
        if (dropped != null) {
            drop(dropped);
        }
    }

    /** Moves waiting triggers into the worker while it accepts them, priority lane first. Hold {@code admission}. */
    private void promoteWaiting() {
        while (true) {
            if (!waitingPriority.isEmpty()) {
                if (!tryExecute(waitingPriority.first())) {
                    return;
                }
                waitingPriority.pollFirst();
            } else if (!waitingOrdinary.isEmpty()) {
                if (!tryExecute(waitingOrdinary.peekFirst())) {
                    return;
                }
                waitingOrdinary.pollFirst();
            } else {
                return;
            }
        }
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
        if (!worker.isShutdown() && droppedSinceNanos.size() < droppedMemoryCapacity) {
            droppedSinceNanos.putIfAbsent(deviceId, System.nanoTime());
        }
        long dropped = droppedTriggers.incrementAndGet();
        log.warn("First inventory trigger dropped for device {} (admission full or stopping; "
                + "its next heartbeat gets priority; dropped so far: {})", deviceId, dropped);
    }

    private void run(UUID tenantId, UUID deviceId) {
        // This task left the worker queue: make room for whoever is waiting.
        synchronized (admission) {
            promoteWaiting();
        }
        droppedSinceNanos.remove(deviceId);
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
            // A dropped device that never came back is forgotten after a while.
            long staleDropNanos = recheckIntervalNanos * DROPPED_MEMORY_INTERVALS;
            droppedSinceNanos.values().removeIf(at -> now - at >= staleDropNanos);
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

    /** Triggers waiting in the admission area (both lanes); bounded by the worker queue capacity. */
    int waitingDevices() {
        synchronized (admission) {
            return waitingPriority.size() + waitingOrdinary.size();
        }
    }

    /** Devices remembered as dropped (they get the priority lane); bounded. */
    int droppedDevicesRemembered() {
        return droppedSinceNanos.size();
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
            for (Trigger waiting : waitingPriority) {
                queuedDevices.remove(waiting.deviceId());
            }
            for (Trigger waiting : waitingOrdinary) {
                queuedDevices.remove(waiting.deviceId());
            }
            waitingPriority.clear();
            waitingOrdinary.clear();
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

    /** {@code droppedSince} is the device's first-drop time, or {@link #NOT_DROPPED}. */
    private record Trigger(UUID tenantId, UUID deviceId, long droppedSince) {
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
