package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.NoOpAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.testsupport.IsolatedH2DataJpaTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cross-AI review finding F2 — a full worker queue must drop the trigger, not
 * push the work onto the heartbeat thread, and devices that were dropped must
 * not be starved: later heartbeats bring every device in eventually.
 * Deliberately tiny worker (1 thread, queue of 2).
 */
@IsolatedH2DataJpaTest
@Import({
        TimeConfig.class,
        EndpointHeartbeatService.class,
        InitialInventoryAutoCollectService.class,
        InitialInventoryAutoCollectListener.class,
        EndpointAuditService.class,
        NoOpAuditChainLock.class
})
@TestPropertySource(properties = {
        "endpoint-admin.commands.auto-initial-inventory.enabled=true",
        "endpoint-admin.commands.auto-initial-inventory.worker-threads=1",
        "endpoint-admin.commands.auto-initial-inventory.queue-capacity=2",
        "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.connection-timeout=2000"
})
// Upper bound per test: on the unfixed code a pool-starved heartbeat waits for the
// connection timeout again and again; the test must fail, not crawl for hours.
@Timeout(value = 180, unit = java.util.concurrent.TimeUnit.SECONDS)
class InitialInventoryAutoCollectQueueSaturationTest {

    @Autowired private EndpointHeartbeatService heartbeatService;
    @Autowired private EndpointDeviceRepository deviceRepository;
    @Autowired private JdbcTemplate jdbc;

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aSaturatedQueueDropsTriggersWithoutStallingHeartbeatsAndEveryDeviceIsReachedLater() throws Exception {
        int deviceCount = 40;
        List<UUID> devices = new ArrayList<>();
        for (int i = 0; i < deviceCount; i++) {
            devices.add(AutoCollectPoolProbe.device(deviceRepository).getId());
        }

        List<Long> latencies = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger failures = new AtomicInteger();
        ExecutorService clients = Executors.newFixedThreadPool(8);
        int afterFirstRound = -1;
        int rounds = 0;
        try {
            while (rounds < 30) {
                rounds++;
                List<Future<?>> calls = new ArrayList<>();
                for (UUID id : devices) {
                    calls.add(clients.submit(() -> {
                        long start = System.nanoTime();
                        try {
                            AutoCollectPoolProbe.heartbeat(heartbeatService, id);
                        } catch (RuntimeException ex) {
                            failures.incrementAndGet();
                        }
                        latencies.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                    }));
                }
                for (Future<?> call : calls) {
                    call.get(60, TimeUnit.SECONDS);
                }
                Thread.sleep(200);
                int reached = 0;
                for (UUID id : devices) {
                    if (AutoCollectPoolProbe.collectCount(jdbc, id) >= 1) {
                        reached++;
                    }
                }
                if (afterFirstRound < 0) {
                    afterFirstRound = reached;
                }
                if (reached == deviceCount) {
                    break;
                }
            }
        } finally {
            clients.shutdownNow();
        }
        System.out.printf("F2-saturation: devices=%d reached_after_round1=%d rounds_to_all=%d heartbeats=%d "
                        + "failures=%d p95_ms=%d max_ms=%d%n",
                deviceCount, afterFirstRound, rounds, latencies.size(), failures.get(),
                AutoCollectPoolProbe.percentile(latencies, 0.95), Collections.max(latencies));

        assertThat(failures.get()).isZero();
        assertThat(afterFirstRound).as("the tiny queue really dropped triggers in the first round")
                .isLessThan(deviceCount);
        assertThat(AutoCollectPoolProbe.percentile(latencies, 0.95))
                .as("heartbeats are not slowed down by running the work themselves").isLessThan(500L);
        for (UUID id : devices) {
            assertThat(AutoCollectPoolProbe.collectCount(jdbc, id)).as("never starved, never duplicated")
                    .isEqualTo(1);
        }
    }
}
