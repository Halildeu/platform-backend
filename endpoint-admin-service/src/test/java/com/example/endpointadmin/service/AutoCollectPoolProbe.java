package com.example.endpointadmin.service;

import com.example.endpointadmin.dto.v1.agent.AgentHeartbeatRequest;
import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointDevice;
import com.example.endpointadmin.model.OsType;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.security.DeviceCredentialResult;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test support for the Cross-AI review finding F2 (connection pool): drives
 * real committed heartbeats and samples the Hikari pool while they run, so a
 * test can assert on latency, connection waits, active connections and
 * timeouts together rather than on a single duration.
 */
final class AutoCollectPoolProbe {

    static final List<String> COLLECT_CAPABLE = List.of("COLLECT_INVENTORY", "LIST_LOCAL_USERS");

    private AutoCollectPoolProbe() {
    }

    /** Holds every heartbeat transaction just before commit until all parties arrive (null = no barrier). */
    @TestConfiguration
    static class BeforeCommitBarrier {
        static volatile CyclicBarrier barrier;

        @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
        public void hold(DeviceHeartbeatRecordedEvent event) throws Exception {
            CyclicBarrier current = barrier;
            if (current != null) {
                current.await(5, TimeUnit.SECONDS);
            }
        }
    }

    /** Samples the pool every millisecond until stopped. */
    static final class PoolSampler implements AutoCloseable {
        private final HikariPoolMXBean pool;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final AtomicInteger maxAwaiting = new AtomicInteger();
        private final AtomicInteger maxActive = new AtomicInteger();
        private final Thread thread;

        PoolSampler(DataSource dataSource) throws java.sql.SQLException {
            this.pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
            this.thread = new Thread(() -> {
                while (running.get()) {
                    maxAwaiting.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
                    maxActive.accumulateAndGet(pool.getActiveConnections(), Math::max);
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException ex) {
                        return;
                    }
                }
            }, "pool-sampler");
            thread.setDaemon(true);
            thread.start();
        }

        int maxAwaiting() {
            return maxAwaiting.get();
        }

        int maxActive() {
            return maxActive.get();
        }

        @Override
        public void close() throws InterruptedException {
            running.set(false);
            thread.join(1000);
        }
    }

    static EndpointDevice device(EndpointDeviceRepository repository) {
        EndpointDevice device = new EndpointDevice();
        device.setTenantId(UUID.randomUUID());
        device.setHostname("PC-" + UUID.randomUUID());
        device.setOsType(OsType.WINDOWS);
        device.setOsVersion("Windows 11");
        device.setAgentVersion("0.3.31");
        device.setMachineFingerprint("fp-" + UUID.randomUUID());
        device.setStatus(DeviceStatus.ONLINE);
        return repository.saveAndFlush(device);
    }

    static void heartbeat(EndpointHeartbeatService heartbeatService, UUID deviceId) {
        heartbeatService.recordHeartbeat(
                new DeviceCredentialResult(deviceId.toString(), UUID.randomUUID().toString(), Instant.now()),
                new AgentHeartbeatRequest("install-1206", "PC-1206", OsType.WINDOWS, null, "amd64",
                        "v0.3.31", null, "Windows 11 Pro", "ONLINE", COLLECT_CAPABLE, Instant.now(),
                        Map.of(), List.of(), Map.of()),
                "10.0.0.5",
                "hmac");
    }

    static int collectCount(JdbcTemplate jdbc, UUID deviceId) {
        return jdbc.queryForObject("SELECT count(*) FROM endpoint_commands WHERE device_id = ? "
                + "AND command_type = 'COLLECT_INVENTORY'", Integer.class, deviceId);
    }

    /** Polls until every device has exactly {@code expected} collects or the timeout passes. */
    static boolean awaitCollects(JdbcTemplate jdbc, List<UUID> deviceIds, int expected, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            boolean all = true;
            for (UUID id : deviceIds) {
                if (collectCount(jdbc, id) != expected) {
                    all = false;
                    break;
                }
            }
            if (all) {
                return true;
            }
            Thread.sleep(25);
        }
        return false;
    }

    static long percentile(List<Long> values, double p) {
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int index = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }
}
