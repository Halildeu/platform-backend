package com.example.endpointadmin.repository;

import com.example.endpointadmin.model.DeviceStatus;
import com.example.endpointadmin.model.EndpointDevice;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Endpoint device repository.
 *
 * <p>Faz 21.1 PR2b-iv.b1 — device-by-id ownership gate migrated from
 * derived {@code findByTenantIdAndId} to explicit {@code @Query} with
 * the canonical effective-org filter (Codex 019e8d1d B-B sub-slice
 * AGREE; P1 parenthesized OR pattern). Accepts both canonical rows
 * (post-PR2b-ii: {@code org_id = tenant_id}) and legacy rows
 * ({@code org_id IS NULL AND tenant_id = :orgId}, defensive — V29
 * trigger normally back-fills but the OR branch guarantees correctness
 * independent of the trigger).
 *
 * <p>The {@code orgId} parameter is the caller's canonical tenant scope
 * (= legacy {@code tenantId}); V30 CHECK guarantees a written row's
 * {@code org_id} matches its {@code tenant_id} when both are populated.
 *
 * <p>b1 (id), b2 (hostname + fingerprint), b3 (hostnameAsc listing), and
 * b4 (statusIn) implemented in PR2b-iv.b1 (#397), PR2b-iv.b2 (#398),
 * PR2b-iv.b3 (#400), and PR2b-iv.b4 — closing the EndpointDeviceRepository
 * effective-org migration arc for the V29-eligible methods.
 */
public interface EndpointDeviceRepository extends JpaRepository<EndpointDevice, UUID> {

    /**
     * Canonical PR2b-iv.b1 read — effective-org device-by-id ownership
     * gate. Accepts both canonical (org_id = tenant_id) and legacy
     * (org_id IS NULL AND tenant_id = :orgId) rows via parenthesized OR.
     * Replaces the pre-PR2b-iv {@code findByTenantIdAndId} derived
     * method. Empty Optional → admin action 404 (no existence leak).
     */
    @Query("""
            select d
            from EndpointDevice d
            where (d.orgId = :orgId or (d.orgId is null and d.tenantId = :orgId))
              and d.id = :id
            """)
    Optional<EndpointDevice> findVisibleToOrgAndId(
            @Param("orgId") UUID orgId, @Param("id") UUID id);

    /**
     * Row-locking variant of {@link #findVisibleToOrgAndId} — acquires a
     * {@code PESSIMISTIC_WRITE} lock on the device row so a lifecycle
     * transition (decommission/reactivate) + its cascade run serialized
     * against concurrent operator races (Codex 019ea789: do not rely on
     * optimistic-lock exceptions for normal operator concurrency). MUST be
     * called inside a transaction.
     */
    /**
     * gitops#2802 F1 — row-locking read for the heartbeat: the device row is read and
     * written under one {@code PESSIMISTIC_WRITE} lock, so a concurrent poll,
     * reconcile or heartbeat waits instead of being overwritten or failing on the
     * version check. MUST be called inside a transaction.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from EndpointDevice d where d.id = :id")
    Optional<EndpointDevice> findByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select d
            from EndpointDevice d
            where (d.orgId = :orgId or (d.orgId is null and d.tenantId = :orgId))
              and d.id = :id
            """)
    Optional<EndpointDevice> findVisibleToOrgAndIdForUpdate(
            @Param("orgId") UUID orgId, @Param("id") UUID id);

    /**
     * Canonical PR2b-iv.b2 read — effective-org device-by-hostname
     * adoption/discovery resolver (Codex 019e8d1d B-B sub-slice b2 AGREE).
     * Used by enrollment/auto-enroll flow as the hostname-fallback half
     * of the fingerprint-first/hostname-fallback adoption order.
     * Replaces the pre-PR2b-iv {@code findByTenantIdAndHostname} derived
     * method.
     */
    @Query("""
            select d
            from EndpointDevice d
            where (d.orgId = :orgId or (d.orgId is null and d.tenantId = :orgId))
              and d.hostname = :hostname
            """)
    Optional<EndpointDevice> findVisibleToOrgAndHostname(
            @Param("orgId") UUID orgId, @Param("hostname") String hostname);

    /**
     * Canonical PR2b-iv.b2 read — effective-org device-by-machine
     * fingerprint adoption/discovery resolver (Codex 019e8d1d B-B
     * sub-slice b2 AGREE). Used by enrollment/auto-enroll flow as the
     * fingerprint-first half of the fingerprint-first/hostname-fallback
     * adoption order. Replaces the pre-PR2b-iv
     * {@code findByTenantIdAndMachineFingerprint} derived method.
     */
    @Query("""
            select d
            from EndpointDevice d
            where (d.orgId = :orgId or (d.orgId is null and d.tenantId = :orgId))
              and d.machineFingerprint = :machineFingerprint
            """)
    Optional<EndpointDevice> findVisibleToOrgAndMachineFingerprint(
            @Param("orgId") UUID orgId, @Param("machineFingerprint") String machineFingerprint);

    /**
     * Canonical PR2b-iv.b3 read — effective-org device listing sorted by
     * hostname ascending (Codex 019e8d1d B-B sub-slice b3 AGREE; P1
     * parenthesized OR pattern). Used by the admin device list endpoint.
     * Replaces the pre-PR2b-iv {@code findByTenantIdOrderByHostnameAsc}
     * derived method.
     */
    @Query("""
            select d
            from EndpointDevice d
            where (d.orgId = :orgId or (d.orgId is null and d.tenantId = :orgId))
            order by d.hostname asc
            """)
    List<EndpointDevice> findVisibleToOrgOrderByHostnameAsc(@Param("orgId") UUID orgId);

    /**
     * Canonical PR2b-iv.b4 read — effective-org device listing filtered by
     * status set (Codex 019e8d1d B-B sub-slice b4 AGREE; P1 parenthesized
     * OR pattern + IN clause). Currently used by repository-domain tests;
     * the derived {@code findByTenantIdAndStatusIn} had no production
     * service callsite but the repository API contract is preserved
     * (test migration absorbed here rather than dropping the method).
     */
    @Query("""
            select d
            from EndpointDevice d
            where (d.orgId = :orgId or (d.orgId is null and d.tenantId = :orgId))
              and d.status in :statuses
            """)
    List<EndpointDevice> findVisibleToOrgAndStatusIn(
            @Param("orgId") UUID orgId, @Param("statuses") Collection<DeviceStatus> statuses);

    /**
     * BE-014 — devices the staleness reconciler would demote, oldest first. Read without
     * a lock; each one is then demoted by {@link #demoteStaleDevice}, which re-checks the
     * same condition, so a device refreshed in between is simply left alone.
     */
    @Query("""
            select d.id as id, d.tenantId as tenantId, d.lastSeenAt as lastSeenAt
              from EndpointDevice d
             where d.status = :fromStatus
               and d.lastSeenAt is not null
               and d.lastSeenAt < :threshold
             order by d.lastSeenAt asc, d.id asc
            """)
    List<StaleDeviceCandidate> findStaleDeviceCandidates(@Param("fromStatus") DeviceStatus fromStatus,
                                                         @Param("threshold") Instant threshold);

    /** Identity and last heartbeat of a device the reconciler may demote. */
    interface StaleDeviceCandidate {
        UUID getId();

        UUID getTenantId();

        Instant getLastSeenAt();
    }

    /**
     * BE-014 — the per-device form of {@link #demoteStaleDevices}: the same conditions and
     * the same {@code version} bump (gitops#2802 F1), for one device. Returns 1 only when
     * this statement made the transition, so the caller can audit exactly the real
     * transitions; a poll or heartbeat that refreshed the row first makes it return 0.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update EndpointDevice d
               set d.status = :toStatus,
                   d.version = d.version + 1
             where d.id = :deviceId
               and d.status = :fromStatus
               and d.lastSeenAt is not null
               and d.lastSeenAt < :threshold
            """)
    int demoteStaleDevice(@Param("deviceId") UUID deviceId,
                          @Param("fromStatus") DeviceStatus fromStatus,
                          @Param("toStatus") DeviceStatus toStatus,
                          @Param("threshold") Instant threshold);

    /**
     * Faz 22.6 #2290 — device-staleness reconciler bulk transition. System-scoped
     * (cross-tenant; the reconciler is a background job, not an org-scoped read):
     * a device whose heartbeat lane silently breaks — or that is genuinely offline —
     * otherwise stays {@code ONLINE} forever (only {@code last_seen_at} freezes), so
     * the fleet dashboard shows a false-ONLINE. This demotes rows whose
     * {@code lastSeenAt} is older than {@code threshold} from {@code fromStatus} to
     * {@code toStatus}. The reconciler calls it twice — {@code STALE -> OFFLINE}
     * (longer TTL) then {@code ONLINE -> STALE} (freshness TTL) — so a freshly-stale
     * device dwells in {@code STALE} for at least one cycle before {@code OFFLINE}.
     *
     * <p>Terminal / pre-lifecycle states ({@code DECOMMISSIONED},
     * {@code PENDING_ENROLLMENT}) are never matched: the {@code fromStatus} filter
     * only ever passes {@code ONLINE} or {@code STALE}. A returning heartbeat sets
     * the device back to {@code ONLINE} ({@code EndpointHeartbeatService}), so this is
     * a one-way demotion that self-heals on the next heartbeat.
     *
     * <p>gitops#2802 F1: the bulk update bumps {@code version} like a JPA save would, so an
     * entity loaded before the demotion cannot write its stale status back — its
     * save fails with an optimistic-lock conflict instead.
     */
    @Modifying(clearAutomatically = true)
    @Query("""
            update EndpointDevice d
               set d.status = :toStatus,
                   d.version = d.version + 1
             where d.status = :fromStatus
               and d.lastSeenAt is not null
               and d.lastSeenAt < :threshold
            """)
    int demoteStaleDevices(@Param("fromStatus") DeviceStatus fromStatus,
                           @Param("toStatus") DeviceStatus toStatus,
                           @Param("threshold") Instant threshold);

    /**
     * platform-k8s-gitops#2802 — liveness from an authenticated command poll. A
     * machine-cert agent polls commands but does not POST a heartbeat, so without
     * this its {@code lastSeenAt} froze, {@link #demoteStaleDevices} demoted it and
     * the claim path (ONLINE only) stopped serving it. One atomic conditional row
     * update that bumps {@code version} (gitops#2802 F1: an entity loaded before the poll
     * cannot silently write its stale status/lastSeen back):
     * <ul>
     *   <li>only {@code ONLINE}/{@code STALE}/{@code OFFLINE} rows — a
     *       {@code DECOMMISSIONED} or {@code PENDING_ENROLLMENT} device is never
     *       touched, even if it changed state after authentication;</li>
     *   <li>an {@code ONLINE} device whose {@code lastSeenAt} is newer than
     *       {@code refreshBefore} is left alone (no write per poll); at exactly
     *       {@code refreshBefore} it is refreshed (gitops#2802 F2: inclusive boundary);</li>
     *   <li>{@code lastSeenAt} never moves backwards.</li>
     * </ul>
     * A demoted ({@code STALE}/{@code OFFLINE}) device returns to {@code ONLINE},
     * exactly as a returning heartbeat self-heals it. Returns rows updated (0 or 1).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update EndpointDevice d
               set d.lastSeenAt = :now,
                   d.status = :online,
                   d.version = d.version + 1
             where d.id = :deviceId
               and d.status in :live
               and (d.lastSeenAt is null or d.lastSeenAt < :now)
               and (d.status <> :online or d.lastSeenAt is null or d.lastSeenAt <= :refreshBefore)
            """)
    int refreshLivenessFromPoll(@Param("deviceId") UUID deviceId,
                                @Param("now") Instant now,
                                @Param("refreshBefore") Instant refreshBefore,
                                @Param("online") DeviceStatus online,
                                @Param("live") Collection<DeviceStatus> live);
}
