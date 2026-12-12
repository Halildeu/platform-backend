package com.example.endpointadmin.service;

import com.example.endpointadmin.audit.NoOpAuditChainLock;
import com.example.endpointadmin.config.TimeConfig;
import com.example.endpointadmin.model.EndpointDevice;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cross-AI review finding F2 — with the feature switched off, a heartbeat must
 * not open (or wait for) a second connection for the automatic first
 * inventory. Pool of 2, two heartbeats held together just before commit, so
 * each holds one connection when its AFTER_COMMIT phase runs.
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
        "endpoint-admin.commands.auto-initial-inventory.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.minimum-idle=2",
        "spring.datasource.hikari.connection-timeout=800"
})
// Upper bound per test: on the unfixed code a pool-starved heartbeat waits for the
// connection timeout again and again; the test must fail, not crawl for hours.
@Timeout(value = 60, unit = java.util.concurrent.TimeUnit.SECONDS)
class InitialInventoryAutoCollectConnectionPoolTest {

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
    void disabledFeatureMustNotWaitForASecondConnectionPerHeartbeat() throws Exception {
        List<UUID> devices = List.of(AutoCollectPoolProbe.device(deviceRepository).getId(),
                AutoCollectPoolProbe.device(deviceRepository).getId());
        AutoCollectPoolProbe.BeforeCommitBarrier.barrier = new CyclicBarrier(2);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Long> elapsedMs = new ArrayList<>();
        int awaiting;
        int active;
        try (AutoCollectPoolProbe.PoolSampler sampler = new AutoCollectPoolProbe.PoolSampler(dataSource)) {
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
            Thread.sleep(50);
            awaiting = sampler.maxAwaiting();
            active = sampler.maxActive();
        } finally {
            pool.shutdownNow();
        }
        System.out.printf("F2-disabled: heartbeat_ms=%s max_threads_awaiting=%d max_active=%d%n",
                elapsedMs, awaiting, active);

        assertThat(elapsedMs).as("disabled auto collection should not incur the 800ms pool timeout")
                .allSatisfy(ms -> assertThat(ms).isLessThan(700L));
        assertThat(awaiting).as("no heartbeat may wait for a second connection").isZero();
        assertThat(active).as("one connection per heartbeat").isLessThanOrEqualTo(2);
        for (UUID id : devices) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint_heartbeats WHERE device_id = ?",
                    Integer.class, id)).isEqualTo(1);
            assertThat(AutoCollectPoolProbe.collectCount(jdbc, id)).isZero();
        }
    }
}
