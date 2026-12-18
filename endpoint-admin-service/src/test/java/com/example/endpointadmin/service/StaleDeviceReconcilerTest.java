package com.example.endpointadmin.service;

import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StaleDeviceReconcilerTest {

    private static final Instant NOW = Instant.parse("2026-07-11T20:00:00Z");
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final EndpointDeviceRepository repo = mock(EndpointDeviceRepository.class);

    private StaleDeviceReconciler reconciler(Duration stale, Duration offline) {
        return new StaleDeviceReconciler(repo, clock, stale, offline);
    }

    private static EndpointDeviceRepository.StaleDeviceCandidate candidate() {
        UUID id = UUID.randomUUID();
        UUID tenant = UUID.randomUUID();
        return new EndpointDeviceRepository.StaleDeviceCandidate() {
            public UUID getId() { return id; }
            public UUID getTenantId() { return tenant; }
            public Instant getLastSeenAt() { return NOW.minus(Duration.ofHours(1)); }
        };
    }

    @Test
    void demotesOfflineBeforeStale_withCorrectThresholds() {
        Instant offlineThreshold = NOW.minus(Duration.ofMinutes(30));
        Instant staleThreshold = NOW.minus(Duration.ofMinutes(5));
        when(repo.findStaleDeviceCandidates(eq(DeviceStatus.STALE), eq(offlineThreshold)))
                .thenReturn(List.of(candidate(), candidate()));
        when(repo.findStaleDeviceCandidates(eq(DeviceStatus.ONLINE), eq(staleThreshold)))
                .thenReturn(List.of(candidate(), candidate(), candidate()));
        when(repo.demoteStaleDevice(any(), any(), any(), any())).thenReturn(1);

        StaleDeviceReconciler.ReconcileResult result =
                reconciler(Duration.ofMinutes(5), Duration.ofMinutes(30)).reconcile();

        assertThat(result.markedStale()).isEqualTo(3);
        assertThat(result.markedOffline()).isEqualTo(2);

        // STALE->OFFLINE must run before ONLINE->STALE so a freshly-stale device
        // dwells in STALE for at least one cycle before OFFLINE.
        InOrder order = inOrder(repo);
        order.verify(repo).findStaleDeviceCandidates(eq(DeviceStatus.STALE), eq(offlineThreshold));
        order.verify(repo, times(2)).demoteStaleDevice(any(), eq(DeviceStatus.STALE), eq(DeviceStatus.OFFLINE), eq(offlineThreshold));
        order.verify(repo).findStaleDeviceCandidates(eq(DeviceStatus.ONLINE), eq(staleThreshold));
        order.verify(repo, times(3)).demoteStaleDevice(any(), eq(DeviceStatus.ONLINE), eq(DeviceStatus.STALE), eq(staleThreshold));
    }

    @Test
    void aDeviceRefreshedInBetweenIsNotCounted() {
        // the per-device update re-checks the condition; 0 rows = a poll/heartbeat won, no transition
        when(repo.findStaleDeviceCandidates(eq(DeviceStatus.ONLINE), any())).thenReturn(List.of(candidate(), candidate()));
        when(repo.findStaleDeviceCandidates(eq(DeviceStatus.STALE), any())).thenReturn(List.of());
        when(repo.demoteStaleDevice(any(), any(), any(), any())).thenReturn(1, 0);
        StaleDeviceReconciler.ReconcileResult result =
                reconciler(Duration.ofMinutes(5), Duration.ofMinutes(30)).reconcile();
        assertThat(result.markedStale()).isEqualTo(1);
    }

    @Test
    void nothingStale_isNoOp() {
        when(repo.findStaleDeviceCandidates(any(), any())).thenReturn(List.of());
        StaleDeviceReconciler.ReconcileResult result =
                reconciler(Duration.ofMinutes(5), Duration.ofMinutes(30)).reconcile();
        assertThat(result.markedStale()).isZero();
        assertThat(result.markedOffline()).isZero();
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.never()).demoteStaleDevice(any(), any(), any(), any());
    }

    @Test
    void nonPositiveStaleTtl_fallsBackToDefault_notDemotingLiveDevices() {
        // A zero/negative stale TTL would demote live devices (threshold == now).
        // Fail-safe pins it to the 5m default -> threshold is now-5m.
        reconciler(Duration.ZERO, Duration.ofMinutes(30)).reconcile();
        org.mockito.Mockito.verify(repo).findStaleDeviceCandidates(eq(DeviceStatus.ONLINE), eq(NOW.minus(Duration.ofMinutes(5))));
    }

    @Test
    void offlineTtlBelowStaleTtl_isClampedUpToStaleTtl() {
        // offline must never fire before stale; an inverted config is clamped so
        // offline threshold >= stale threshold (here both become now-10m).
        reconciler(Duration.ofMinutes(10), Duration.ofMinutes(2)).reconcile();
        org.mockito.Mockito.verify(repo).findStaleDeviceCandidates(eq(DeviceStatus.STALE), eq(NOW.minus(Duration.ofMinutes(10))));
        org.mockito.Mockito.verify(repo).findStaleDeviceCandidates(eq(DeviceStatus.ONLINE), eq(NOW.minus(Duration.ofMinutes(10))));
    }

    @Test
    void nullTtls_useDefaults() {
        reconciler(null, null).reconcile();
        org.mockito.Mockito.verify(repo).findStaleDeviceCandidates(eq(DeviceStatus.STALE), eq(NOW.minus(Duration.ofMinutes(30))));
        org.mockito.Mockito.verify(repo).findStaleDeviceCandidates(eq(DeviceStatus.ONLINE), eq(NOW.minus(Duration.ofMinutes(5))));
    }
}
