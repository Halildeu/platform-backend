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
 *       {@code recheck-interval} has passed;</li>
 *   <li>a full queue (or a shutdown) drops the trigger — the heartbeat thread
 *       never runs the work itself and never touches the database.</li>
 * </ul>
 * This listener is only the low-latency path (Cross-AI review R2, ADR rev 4):
 * it makes no fairness or progress promise of its own. A dropped trigger is
 * not lost, because the obligation lives in the database ("no snapshot
 * yet"); {@code InitialInventorySweeper} pages through the devices with a
 * persistent checkpoint and reaches every eligible device whatever the
 * heartbeat timing. Both paths are safe together: the service is idempotent
 * under the device row lock.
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
        try {
            worker.execute(() -> run(tenantId, deviceId));
        } catch (RejectedExecutionException full) {
            queuedDevices.remove(deviceId);
            long dropped = droppedTriggers.incrementAndGet();
            log.warn("First inventory trigger dropped for device {} (worker queue full or stopping; "
                    + "the next heartbeat retries; dropped so far: {})", deviceId, dropped);
        }
    }

    private void run(UUID tenantId, UUID deviceId) {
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

    /** Triggers dropped because the worker queue was full or stopping. */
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
            if (queuedDevices.isEmpty() && worker.getQueue().isEmpty() && worker.getActiveCount() == 0) {
                return true;
            }
            Thread.sleep(10);
        }
        return false;
    }

    @Override
    public void destroy() throws InterruptedException {
        worker.shutdown();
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
