package com.example.endpointadmin.service;

import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointHeartbeatRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** ADR rev 4 — with the feature OR the sweeper switched off, the sweeper never touches the database. */
class InitialInventorySweeperFlagsTest {

    @ParameterizedTest
    @CsvSource({"false,true", "true,false", "false,false"})
    void switchedOffMeansNoTransactionNoConnectionNoCommand(boolean featureEnabled, boolean sweeperEnabled) {
        InitialInventoryAutoCollectService service = mock(InitialInventoryAutoCollectService.class);
        when(service.isEnabled()).thenReturn(featureEnabled);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        EndpointDeviceRepository devices = mock(EndpointDeviceRepository.class);
        EndpointHeartbeatRepository heartbeats = mock(EndpointHeartbeatRepository.class);

        InitialInventorySweeper sweeper = new InitialInventorySweeper(service, devices, heartbeats, tm, jdbc,
                new ObjectMapper(), Clock.systemUTC(), sweeperEnabled, Duration.ofSeconds(15), Duration.ofSeconds(60),
                1000, 100, Duration.ofSeconds(20), Duration.ofSeconds(120), Duration.ofSeconds(10),
                Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(2), Duration.ofSeconds(30),
                Duration.ofMinutes(5), "public", 30_000L);
        sweeper.start();
        InitialInventorySweepRound.Outcome outcome = sweeper.runOnce();
        sweeper.stop();

        assertThat(sweeper.isRunning()).isFalse();
        assertThat(outcome.kind()).isEqualTo(InitialInventorySweepRound.Kind.SKIPPED);
        verifyNoInteractions(jdbc, tm, devices, heartbeats);
    }
}
