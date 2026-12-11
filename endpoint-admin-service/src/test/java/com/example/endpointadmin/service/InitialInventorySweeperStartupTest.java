package com.example.endpointadmin.service;

import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointHeartbeatRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Codex 5th review N1: a transient database error during start-up must not switch the
 * sweeper off for the life of the process.
 */
class InitialInventorySweeperStartupTest {

    private static boolean claimAttempted(JdbcTemplate jdbc) {
        return mockingDetails(jdbc).getInvocations().stream()
                .anyMatch(i -> i.getMethod().getName().equals("query")
                        && i.getArguments().length > 0
                        && i.getArguments()[0] instanceof String sql
                        && sql.contains("SET lease_token"));
    }

    private static InitialInventorySweeper sweeper(JdbcTemplate jdbc) {
        return sweeper(jdbc, Duration.ofMillis(50), Duration.ofSeconds(120), System::nanoTime);
    }

    private static InitialInventorySweeper sweeper(JdbcTemplate jdbc, Duration tick, Duration lease,
                                                   LongSupplier nanoTime) {
        InitialInventoryAutoCollectService service = mock(InitialInventoryAutoCollectService.class);
        when(service.isEnabled()).thenReturn(true);
        return new InitialInventorySweeper(service, mock(EndpointDeviceRepository.class),
                mock(EndpointHeartbeatRepository.class), mock(PlatformTransactionManager.class), jdbc,
                new ObjectMapper(), Clock.systemUTC(), true, tick, Duration.ofSeconds(60),
                1000, 100, Duration.ofSeconds(20), lease, Duration.ofSeconds(10),
                Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(2), Duration.ofSeconds(30),
                Duration.ofMinutes(5), "public", 30_000L, nanoTime);
    }

    private static long probes(JdbcTemplate jdbc) {
        return mockingDetails(jdbc).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("queryForObject")).count();
    }

    private static long sweeperThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().equals("auto-initial-inventory-sweeper")).count();
    }

    @Test
    void aMissingTableIsReportedAsMisconfiguredNotRetriedHot_andHealsOnceV84IsApplied() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), ArgumentMatchers.<Object>any()))
                .thenThrow(new BadSqlGrammarException("probe", "select",
                        new SQLException("relation does not exist", "42P01")))
                .thenReturn(1);
        AtomicLong now = new AtomicLong();
        InitialInventorySweeper sweeper = sweeper(jdbc, Duration.ofSeconds(15), Duration.ofSeconds(120), now::get);
        sweeper.tickSafely();
        assertThat(sweeper.state()).isEqualTo(InitialInventorySweeper.State.MISCONFIGURED);
        for (int i = 0; i < 39; i++) {   // ~9.75 min of ticks: no further probe, no round
            now.addAndGet(Duration.ofSeconds(15).toNanos());
            sweeper.tickSafely();
        }
        assertThat(probes(jdbc)).isEqualTo(1);
        assertThat(claimAttempted(jdbc)).isFalse();
        now.addAndGet(Duration.ofSeconds(30).toNanos());   // past the 10 min re-check
        sweeper.tickSafely();
        assertThat(sweeper.state()).isEqualTo(InitialInventorySweeper.State.READY);
        assertThat(claimAttempted(jdbc)).isTrue();
    }

    @Test
    void aMissingCheckpointRowIsMisconfigured() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), ArgumentMatchers.<Object>any())).thenReturn(0);
        InitialInventorySweeper sweeper = sweeper(jdbc, Duration.ofSeconds(15), Duration.ofSeconds(120), () -> 0L);
        sweeper.tickSafely();
        assertThat(sweeper.state()).isEqualTo(InitialInventorySweeper.State.MISCONFIGURED);
        assertThat(claimAttempted(jdbc)).isFalse();
    }

    @Test
    void aTransientOutageIsRetriedWithABoundedBackOff() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), ArgumentMatchers.<Object>any()))
                .thenThrow(new CannotGetJdbcConnectionException("down"));
        AtomicLong now = new AtomicLong();
        InitialInventorySweeper sweeper = sweeper(jdbc, Duration.ofSeconds(1), Duration.ofSeconds(120), now::get);
        for (int i = 0; i < 1_200; i++) {   // 20 minutes of 1 s ticks
            sweeper.tickSafely();
            now.addAndGet(Duration.ofSeconds(1).toNanos());
        }
        // delays 1, 2, 4 ... 256 s, then capped at 5 min: about 12 probes, not 1,200
        assertThat(probes(jdbc)).isBetween(10L, 15L);
        assertThat(sweeper.state()).isEqualTo(InitialInventorySweeper.State.WAITING_TRANSIENT);
        assertThat(claimAttempted(jdbc)).isFalse();
    }

    @Test
    void aLeaseShorterThanTheContractNeverTouchesTheDatabase() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        InitialInventorySweeper sweeper = sweeper(jdbc, Duration.ofSeconds(15), Duration.ofSeconds(60), () -> 0L);
        sweeper.tickSafely();
        assertThat(sweeper.state()).isEqualTo(InitialInventorySweeper.State.MISCONFIGURED);
        assertThat(sweeper.runOnce().kind()).isEqualTo(InitialInventorySweepRound.Kind.SKIPPED);
        verifyNoInteractions(jdbc);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void startIsIdempotentAndStopEndsTheOnlyScheduler() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), ArgumentMatchers.<Object>any())).thenReturn(1);
        InitialInventorySweeper sweeper = sweeper(jdbc);
        long before = sweeperThreads();
        try {
            sweeper.start();
            sweeper.start();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!claimAttempted(jdbc) && System.nanoTime() < until) {
                Thread.sleep(20);
            }
            assertThat(sweeperThreads() - before).as("exactly one scheduler thread").isEqualTo(1);
        } finally {
            sweeper.stop();
        }
        assertThat(sweeper.isRunning()).isFalse();
        assertThat(sweeper.state()).isEqualTo(InitialInventorySweeper.State.OFF);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (sweeperThreads() > before && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertThat(sweeperThreads()).isEqualTo(before);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aTransientErrorAtStartIsRetriedAndTheSweeperRunsOnceTheDatabaseIsBack() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), ArgumentMatchers.<Object>any()))
                .thenThrow(new CannotGetJdbcConnectionException("pool exhausted"))
                .thenReturn(1);
        InitialInventorySweeper sweeper = sweeper(jdbc);
        try {
            sweeper.start();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!claimAttempted(jdbc) && System.nanoTime() < until) {
                Thread.sleep(20);
            }
            assertThat(claimAttempted(jdbc)).as("sweeper recovered without an application restart").isTrue();
            assertThat(sweeper.isRunning()).isTrue();
        } finally {
            sweeper.stop();
        }
    }
}
