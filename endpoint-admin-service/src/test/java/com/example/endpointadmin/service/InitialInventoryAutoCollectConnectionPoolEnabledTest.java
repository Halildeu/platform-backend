package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.NoOpAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.testsupport.IsolatedH2DataJpaTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cross-AI review finding F2 — with the feature switched on, the heartbeat
 * request must not wait for a second connection either: the first inventory
 * is queued by a small bounded worker after the heartbeat has released its
 * connection. Pool of 2 to make any second-connection wait visible.
 */
@IsolatedH2DataJpaTest
@Import({
        TimeConfig.class,
        EndpointHeartbeatService.class,
        InitialInventoryAutoCollectService.class,
        InitialInventoryAutoCollectListener.class,
        EndpointAuditService.class,
        NoOpAuditChainLock.class,
        AutoCollectPoolProbe.BeforeCommitBarrier.class
})
@TestPropertySource(properties = {
        "endpoint-admin.commands.auto-initial-inventory.enabled=true",
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.minimum-idle=2",
        "spring.datasource.hikari.connection-timeout=2000"
})
// Upper bound per test: on the unfixed code a pool-starved heartbeat waits for the
// connection timeout again and again; the test must fail, not crawl for hours.
@Timeout(value = 180, unit = java.util.concurrent.TimeUnit.SECONDS)
class InitialInventoryAutoCollectConnectionPoolEnabledTest {

    @Autowired private EndpointHeartbeatService heartbeatService;
    @Autowired private EndpointDeviceRepository deviceRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;

    @AfterEach
    void clearBarrier() {
        AutoCollectPoolProbe.BeforeCommitBarrier.barrier = null;
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void enabledFeatureMustNotHoldTheHeartbeatWaitingForASecondConnection() throws Exception {
        List<UUID> devices = List.of(AutoCollectPoolProbe.device(deviceRepository).getId(),
                AutoCollectPoolProbe.device(deviceRepository).getId());
        AutoCollectPoolProbe.BeforeCommitBarrier.barrier = new CyclicBarrier(2);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Long> elapsedMs = new ArrayList<>();
        try {
            List<Future<Long>> calls = new ArrayList<>();
            for (UUID id : devices) {
                calls.add(pool.submit(() -> {
                    long start = System.nanoTime();
                    AutoCollectPoolProbe.heartbeat(heartbeatService, id);
                    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                }));
            }
            for (Future<Long> call : calls) {
                elapsedMs.add(call.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        AutoCollectPoolProbe.BeforeCommitBarrier.barrier = null;
        System.out.printf("F2-enabled: heartbeat_ms=%s%n", elapsedMs);

        assertThat(elapsedMs).as("the heartbeat must not wait for the pool on behalf of the auto collect")
                .allSatisfy(ms -> assertThat(ms).isLessThan(700L));
        assertThat(AutoCollectPoolProbe.awaitCollects(jdbc, devices, 1, Duration.ofSeconds(15)))
                .as("each device still gets its first inventory, exactly once").isTrue();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void underLoadEveryDeviceGetsExactlyOneCollectWithoutConnectionTimeouts() throws Exception {
        int deviceCount = 120;
        int rounds = 3;
        int clients = 8;
        List<UUID> devices = new ArrayList<>();
        for (int i = 0; i < deviceCount; i++) {
            devices.add(AutoCollectPoolProbe.device(deviceRepository).getId());
        }

        List<Long> latencies = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger failures = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(clients);
        long drainMs;
        int awaiting;
        int active;
        try (AutoCollectPoolProbe.PoolSampler sampler = new AutoCollectPoolProbe.PoolSampler(dataSource)) {
            long loadStart = System.nanoTime();
            for (int round = 0; round < rounds; round++) {
                List<Future<?>> calls = new ArrayList<>();
                for (UUID id : devices) {
                    calls.add(pool.submit(() -> {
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
            }
            boolean converged = AutoCollectPoolProbe.awaitCollects(jdbc, devices, 1, Duration.ofSeconds(60));
            drainMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - loadStart);
            awaiting = sampler.maxAwaiting();
            active = sampler.maxActive();
            assertThat(converged).as("every device ends up with exactly one first-inventory collect").isTrue();
        } finally {
            pool.shutdownNow();
        }
        System.out.printf("F2-load: devices=%d rounds=%d clients=%d heartbeats=%d failures=%d "
                        + "p50_ms=%d p95_ms=%d max_ms=%d max_threads_awaiting=%d max_active=%d "
                        + "time_to_all_collected_ms=%d%n",
                deviceCount, rounds, clients, latencies.size(), failures.get(),
                AutoCollectPoolProbe.percentile(latencies, 0.50), AutoCollectPoolProbe.percentile(latencies, 0.95),
                Collections.max(latencies), awaiting, active, drainMs);

        assertThat(failures.get()).as("no heartbeat fails (e.g. pool timeout)").isZero();
        assertThat(AutoCollectPoolProbe.percentile(latencies, 0.95)).isLessThan(500L);
        for (UUID id : devices) {
            assertThat(AutoCollectPoolProbe.collectCount(jdbc, id)).isEqualTo(1);
        }
    }
}
