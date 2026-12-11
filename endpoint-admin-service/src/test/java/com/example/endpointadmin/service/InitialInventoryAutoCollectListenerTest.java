package com.example.endpointadmin.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * platform-backend#1206 — the listener must never turn an accepted heartbeat into an error.
 * Cross-AI review F2 — and it must never make the heartbeat thread wait for, or run, the work.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InitialInventoryAutoCollectListenerTest {

    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID DEVICE = UUID.randomUUID();
    private static final Duration IDLE = Duration.ofSeconds(10);

    @Mock private InitialInventoryAutoCollectService service;

    private InitialInventoryAutoCollectListener listener;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setUp() {
        when(service.isEnabled()).thenReturn(true);
        listener = listener(2, 500);
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(InitialInventoryAutoCollectListener.class)).addAppender(logs);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        ((Logger) LoggerFactory.getLogger(InitialInventoryAutoCollectListener.class)).detachAppender(logs);
        listener.destroy();
    }

    private InitialInventoryAutoCollectListener listener(int threads, int queue) {
        return new InitialInventoryAutoCollectListener(service,
                InitialInventoryAutoCollectListener.newWorker(threads, queue));
    }

    private static DeviceHeartbeatRecordedEvent heartbeat(UUID device) {
        return new DeviceHeartbeatRecordedEvent(TENANT, device, true);
    }

    @Test
    void asksTheServiceForACollectCapableDevice() throws InterruptedException {
        when(service.enqueueIfNeeded(TENANT, DEVICE)).thenReturn(Optional.of(UUID.randomUUID()));

        listener.onHeartbeatRecorded(heartbeat(DEVICE));

        assertThat(listener.awaitIdle(IDLE)).isTrue();
        verify(service).enqueueIfNeeded(TENANT, DEVICE);
    }

    @Test
    void ignoresAnAgentThatCannotCollect() throws InterruptedException {
        listener.onHeartbeatRecorded(new DeviceHeartbeatRecordedEvent(TENANT, DEVICE, false));

        assertThat(listener.awaitIdle(IDLE)).isTrue();
        verifyNoInteractions(service);
    }

    @Test
    void aSwitchedOffFeatureNeverReachesTheTransactionalCall() throws InterruptedException {
        when(service.isEnabled()).thenReturn(false);

        listener.onHeartbeatRecorded(heartbeat(DEVICE));

        assertThat(listener.awaitIdle(IDLE)).isTrue();
        verify(service, never()).enqueueIfNeeded(any(), any());
    }

    @Test
    void swallowsAFailureSoTheCommittedHeartbeatStaysAccepted() throws InterruptedException {
        when(service.enqueueIfNeeded(TENANT, DEVICE)).thenThrow(new CannotAcquireLockException("lock timeout"));

        assertThatCode(() -> listener.onHeartbeatRecorded(heartbeat(DEVICE))).doesNotThrowAnyException();

        assertThat(listener.awaitIdle(IDLE)).isTrue();
        assertThat(listener.failedRuns()).isEqualTo(1);
    }

    @Test
    void theWorkNeverRunsOnTheHeartbeatThread() throws InterruptedException {
        Thread caller = Thread.currentThread();
        List<Thread> ranOn = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(service.enqueueIfNeeded(eq(TENANT), any())).thenAnswer(inv -> {
            ranOn.add(Thread.currentThread());
            return Optional.empty();
        });

        listener.onHeartbeatRecorded(heartbeat(DEVICE));

        assertThat(listener.awaitIdle(IDLE)).isTrue();
        assertThat(ranOn).hasSize(1).doesNotContain(caller);
        assertThat(ranOn.get(0).getName()).startsWith("auto-initial-inventory-");
    }

    @Test
    void aFullQueueDropsTheTriggerInsteadOfRunningItOnTheHeartbeatThread() throws InterruptedException {
        listener.destroy();
        listener = listener(1, 1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch busy = new CountDownLatch(1);
        Thread caller = Thread.currentThread();
        ConcurrentHashMap<UUID, Thread> ranOn = new ConcurrentHashMap<>();
        when(service.enqueueIfNeeded(eq(TENANT), any())).thenAnswer(inv -> {
            ranOn.put(inv.getArgument(1), Thread.currentThread());
            busy.countDown();
            release.await(10, TimeUnit.SECONDS);
            return Optional.empty();
        });
        UUID running = UUID.randomUUID();
        UUID waiting = UUID.randomUUID();
        UUID overflow = UUID.randomUUID();

        listener.onHeartbeatRecorded(heartbeat(running));
        assertThat(busy.await(10, TimeUnit.SECONDS)).isTrue();
        listener.onHeartbeatRecorded(heartbeat(waiting));
        long started = System.nanoTime();
        listener.onHeartbeatRecorded(heartbeat(overflow));
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(tookMs).as("the heartbeat thread does not wait for the worker").isLessThan(200);
        assertThat(listener.droppedTriggers()).isEqualTo(1);
        release.countDown();
        assertThat(listener.awaitIdle(IDLE)).isTrue();
        assertThat(ranOn).containsOnlyKeys(running, waiting).doesNotContainValue(caller);
        assertThat(logs.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("dropped").contains(overflow.toString()));

        // Recovery: the dropped device's next heartbeat is accepted again.
        listener.onHeartbeatRecorded(heartbeat(overflow));
        assertThat(listener.awaitIdle(IDLE)).isTrue();
        verify(service).enqueueIfNeeded(TENANT, overflow);
    }

    @Test
    void aDeviceAlreadyWaitingIsNotQueuedTwice() throws InterruptedException {
        listener.destroy();
        listener = listener(1, 10);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch busy = new CountDownLatch(1);
        UUID blocker = UUID.randomUUID();
        when(service.enqueueIfNeeded(TENANT, blocker)).thenAnswer(inv -> {
            busy.countDown();
            release.await(10, TimeUnit.SECONDS);
            return Optional.empty();
        });
        when(service.enqueueIfNeeded(TENANT, DEVICE)).thenReturn(Optional.empty());

        listener.onHeartbeatRecorded(heartbeat(blocker));
        assertThat(busy.await(10, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 5; i++) {
            listener.onHeartbeatRecorded(heartbeat(DEVICE));
        }
        release.countDown();

        assertThat(listener.awaitIdle(IDLE)).isTrue();
        verify(service, times(1)).enqueueIfNeeded(TENANT, DEVICE);
        assertThat(listener.droppedTriggers()).isZero();
    }

    @Test
    void aStoppedListenerDropsQuietlyAndANewOneRecovers() throws InterruptedException {
        when(service.enqueueIfNeeded(TENANT, DEVICE)).thenReturn(Optional.empty());
        listener.destroy();

        assertThatCode(() -> listener.onHeartbeatRecorded(heartbeat(DEVICE))).doesNotThrowAnyException();
        assertThat(listener.droppedTriggers()).isEqualTo(1);
        verify(service, never()).enqueueIfNeeded(any(), any());

        listener = listener(2, 500); // a restarted instance
        listener.onHeartbeatRecorded(heartbeat(DEVICE));
        assertThat(listener.awaitIdle(IDLE)).isTrue();
        verify(service).enqueueIfNeeded(TENANT, DEVICE);
    }

    @Test
    void aDeviceCheckedAMomentAgoIsNotCheckedAgainWithinTheRecheckInterval() throws InterruptedException {
        listener.destroy();
        listener = new InitialInventoryAutoCollectListener(service,
                InitialInventoryAutoCollectListener.newWorker(2, 500), Duration.ofHours(1));
        UUID other = UUID.randomUUID();
        when(service.enqueueIfNeeded(eq(TENANT), any())).thenReturn(Optional.empty());

        listener.onHeartbeatRecorded(heartbeat(DEVICE));
        assertThat(listener.awaitIdle(IDLE)).isTrue();
        listener.onHeartbeatRecorded(heartbeat(DEVICE));
        listener.onHeartbeatRecorded(heartbeat(other));
        assertThat(listener.awaitIdle(IDLE)).isTrue();

        verify(service, times(1)).enqueueIfNeeded(TENANT, DEVICE);
        verify(service, times(1)).enqueueIfNeeded(TENANT, other);
    }

    @Test
    void aFailedCheckIsRetriedOnTheNextHeartbeatDespiteTheRecheckInterval() throws InterruptedException {
        listener.destroy();
        listener = new InitialInventoryAutoCollectListener(service,
                InitialInventoryAutoCollectListener.newWorker(2, 500), Duration.ofHours(1));
        when(service.enqueueIfNeeded(TENANT, DEVICE))
                .thenThrow(new CannotAcquireLockException("lock timeout"))
                .thenReturn(Optional.empty());

        listener.onHeartbeatRecorded(heartbeat(DEVICE));
        assertThat(listener.awaitIdle(IDLE)).isTrue();
        listener.onHeartbeatRecorded(heartbeat(DEVICE));
        assertThat(listener.awaitIdle(IDLE)).isTrue();

        verify(service, times(2)).enqueueIfNeeded(TENANT, DEVICE);
    }

    @Test
    void rememberedDevicesAreForgottenAfterTheIntervalSoASilentDeviceIsCheckedOnItsNextHeartbeat()
            throws InterruptedException {
        listener.destroy();
        Duration interval = Duration.ofSeconds(1);
        listener = new InitialInventoryAutoCollectListener(service,
                InitialInventoryAutoCollectListener.newWorker(2, 500), interval);
        when(service.enqueueIfNeeded(eq(TENANT), any())).thenReturn(Optional.empty());
        UUID silent = UUID.randomUUID();
        for (int i = 0; i < 50; i++) {
            listener.onHeartbeatRecorded(heartbeat(i == 0 ? silent : UUID.randomUUID()));
        }
        assertThat(listener.awaitIdle(IDLE)).isTrue();
        assertThat(listener.rememberedDevices()).isEqualTo(50);

        Thread.sleep(interval.toMillis() * 2 + 50); // the 50 devices go silent for two intervals
        listener.onHeartbeatRecorded(heartbeat(DEVICE)); // any check sweeps the stale entries
        assertThat(listener.awaitIdle(IDLE)).isTrue();
        assertThat(listener.rememberedDevices()).as("only the device checked just now").isEqualTo(1);
        assertThat(listener.sweeps()).isEqualTo(1);

        listener.onHeartbeatRecorded(heartbeat(silent)); // back after a long silence: checked at once
        assertThat(listener.awaitIdle(IDLE)).isTrue();
        verify(service, times(2)).enqueueIfNeeded(TENANT, silent);
    }

    @Test
    void rememberingADeviceDoesNotSweepTheWholeMapOnEveryHeartbeat() throws InterruptedException {
        listener.destroy();
        listener = new InitialInventoryAutoCollectListener(service,
                InitialInventoryAutoCollectListener.newWorker(4, 50_000), Duration.ofHours(1));
        when(service.enqueueIfNeeded(eq(TENANT), any())).thenReturn(Optional.empty());
        int devices = 20_000;
        long started = System.nanoTime();
        for (int i = 0; i < devices; i++) {
            listener.onHeartbeatRecorded(heartbeat(UUID.randomUUID()));
        }
        assertThat(listener.awaitIdle(Duration.ofSeconds(60))).isTrue();
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(listener.rememberedDevices()).isEqualTo(devices);
        assertThat(listener.sweeps()).as("no sweep inside one interval, however many devices").isZero();
        System.out.printf("F2-recheck: devices=%d remembered=%d sweeps=%d took_ms=%d%n",
                devices, listener.rememberedDevices(), listener.sweeps(), tookMs);
    }

    @Test
    void underConcurrentHeartbeatsADeviceIsNeverCheckedTwiceWithinTheInterval() throws InterruptedException {
        listener.destroy();
        Duration interval = Duration.ofMillis(200);
        listener = new InitialInventoryAutoCollectListener(service,
                InitialInventoryAutoCollectListener.newWorker(2, 2_000), interval);
        java.util.Map<UUID, Long> lastStart = new ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicLong minGap = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
        when(service.enqueueIfNeeded(eq(TENANT), any())).thenAnswer(inv -> {
            long now = System.nanoTime();
            Long prev = lastStart.put(inv.getArgument(1), now);
            if (prev != null) {
                minGap.accumulateAndGet(now - prev, Math::min);
            }
            return Optional.empty();
        });
        List<UUID> devices = new java.util.ArrayList<>();
        for (int i = 0; i < 2_000; i++) {
            devices.add(UUID.randomUUID());
        }
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.ExecutorService senders = java.util.concurrent.Executors.newFixedThreadPool(8);
        for (int t = 0; t < 8; t++) {
            senders.submit(() -> {
                java.util.concurrent.ThreadLocalRandom r = java.util.concurrent.ThreadLocalRandom.current();
                while (!stop.get()) {
                    listener.onHeartbeatRecorded(heartbeat(devices.get(r.nextInt(devices.size()))));
                }
            });
        }
        Thread.sleep(3_000);
        stop.set(true);
        senders.shutdown();
        assertThat(senders.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        assertThat(listener.awaitIdle(IDLE)).isTrue();

        assertThat(listener.sweeps()).as("sweeps ran during the load").isPositive();
        assertThat(minGap.get()).as("no re-check of a device before a full interval, sweeps included")
                .isGreaterThanOrEqualTo(interval.toNanos());
    }

    @Test
    void aFailureIsLoggedWithoutTheExceptionMessage() throws InterruptedException {
        String rowValue = "secret-row-value-hostname-PC-0042";
        when(service.enqueueIfNeeded(TENANT, DEVICE))
                .thenThrow(new CannotAcquireLockException("could not lock row (" + rowValue + ")"));

        listener.onHeartbeatRecorded(heartbeat(DEVICE));

        assertThat(listener.awaitIdle(IDLE)).isTrue();
        assertThat(logs.list).isNotEmpty().allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(rowValue);
            assertThat(event.getThrowableProxy()).as("no stack trace with row values").isNull();
        });
        assertThat(logs.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("CannotAcquireLockException").contains(DEVICE.toString()));
    }
}
