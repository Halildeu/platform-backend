package com.example.commonauth.openfga;

import dev.openfga.sdk.api.client.OpenFgaClient;
import dev.openfga.sdk.api.client.model.ClientCheckRequest;
import dev.openfga.sdk.api.client.model.ClientExpandRequest;
import dev.openfga.sdk.api.client.model.ClientListObjectsRequest;
import dev.openfga.sdk.api.client.model.ClientListUsersRequest;
import dev.openfga.sdk.api.model.FgaObject;
import dev.openfga.sdk.api.model.UserTypeFilter;
import dev.openfga.sdk.api.client.model.ClientReadRequest;
import dev.openfga.sdk.api.client.model.ClientWriteRequest;
import dev.openfga.sdk.api.configuration.ClientReadOptions;
import dev.openfga.sdk.api.client.model.ClientBatchCheckItem;
import dev.openfga.sdk.api.client.model.ClientBatchCheckRequest;
import dev.openfga.sdk.api.client.model.ClientBatchCheckResponse;
import dev.openfga.sdk.api.client.model.ClientBatchCheckSingleResponse;
import dev.openfga.sdk.api.client.model.ClientTupleKey;
import dev.openfga.sdk.api.client.model.ClientTupleKeyWithoutCondition;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Wrapper around OpenFGA Java SDK.
 * When disabled (dev/permitAll mode), all checks return true and
 * listObjects returns the configured dev scope IDs.
 */
public class OpenFgaAuthzService {

    private static final Logger log = LoggerFactory.getLogger(OpenFgaAuthzService.class);

    private final OpenFgaClient client;
    private final OpenFgaProperties properties;
    private final boolean enabled;

    // SK-2: Check result cache — reduces OpenFGA API calls for repeated checks
    private final com.github.benmanes.caffeine.cache.Cache<String, Boolean> checkCache;

    // C1: Circuit breaker — prevents cascade when OpenFGA is down
    private final OpenFgaCircuitBreaker circuitBreaker;

    // B3 (Rev 19): Authz decision counters — deny rate metric
    private final Counter allowCounter;
    private final Counter denyCounter;

    /**
     * Board #2543 — exact count of pre-ADR-0008 (bare numeric) scope object ids still being read.
     * This is the authoritative migration signal; the aggregated WARN beside it is only a human
     * sample. Alert on {@code > 0} after the #2542 backfill to catch a writer that regressed, and
     * use "sustained zero" as the entry condition for retiring the codec's legacy decode branch.
     */
    private final Counter legacyObjectIdCounter;

    public OpenFgaAuthzService(OpenFgaClient client, OpenFgaProperties properties) {
        this(client, properties, null);
    }

    public OpenFgaAuthzService(OpenFgaClient client, OpenFgaProperties properties,
                               MeterRegistry meterRegistry) {
        this.client = client;
        this.properties = properties;
        this.enabled = properties.isEnabled() && client != null;
        int cacheTtlSeconds = properties.getCheckCacheTtlSeconds() > 0
                ? properties.getCheckCacheTtlSeconds() : 10;
        this.checkCache = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                .expireAfterWrite(java.time.Duration.ofSeconds(cacheTtlSeconds))
                .maximumSize(1000)
                .build();
        this.circuitBreaker = new OpenFgaCircuitBreaker(); // 5 failures -> 30s open

        // B3 (Rev 19): Decision counters for deny rate metric
        if (meterRegistry != null) {
            this.allowCounter = Counter.builder("authz_decisions_total")
                    .tag("allowed", "true")
                    .description("Total authz decisions (allowed)")
                    .register(meterRegistry);
            this.denyCounter = Counter.builder("authz_decisions_total")
                    .tag("allowed", "false")
                    .description("Total authz decisions (denied)")
                    .register(meterRegistry);
            // B4 (Rev 19): Circuit breaker state gauge
            io.micrometer.core.instrument.Gauge.builder("openfga_circuit_breaker_state",
                    circuitBreaker, cb -> cb.getState().ordinal())
                    .description("OpenFGA circuit breaker state: 0=CLOSED, 1=OPEN, 2=HALF_OPEN")
                    .register(meterRegistry);
            // #2543: legacy (pre-ADR-0008) object-id reads — migration progress signal.
            this.legacyObjectIdCounter = Counter.builder("openfga_legacy_object_id_total")
                    .description("Pre-ADR-0008 bare-numeric scope object ids accepted on read "
                            + "(board #2542 writer migration; target: sustained zero)")
                    .register(meterRegistry);
        } else {
            this.allowCounter = null;
            this.denyCounter = null;
            this.legacyObjectIdCounter = null;
        }

        if (!enabled) {
            log.warn("OpenFGA is DISABLED — all checks return true, scopes from dev config");
        }
    }

    /** Expose circuit breaker state for health/monitoring endpoints. */
    public OpenFgaCircuitBreaker getCircuitBreaker() {
        return circuitBreaker;
    }

    /**
     * Check if a user has a relation on an object.
     * Example: check("1", "viewer", "company", "5")
     */
    public boolean check(String userId, String relation, String objectType, String objectId) {
        if (!enabled) {
            return true;
        }
        // SK-2: Check cache — 10s TTL, avoids repeated OpenFGA calls for same check
        String cacheKey = userId + ":" + relation + ":" + objectType + ":" + objectId;
        Boolean cached = checkCache.getIfPresent(cacheKey);
        if (cached != null) {
            log.debug("OpenFGA check (cached): user:{} {} {}:{} → {}", userId, relation, objectType, objectId, cached);
            return cached;
        }
        // C1: Circuit breaker guard — short-circuit when OpenFGA is down
        if (!circuitBreaker.allowRequest()) {
            if (denyCounter != null) denyCounter.increment();
            log.warn("OpenFGA circuit OPEN — denying access: user:{} {} {}:{}",
                    userId, relation, objectType, objectId);
            return false;
        }
        try {
            var request = new ClientCheckRequest()
                    .user("user:" + userId)
                    .relation(relation)
                    ._object(objectType + ":" + objectId);

            var response = client.check(request).get();
            boolean allowed = Boolean.TRUE.equals(response.getAllowed());
            checkCache.put(cacheKey, allowed);
            circuitBreaker.recordSuccess();

            // B3 (Rev 19): Increment decision counter
            if (allowed && allowCounter != null) allowCounter.increment();
            if (!allowed && denyCounter != null) denyCounter.increment();

            log.debug("OpenFGA check: user:{} {} {}:{} -> {}",
                    userId, relation, objectType, objectId, allowed);
            return allowed;
        } catch (Exception e) {
            circuitBreaker.recordFailure();
            if (denyCounter != null) denyCounter.increment();
            log.error("OpenFGA check failed, denying access: user:{} {} {}:{}",
                    userId, relation, objectType, objectId, e);
            return false;
        }
    }

    /**
     * Check authorization with raw principal (Faz 23.1 PR5 — Codex 019dfaaa
     * lock-in #1 absorb).
     *
     * <p>Generic counterpart to {@link #check(String, String, String, String)}
     * which always prefixes user with {@code "user:"}. This method accepts
     * arbitrary principal type (e.g., {@code "subscriber:1204"}, {@code "external:hash"}).
     *
     * <p>Used by notification-orchestrator authz integration where the
     * principal is NOT the JWT-resolved user but the notification recipient
     * (subscriber id or external email hash).
     *
     * <p>Example:
     * <pre>
     *   checkPrincipal("subscriber:1204", "can_receive", "template", "auth-password-reset")
     * </pre>
     *
     * @param principalRef full OpenFGA user-ref including type prefix
     *                     (e.g., {@code "subscriber:1204"}, {@code "external:abc123"})
     * @param relation     OpenFGA relation (e.g., {@code "can_receive"})
     * @param objectType   OpenFGA object type
     * @param objectId     OpenFGA object id
     * @return {@code true} if tuple exists / relation holds; {@code false}
     *         on deny / circuit-open / exception (fail-closed)
     */
    public boolean checkPrincipal(String principalRef, String relation,
                                   String objectType, String objectId) {
        if (!enabled) {
            return true;
        }
        String cacheKey = principalRef + ":" + relation + ":" + objectType + ":" + objectId;
        Boolean cached = checkCache.getIfPresent(cacheKey);
        if (cached != null) {
            log.debug("OpenFGA checkPrincipal (cached): {} {} {}:{} → {}",
                principalRef, relation, objectType, objectId, cached);
            return cached;
        }
        if (!circuitBreaker.allowRequest()) {
            if (denyCounter != null) denyCounter.increment();
            log.warn("OpenFGA circuit OPEN — denying: {} {} {}:{}",
                principalRef, relation, objectType, objectId);
            return false;
        }
        try {
            var request = new ClientCheckRequest()
                    .user(principalRef)
                    .relation(relation)
                    ._object(objectType + ":" + objectId);
            var response = client.check(request).get();
            boolean allowed = Boolean.TRUE.equals(response.getAllowed());
            checkCache.put(cacheKey, allowed);
            circuitBreaker.recordSuccess();
            if (allowed && allowCounter != null) allowCounter.increment();
            if (!allowed && denyCounter != null) denyCounter.increment();
            log.debug("OpenFGA checkPrincipal: {} {} {}:{} -> {}",
                principalRef, relation, objectType, objectId, allowed);
            return allowed;
        } catch (Exception e) {
            circuitBreaker.recordFailure();
            if (denyCounter != null) denyCounter.increment();
            log.error("OpenFGA checkPrincipal failed, denying: {} {} {}:{}",
                principalRef, relation, objectType, objectId, e);
            return false;
        }
    }

    /**
     * The objects of a type a user has a relation on, with "could not ask" kept apart
     * from "holds it on nothing".
     *
     * <p>{@link #listObjects} collapses an open circuit and a transport failure into the
     * same empty list as a genuine empty answer. That is safe only where the relation is
     * <em>permissive</em>: losing grants denies access, which fails closed. It inverts for
     * a <em>negative</em> relation — "who is recused from this case" — where an empty list
     * reads as "nobody is recused" and an outage silently grants everything it should have
     * withheld. Callers filtering on a negative relation must use this method and deny when
     * {@code available} is false.
     *
     * <p>Mirrors {@link UserListResult}, which draws the same line for the inverse question.
     */
    public ObjectListResult listObjectsResult(String userId, String relation, String objectType) {
        if (!enabled) {
            return new ObjectListResult(true, devFallbackIds(objectType), "disabled");
        }
        if (!circuitBreaker.allowRequest()) {
            log.warn("OpenFGA circuit OPEN — listObjects unavailable: user:{} {} {}",
                    userId, relation, objectType);
            return ObjectListResult.unavailable("circuit_open");
        }
        try {
            var request = new ClientListObjectsRequest()
                    .user("user:" + userId)
                    .relation(relation)
                    .type(objectType);

            var response = client.listObjects(request).get();
            List<String> objects = response.getObjects();
            circuitBreaker.recordSuccess();
            if (objects == null) {
                return new ObjectListResult(true, List.of(), "no_objects");
            }

            String prefix = objectType + ":";
            List<String> ids = objects.stream()
                    .map(o -> o.startsWith(prefix) ? o.substring(prefix.length()) : o)
                    .collect(Collectors.toList());

            log.debug("OpenFGA listObjects: user:{} {} {} → {}", userId, relation, objectType, ids);
            return new ObjectListResult(true, ids, ids.isEmpty() ? "no_objects" : "ok");
        } catch (Exception e) {
            circuitBreaker.recordFailure();
            log.error("OpenFGA listObjects failed: user:{} {} {}", userId, relation, objectType, e);
            return ObjectListResult.unavailable("transport");
        }
    }

    /** The objects a user has a relation on, or an empty list. See {@link #listObjectsResult}. */
    public record ObjectListResult(boolean available, List<String> objectIds, String reason) {
        public static ObjectListResult unavailable(String reason) {
            return new ObjectListResult(false, List.of(), reason);
        }
    }

    /**
     * List all objects of a type that a user has a relation on.
     * Example: listObjects("1", "viewer", "company") → ["1", "5"]
     * Returns object IDs (without type prefix).
     *
     * <p>An unreachable policy engine is reported as an empty list. That is the right
     * default for a permissive relation and the wrong one for a negative relation — see
     * {@link #listObjectsResult}. Delegates so the two cannot drift.
     */
    public List<String> listObjects(String userId, String relation, String objectType) {
        return listObjectsResult(userId, relation, objectType).objectIds();
    }

    /**
     * List allowed object IDs as Long set (convenience for scope filtering).
     */
    public Set<Long> listObjectIds(String userId, String relation, String objectType) {
        if (!enabled) {
            return devFallbackLongIds(objectType);
        }
        Set<Long> ids = new java.util.LinkedHashSet<>();
        // Board #2543: legacy ids are counted and reported ONCE per call, not once per id.
        // Rationale below, next to the summary emit.
        List<Long> legacyIds = new ArrayList<>();
        for (String raw : listObjects(userId, relation, objectType)) {
            // ADR-0008 § "Object id encoding": the canonical id is the slug (project:wc-project-1204),
            // NOT a bare number. The previous bare Long.parseLong here dropped every canonical id
            // ("Non-numeric object ID skipped") — so grants written by the canonical path
            // (POST /api/v1/access/scope → DataAccessScopeTupleEncoder) returned 201 but never
            // reached /authz/me.allowedScopes, and the user kept getting 403 (board #2531).
            java.util.Optional<ScopeObjectIdCodec.DecodedObjectId> decoded =
                    ScopeObjectIdCodec.decode(objectType, raw);
            if (decoded.isEmpty()) {
                // Unknown shape: do NOT guess. Skipping stays the behaviour, but it is now a real
                // anomaly (not the normal canonical path), so keep it loud. Deliberately NOT
                // aggregated like the legacy case below: an undecodable id is unbounded-cardinality
                // corruption, not an expected migration state, so every occurrence is worth a line.
                log.warn("Undecodable OpenFGA object id skipped: type={} id={} (expected ADR-0008 "
                        + "canonical slug or legacy numeric)", objectType, raw);
                continue;
            }
            if (decoded.get().legacyNumeric() && ScopeObjectIdCodec.supports(objectType)) {
                // Pre-ADR-0008 tuple (TupleSyncService wrote bare numerics before #2542). Still
                // honoured so live access is not revoked; accumulated for the per-call summary.
                legacyIds.add(decoded.get().id());
            }
            ids.add(decoded.get().id());
        }
        emitLegacyObjectIdSignal(objectType, legacyIds);
        return ids;
    }

    /**
     * Board #2543 — report legacy (pre-ADR-0008) scope object ids as ONE aggregated signal per
     * {@link #listObjectIds} call plus a counter metric.
     *
     * <p><b>Why the previous shape did not survive production.</b> The #2531 migration WARN fired
     * once per legacy id. {@code listObjectIds} runs on every scope-cache miss, so the log volume
     * was <em>users x scopes x cache-miss rate</em> — a user with 200 legacy project scopes
     * produced 200 identical lines per miss. That is the classic pattern where a migration hint
     * becomes log flood, the flood gets muted, and the muting then hides the real signal.
     *
     * <p><b>The durable shape.</b> The authoritative signal is the
     * {@code openfga_legacy_object_id_total} counter — it is exact, aggregatable, alertable, and
     * costs nothing per event, so it stays correct at any volume. The log line is a bounded
     * <em>sample</em> for a human reading the pod log: one line per call, carrying the count and
     * at most {@value #LEGACY_SAMPLE_LIMIT} example ids in canonical form so the operator can see
     * which writer still needs migrating. Log volume is now bounded by call rate rather than
     * tuple count.
     *
     * <p>This is a transition-period instrument: once the #2542 backfill/cleanup lands and the
     * counter sits at zero, the legacy branch of {@link ScopeObjectIdCodec#decode} can be retired
     * and this method removed with it.
     */
    private void emitLegacyObjectIdSignal(String objectType, List<Long> legacyIds) {
        if (legacyIds.isEmpty()) {
            return;
        }
        if (legacyObjectIdCounter != null) {
            legacyObjectIdCounter.increment(legacyIds.size());
        }
        String samples = legacyIds.stream()
                .limit(LEGACY_SAMPLE_LIMIT)
                .map(id -> ScopeObjectIdCodec.encode(objectType, id))
                .collect(Collectors.joining(", "));
        log.warn("Legacy non-canonical OpenFGA object ids accepted: type={} count={} "
                        + "(ADR-0008 canonical forms e.g. [{}]{}) — writer migration is board #2542; "
                        + "metric openfga_legacy_object_id_total",
                objectType, legacyIds.size(), samples,
                legacyIds.size() > LEGACY_SAMPLE_LIMIT ? ", …" : "");
    }

    /** Max legacy ids named in one aggregated WARN — a sample for humans, not the full set. */
    private static final int LEGACY_SAMPLE_LIMIT = 5;

    /**
     * Read a user's ACTUAL stored relationship tuples for the given object
     * types via the OpenFGA Read API, returned as delete-ready keys.
     *
     * <p>Unlike {@link #listObjects} this does NOT evaluate computed /
     * hierarchical relations or the deny-wins {@code but not blocked}
     * exclusion — it returns the <em>literal stored</em> tuples. That property
     * is required for a correct "delete-all-then-resync" feature-tuple refresh:
     * deriving delete targets from the database (current role permissions) can
     * never represent a {@code (type,key)} grant or an entire role that was
     * <em>removed</em>, so those tuples were orphaned in OpenFGA and a revoked
     * (or even disabled) user silently kept {@code can_manage}/{@code can_view}
     * access (AG-028 privilege-revocation gap, platform-k8s-gitops #1272).
     *
     * <p>The Read filter is {@code {user:"user:<id>", object:"<type>:"}} per
     * object type (type-bound object, user-scoped), paginated via the
     * continuation token. Only the supplied {@code objectTypes} are read, so
     * callers control the blast radius (e.g. feature types only, never scope
     * tuples).
     *
     * @return delete-ready {@link ClientTupleKeyWithoutCondition} list; empty
     *         when OpenFGA is disabled or the user has no stored tuples.
     * @throws RuntimeException if a Read call fails — fail-loud, so a revoke
     *         refresh never silently skips orphan cleanup (the caller can let
     *         the durable outbox poller retry).
     */
    public List<ClientTupleKeyWithoutCondition> readUserTuples(String userId, Collection<String> objectTypes) {
        if (!enabled || objectTypes == null || objectTypes.isEmpty()) {
            return List.of();
        }
        String userRef = "user:" + userId;
        List<ClientTupleKeyWithoutCondition> out = new ArrayList<>();
        for (String objectType : objectTypes) {
            String continuationToken = null;
            do {
                try {
                    var request = new ClientReadRequest()
                            .user(userRef)
                            ._object(objectType + ":");
                    var options = new ClientReadOptions().pageSize(100);
                    if (continuationToken != null && !continuationToken.isEmpty()) {
                        options.continuationToken(continuationToken);
                    }
                    var response = client.read(request, options).get();
                    var tuples = response.getTuples();
                    if (tuples != null) {
                        for (var tuple : tuples) {
                            var key = tuple.getKey();
                            if (key == null || key.getObject() == null || key.getRelation() == null) {
                                continue;
                            }
                            String object = key.getObject();
                            int sep = object.indexOf(':');
                            if (sep < 0) continue;
                            out.add(deleteTupleKey(userId, key.getRelation(),
                                    object.substring(0, sep), object.substring(sep + 1)));
                        }
                    }
                    continuationToken = response.getContinuationToken();
                } catch (Exception e) {
                    log.error("OpenFGA readUserTuples failed: user:{} type:{} — {}",
                            userId, objectType, e.getMessage());
                    throw new RuntimeException("Failed to read user tuples for orphan cleanup", e);
                }
            } while (continuationToken != null && !continuationToken.isEmpty());
        }
        log.debug("OpenFGA readUserTuples: user:{} types:{} → {} tuples", userId, objectTypes, out.size());
        return out;
    }

    /**
     * Write a relationship tuple.
     * Example: writeTuple("1", "admin", "company", "5")
     */
    public void writeTuple(String userId, String relation, String objectType, String objectId) {
        if (!enabled) {
            log.info("OpenFGA disabled — skipping writeTuple: user:{} {} {}:{}",
                    userId, relation, objectType, objectId);
            return;
        }
        try {
            var tuple = new ClientTupleKey()
                    .user("user:" + userId)
                    .relation(relation)
                    ._object(objectType + ":" + objectId);

            var request = new ClientWriteRequest().writes(List.of(tuple));
            client.write(request).get();

            evictCheckCache(userId);
            log.info("OpenFGA tuple written: user:{} {} {}:{}", userId, relation, objectType, objectId);
        } catch (Exception e) {
            if (isIdempotentWriteError(e)) {
                // 2026-04-18 OI-03 idempotency (Codex 019da431): OpenFGA SDK throws
                // validation_error when a tuple to write already exists. Under our
                // "refresh = delete-all + write-all" propagation model the tuple
                // likely IS already in the desired state, so swallow instead of
                // failing. Still evict cache to be safe. DEBUG-level to avoid
                // log spam during batch fallback loops (iter-2 REVISE).
                evictCheckCache(userId);
                log.debug("OpenFGA tuple already exists (idempotent write): user:{} {} {}:{}",
                        userId, relation, objectType, objectId);
                return;
            }
            log.error("OpenFGA writeTuple failed: user:{} {} {}:{}",
                    userId, relation, objectType, objectId, e);
            throw new RuntimeException("Failed to write authorization tuple", e);
        }
    }

    /**
     * Delete a relationship tuple.
     */
    public void deleteTuple(String userId, String relation, String objectType, String objectId) {
        if (!enabled) {
            log.info("OpenFGA disabled — skipping deleteTuple: user:{} {} {}:{}",
                    userId, relation, objectType, objectId);
            return;
        }
        try {
            var tuple = new ClientTupleKey()
                    .user("user:" + userId)
                    .relation(relation)
                    ._object(objectType + ":" + objectId);

            var request = new ClientWriteRequest().deletes(List.of(tuple));
            client.write(request).get();

            evictCheckCache(userId);
            log.info("OpenFGA tuple deleted: user:{} {} {}:{}", userId, relation, objectType, objectId);
        } catch (Exception e) {
            if (isIdempotentDeleteError(e)) {
                // 2026-04-18 OI-03 idempotency (Codex 019da431): SDK throws on
                // delete of non-existent tuple; treat as idempotent no-op (caller
                // intended: "ensure this tuple is absent"). DEBUG-level to avoid
                // log spam during batch fallback loops (iter-2 REVISE).
                log.debug("OpenFGA tuple already absent (idempotent delete): user:{} {} {}:{}",
                        userId, relation, objectType, objectId);
                return;
            }
            log.error("OpenFGA deleteTuple failed: user:{} {} {}:{}",
                    userId, relation, objectType, objectId, e);
            throw new RuntimeException("Failed to delete authorization tuple", e);
        }
    }

    /**
     * Batch write multiple tuples in a single API call.
     * Significantly faster than individual writeTuple calls for role propagation.
     */
    public void writeTuples(List<ClientTupleKey> tuples) {
        if (!enabled || tuples == null || tuples.isEmpty()) {
            return;
        }
        try {
            var request = new ClientWriteRequest().writes(tuples);
            client.write(request).get();
            // Evict cache for all affected users
            tuples.stream()
                    .map(ClientTupleKey::getUser)
                    .filter(u -> u != null && u.startsWith("user:"))
                    .map(u -> u.substring(5))
                    .distinct()
                    .forEach(this::evictCheckCache);
            log.info("OpenFGA batch write: {} tuples", tuples.size());
        } catch (Exception e) {
            if (isIdempotentWriteError(e)) {
                // 2026-04-18 OI-03 idempotency (Codex 019da431 iter-2 REVISE):
                // batch failed because at least one tuple already exists. Fall
                // back to per-tuple writes so valid new tuples still get
                // applied; collect non-idempotent failures and rethrow at the
                // end so callers (TupleSyncService.syncFeatureTuplesForUser)
                // correctly skip the version bump on partial failure.
                log.info("OpenFGA batch write hit idempotency constraint ({} tuples) — falling back to per-tuple", tuples.size());
                List<Throwable> nonIdempotentFailures = new java.util.ArrayList<>();
                for (ClientTupleKey t : tuples) {
                    String user = t.getUser();
                    String userId = user != null && user.startsWith("user:") ? user.substring(5) : user;
                    String rel = t.getRelation();
                    String obj = t.getObject();
                    String[] objParts = obj != null ? obj.split(":", 2) : new String[]{"", ""};
                    if (userId == null || rel == null || objParts.length < 2) continue;
                    try {
                        writeTuple(userId, rel, objParts[0], objParts[1]);
                    } catch (Exception per) {
                        nonIdempotentFailures.add(per);
                        log.warn("OpenFGA per-tuple write after batch fallback failed: {} {} {} — {}",
                                userId, rel, obj, per.getMessage());
                    }
                }
                if (!nonIdempotentFailures.isEmpty()) {
                    throw new RuntimeException(
                            "Batch write fallback hit " + nonIdempotentFailures.size()
                                    + " non-idempotent failures",
                            nonIdempotentFailures.get(0));
                }
                return;
            }
            log.error("OpenFGA batch writeTuples failed ({} tuples)", tuples.size(), e);
            throw new RuntimeException("Failed to batch write authorization tuples", e);
        }
    }

    /**
     * Batch delete multiple tuples in a single API call.
     */
    public void deleteTuples(List<ClientTupleKeyWithoutCondition> tuples) {
        if (!enabled || tuples == null || tuples.isEmpty()) {
            return;
        }
        try {
            var request = new ClientWriteRequest().deletes(tuples);
            client.write(request).get();
            // Evict cache for all affected users
            tuples.stream()
                    .map(ClientTupleKeyWithoutCondition::getUser)
                    .filter(u -> u != null && u.startsWith("user:"))
                    .map(u -> u.substring(5))
                    .distinct()
                    .forEach(this::evictCheckCache);
            log.info("OpenFGA batch delete: {} tuples", tuples.size());
        } catch (Exception e) {
            if (isIdempotentDeleteError(e)) {
                // 2026-04-18 OI-03 idempotency (Codex 019da431 iter-2 REVISE):
                // batch failed because at least one tuple does not exist. Fall
                // back to per-tuple deletes so existing tuples still get
                // removed; collect non-idempotent failures and rethrow so
                // callers can skip version bump on partial failure.
                log.info("OpenFGA batch delete hit idempotency constraint ({} tuples) — falling back to per-tuple", tuples.size());
                List<Throwable> nonIdempotentFailures = new java.util.ArrayList<>();
                for (ClientTupleKeyWithoutCondition t : tuples) {
                    String user = t.getUser();
                    String userId = user != null && user.startsWith("user:") ? user.substring(5) : user;
                    String rel = t.getRelation();
                    String obj = t.getObject();
                    String[] objParts = obj != null ? obj.split(":", 2) : new String[]{"", ""};
                    if (userId == null || rel == null || objParts.length < 2) continue;
                    try {
                        deleteTuple(userId, rel, objParts[0], objParts[1]);
                    } catch (Exception per) {
                        nonIdempotentFailures.add(per);
                        log.warn("OpenFGA per-tuple delete after batch fallback failed: {} {} {} — {}",
                                userId, rel, obj, per.getMessage());
                    }
                }
                if (!nonIdempotentFailures.isEmpty()) {
                    throw new RuntimeException(
                            "Batch delete fallback hit " + nonIdempotentFailures.size()
                                    + " non-idempotent failures",
                            nonIdempotentFailures.get(0));
                }
                return;
            }
            log.error("OpenFGA batch deleteTuples failed ({} tuples)", tuples.size(), e);
            throw new RuntimeException("Failed to batch delete authorization tuples", e);
        }
    }

    /**
     * Detects OpenFGA validation_error for writing a tuple that already exists.
     * OpenFGA message: "cannot write a tuple which already exists: user: ... relation: ... object: ...".
     * Used to treat duplicate writes as idempotent no-ops in our
     * "refresh = delete-all + write-all" propagation model.
     */
    static boolean isIdempotentWriteError(Throwable e) {
        return matchesIdempotencyMessage(e, "cannot write a tuple which already exists");
    }

    /**
     * Detects OpenFGA validation_error for deleting a tuple that does not exist.
     * OpenFGA message: "cannot delete a tuple which does not exist: user: ... relation: ... object: ...".
     * Used to treat missing-tuple deletes as idempotent no-ops.
     */
    static boolean isIdempotentDeleteError(Throwable e) {
        return matchesIdempotencyMessage(e, "cannot delete a tuple which does not exist");
    }

    private static boolean matchesIdempotencyMessage(Throwable e, String needle) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth < 10) {
            String msg = t.getMessage();
            if (msg != null && msg.contains(needle)) {
                return true;
            }
            t = t.getCause();
            depth++;
        }
        return false;
    }

    /**
     * Build a ClientTupleKey for use with batch write operations.
     */
    public static ClientTupleKey writeTupleKey(String userId, String relation, String objectType, String objectId) {
        return new ClientTupleKey()
                .user("user:" + userId)
                .relation(relation)
                ._object(objectType + ":" + objectId);
    }

    /**
     * Build a ClientTupleKeyWithoutCondition for use with batch delete operations.
     */
    public static ClientTupleKeyWithoutCondition deleteTupleKey(String userId, String relation, String objectType, String objectId) {
        return new ClientTupleKeyWithoutCondition()
                .user("user:" + userId)
                .relation(relation)
                ._object(objectType + ":" + objectId);
    }

    /**
     * Expand the relationship tree for an object and relation.
     * Returns the raw tree structure showing how access is derived.
     * Used for "explain why" features.
     */
    public Object expand(String objectType, String objectId, String relation) {
        if (!enabled) {
            return Map.of("allowed", true, "source", "dev-mode-bypass");
        }
        try {
            var request = new ClientExpandRequest()
                    .relation(relation)
                    ._object(objectType + ":" + objectId);

            var response = client.expand(request).get();
            log.debug("OpenFGA expand: {} {}:{} → tree returned", relation, objectType, objectId);
            return response.getTree();
        } catch (Exception e) {
            log.error("OpenFGA expand failed: {} {}:{}", relation, objectType, objectId, e);
            return Map.of("error", e.getMessage());
        }
    }

    /**
     * Explain access: check + expand combined for a user.
     * Returns allowed flag + relationship chain.
     */
    public Map<String, Object> explainAccess(String userId, String relation, String objectType, String objectId) {
        boolean allowed = check(userId, relation, objectType, objectId);
        Object tree = expand(objectType, objectId, relation);
        return Map.of(
                "allowed", allowed,
                "userId", userId,
                "relation", relation,
                "objectType", objectType,
                "objectId", objectId,
                "tree", tree
        );
    }

    /**
     * Check with reason — distinguishes "blocked" from "no_relation".
     * Required for frontend AccessLevel mapping (disabled vs hidden).
     * CNS-20260411-005: Codex MODIFY — reason field mandatory for UI semantics.
     */
    public record CheckResult(boolean allowed, String reason) {}

    /**
     * Who holds a relation on an object, and whether the question could be asked at all.
     *
     * <p>{@link #listObjects} answers an unavailable store with an empty list, which is
     * the right shape for filtering a view — showing nothing is a safe degradation. It is
     * the wrong shape here: a caller populating a picker cannot tell "nobody holds this"
     * from "the store did not answer", and the second must not be presented as the first.
     */
    public record UserListResult(boolean available, List<String> subjects, String reason) {
        public static UserListResult unavailable(String reason) {
            return new UserListResult(false, List.of(), reason);
        }
    }

    /**
     * The subjects holding {@code relation} on one object — the inverse of
     * {@link #listObjects}, which asks what one subject can reach.
     *
     * <p>There is deliberately no dev fallback. Every other method here answers a
     * disabled store by allowing, because a check that cannot run should not block local
     * work. An enumeration has no equivalent: an invented list of subjects is not a
     * permissive default, it is fiction, and a caller would show it to someone.
     */
    public UserListResult listUsers(String relation, String objectType, String objectId) {
        if (!enabled) {
            return UserListResult.unavailable("openfga-disabled");
        }
        if (!circuitBreaker.allowRequest()) {
            log.warn("OpenFGA circuit OPEN — cannot enumerate {} on {}:{}",
                    relation, objectType, objectId);
            return UserListResult.unavailable("circuit-open");
        }
        try {
            var request = new ClientListUsersRequest()
                    ._object(new FgaObject().type(objectType).id(objectId))
                    .relation(relation)
                    .userFilters(List.of(new UserTypeFilter().type("user")));
            var users = client.listUsers(request).get().getUsers();
            if (users == null) {
                circuitBreaker.recordSuccess();
                return new UserListResult(true, List.of(), "empty");
            }
            List<String> subjects = users.stream()
                    .map(u -> u.getObject() == null ? null : u.getObject().getId())
                    .filter(java.util.Objects::nonNull)
                    .distinct()
                    .sorted()
                    .collect(Collectors.toList());
            circuitBreaker.recordSuccess();
            log.debug("OpenFGA listUsers: {} on {}:{} → {} subject(s)",
                    relation, objectType, objectId, subjects.size());
            return new UserListResult(true, subjects, "ok");
        } catch (Exception error) {
            circuitBreaker.recordFailure();
            log.error("OpenFGA listUsers failed: {} on {}:{}", relation, objectType, objectId, error);
            return UserListResult.unavailable("error");
        }
    }

    /**
     * 2026-04-18 OI-03 Bug 2 (Codex 019da431 Option A): object types that
     * define a `blocked` relation in the OpenFGA model. Probing `blocked`
     * on scope types (company / organization / project / warehouse / branch)
     * triggers HTTP 400 "relation 'X#blocked' not found" because those types
     * don't carry a blocked relation — scope denial semantics is NO_SCOPE,
     * not deny-wins. Scope deny-wins is out of scope for this service.
     */
    private static final Set<String> BLOCKED_SUPPORTED_TYPES = Set.of("module", "action", "report");

    public CheckResult checkWithReason(String userId, String relation, String objectType, String objectId) {
        if (!enabled) {
            return new CheckResult(true, "granted");
        }
        try {
            boolean allowed = check(userId, relation, objectType, objectId);
            String reason;
            if (allowed) {
                reason = "granted";
            } else if (BLOCKED_SUPPORTED_TYPES.contains(objectType)) {
                // Feature-level deny-wins: probe the explicit `blocked` relation
                // defined on module/action/report types.
                boolean isBlocked = check(userId, "blocked", objectType, objectId);
                reason = isBlocked ? "blocked" : "no_relation";
            } else {
                // Scope types (company/organization/project/warehouse/branch)
                // have no `blocked` relation in the model; denied means the
                // user simply lacks any positive scope relation.
                reason = "no_relation";
            }
            // SK-5: Per-decision audit log — every authorization decision recorded
            log.info("authz.decision user={} relation={} object={}:{} allowed={} reason={}",
                    userId, relation, objectType, objectId, allowed, reason);
            return new CheckResult(allowed, reason);
        } catch (Exception e) {
            log.error("OpenFGA checkWithReason failed: user:{} {} {}:{}", userId, relation, objectType, objectId, e);
            log.info("authz.decision user={} relation={} object={}:{} allowed=false reason=error",
                    userId, relation, objectType, objectId);
            return new CheckResult(false, "error");
        }
    }

    /**
     * Batch check with reason — bounded parallelism for UI component-level checks.
     * CNS-20260411-005: Codex REJECT (without batch) — batch endpoint mandatory.
     * Max 20 checks per call enforced at controller level.
     */
    public List<CheckResult> batchCheck(String userId, List<BatchCheckRequest> requests) {
        if (!enabled) {
            return requests.stream()
                    .map(r -> new CheckResult(true, "granted"))
                    .toList();
        }
        try {
            // Use OpenFGA native BatchCheck — single HTTP call for N checks (SK-11)
            List<ClientBatchCheckItem> items = requests.stream()
                    .map(r -> new ClientBatchCheckItem()
                            .user("user:" + userId)
                            .relation(r.relation())
                            ._object(r.objectType() + ":" + r.objectId()))
                    .toList();

            var batchRequest = ClientBatchCheckRequest.ofChecks(items);
            var response = client.batchCheck(batchRequest).get();

            var results = new java.util.ArrayList<CheckResult>();
            var singleResults = response.getResult();
            for (int i = 0; i < singleResults.size(); i++) {
                var single = singleResults.get(i);
                boolean allowed = single.isAllowed();
                String reason = allowed ? "granted" : "no_relation";
                // SK-5: Per-decision audit log — batch path
                var req = i < requests.size() ? requests.get(i) : null;
                if (req != null) {
                    log.info("authz.decision user={} relation={} object={}:{} allowed={} reason={} mode=batch",
                            userId, req.relation(), req.objectType(), req.objectId(), allowed, reason);
                }
                // CNS-20260415-004 (Codex): Native batch path'te authz_decisions_total
                // counter eksikti; synthetic canary NO_SIGNAL yanlis tespit yapiyordu.
                // Her batch sonucu icin allow/deny counter increment — single check
                // path ile ayni sayac semantigi. Fallback path checkWithReason icin
                // kendi counter'ini kullanir; double count riski yok.
                if (allowed) {
                    if (allowCounter != null) allowCounter.increment();
                } else {
                    if (denyCounter != null) denyCounter.increment();
                }
                results.add(new CheckResult(allowed, reason));
            }
            return results;
        } catch (Exception e) {
            log.warn("BatchCheck failed, falling back to parallel individual checks: {}", e.getMessage());
            // Fallback to parallel individual checks
            return requests.parallelStream()
                    .map(r -> checkWithReason(userId, r.relation(), r.objectType(), r.objectId()))
                    .toList();
        }
    }

    public record BatchCheckRequest(String relation, String objectType, String objectId) {}

    /**
     * Cache-BYPASSING single check (Faz 26 gp-core — Codex thread 019f1913).
     *
     * <p>Identical to {@link #check(String, String, String, String)} (circuit
     * breaker, fail-closed, allow/deny counters) but it NEVER reads or writes the
     * private positive {@link #checkCache}. gp-core's authorization correctness
     * lives in its own version-aware decision cache (keyed by
     * {@code policy_version + tuple_revision + subject_policy_version}); relying
     * on this service's version-UNAWARE positive cache would let a revoked tuple
     * keep returning a stale {@code allow} for the cache TTL — a stale-positive
     * leak. gp-core therefore uses ONLY this method, never {@link #check}.
     *
     * <p>Purely additive: existing callers are unaffected (they keep using the
     * cached {@link #check}).
     */
    public boolean checkNoCache(String userId, String relation, String objectType, String objectId) {
        return checkNoCacheResult(userId, relation, objectType, objectId).allowed();
    }

    /** Dispatch-time check: bypass both caches and fail closed when the policy engine is disabled. */
    public CheckResult checkPrincipalFreshResult(String principal, String relation, String objectType, String objectId) {
        if (!enabled || !circuitBreaker.allowRequest()) return new CheckResult(false, "unavailable");
        try {
            var request = new ClientCheckRequest().user(principal).relation(relation)._object(objectType + ":" + objectId);
            var options = new dev.openfga.sdk.api.configuration.ClientCheckOptions()
                    .consistency(dev.openfga.sdk.api.model.ConsistencyPreference.HIGHER_CONSISTENCY);
            var response = client.check(request, options).get(5, java.util.concurrent.TimeUnit.SECONDS);
            if (response == null || response.getAllowed() == null) return new CheckResult(false, "unavailable");
            boolean allowed = Boolean.TRUE.equals(response.getAllowed());
            circuitBreaker.recordSuccess();
            if (allowed && allowCounter != null) allowCounter.increment();
            if (!allowed && denyCounter != null) denyCounter.increment();
            return new CheckResult(allowed, allowed ? "granted" : "no_relation");
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            circuitBreaker.recordFailure();
            if (denyCounter != null) denyCounter.increment();
            return new CheckResult(false, "unavailable");
        }
    }

    /**
     * Cache-bypassing check with an explicit unavailable state.
     *
     * <p>The boolean {@link #checkNoCache} contract intentionally collapses an
     * unavailable policy engine into {@code false} for positive authorization
     * checks. Callers that query a negative relation (for example conflict or
     * recusal) must not interpret that fail-closed {@code false} as "relation
     * absent". They use this result-bearing form and reject {@code unavailable}.
     */
    public CheckResult checkNoCacheResult(
            String userId, String relation, String objectType, String objectId) {
        if (!enabled) {
            return new CheckResult(true, "granted");
        }
        if (!circuitBreaker.allowRequest()) {
            if (denyCounter != null) denyCounter.increment();
            log.warn("OpenFGA circuit OPEN — denying access (no-cache): user:{} {} {}:{}",
                    userId, relation, objectType, objectId);
            return new CheckResult(false, "unavailable");
        }
        try {
            var request = new ClientCheckRequest()
                    .user("user:" + userId)
                    .relation(relation)
                    ._object(objectType + ":" + objectId);
            var response = client.check(request).get();
            boolean allowed = Boolean.TRUE.equals(response.getAllowed());
            circuitBreaker.recordSuccess();
            if (allowed && allowCounter != null) allowCounter.increment();
            if (!allowed && denyCounter != null) denyCounter.increment();
            log.debug("OpenFGA checkNoCache: user:{} {} {}:{} -> {}",
                    userId, relation, objectType, objectId, allowed);
            return new CheckResult(allowed, allowed ? "granted" : "no_relation");
        } catch (Exception e) {
            circuitBreaker.recordFailure();
            if (denyCounter != null) denyCounter.increment();
            log.error("OpenFGA checkNoCache failed, denying access: user:{} {} {}:{}",
                    userId, relation, objectType, objectId, e);
            return new CheckResult(false, "unavailable");
        }
    }

    /**
     * Cache-BYPASSING batch check (Faz 26 gp-core — Codex thread 019f1913).
     *
     * <p>Like {@link #batchCheck} it uses the OpenFGA native BatchCheck endpoint,
     * but it never touches {@link #checkCache} AND its fallback path uses
     * {@link #checkNoCache} per item (not the cached {@link #checkWithReason}), so
     * the no-cache guarantee holds on the batch path too. A short / malformed
     * native response simply yields fewer results; callers MUST treat any missing
     * positional result as a fail-closed deny.
     */
    public List<CheckResult> batchCheckNoCache(String userId, List<BatchCheckRequest> requests) {
        if (!enabled) {
            return requests.stream()
                    .map(r -> new CheckResult(true, "granted"))
                    .toList();
        }
        // Fail-closed when the circuit is open — mirror checkNoCache, do NOT attempt
        // the native batch call (else a healthy batch endpoint could return allow
        // while single checks are tripping the breaker).
        if (!circuitBreaker.allowRequest()) {
            if (denyCounter != null) {
                for (int i = 0; i < requests.size(); i++) denyCounter.increment();
            }
            log.warn("OpenFGA circuit OPEN — denying batch (no-cache): {} checks", requests.size());
            return requests.stream()
                    .map(r -> new CheckResult(false, "circuit_open"))
                    .toList();
        }
        try {
            List<ClientBatchCheckItem> items = requests.stream()
                    .map(r -> new ClientBatchCheckItem()
                            .user("user:" + userId)
                            .relation(r.relation())
                            ._object(r.objectType() + ":" + r.objectId()))
                    .toList();
            var batchRequest = ClientBatchCheckRequest.ofChecks(items);
            var response = client.batchCheck(batchRequest).get();
            var results = new java.util.ArrayList<CheckResult>();
            var singleResults = response.getResult();
            for (var single : singleResults) {
                boolean allowed = single.isAllowed();
                if (allowed) {
                    if (allowCounter != null) allowCounter.increment();
                } else {
                    if (denyCounter != null) denyCounter.increment();
                }
                results.add(new CheckResult(allowed, allowed ? "granted" : "no_relation"));
            }
            return results;
        } catch (Exception e) {
            log.warn("BatchCheckNoCache failed, falling back to per-item no-cache checks: {}", e.getMessage());
            return requests.stream()
                    .map(r -> {
                        boolean allowed = checkNoCache(userId, r.relation(), r.objectType(), r.objectId());
                        return new CheckResult(allowed, allowed ? "granted" : "no_relation");
                    })
                    .toList();
        }
    }

    /**
     * Evict cached check results for a specific user.
     * Called after tuple write/delete to ensure immediate permission propagation.
     */
    public void evictCheckCache(String userId) {
        if (userId == null) return;
        String prefix = userId + ":";
        checkCache.asMap().keySet().removeIf(key -> key.startsWith(prefix));
        log.debug("OpenFGA check cache evicted for user:{}", userId);
    }

    /**
     * Evict all cached check results.
     * Used when a broad permission change affects multiple users.
     */
    public void evictAllCheckCache() {
        checkCache.invalidateAll();
        log.debug("OpenFGA check cache fully invalidated");
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Whether authorization was switched on in configuration, independent of whether the
     * OpenFGA client could actually be built. {@link #isEnabled()} is {@code false} in both
     * the "switched off" and the "switched on but no client" cases; callers that must fail
     * closed on the latter (an outage, not a choice) use this to tell them apart.
     * Additive: no existing behaviour depends on it.
     */
    public boolean isConfiguredEnabled() {
        return properties.isEnabled();
    }

    private List<String> devFallbackIds(String objectType) {
        OpenFgaProperties.DevScope dev = properties.getDevScope();
        return switch (objectType) {
            case "company" -> dev.getCompanyIds().stream().map(String::valueOf).collect(Collectors.toList());
            case "project" -> dev.getProjectIds().stream().map(String::valueOf).collect(Collectors.toList());
            case "warehouse" -> dev.getWarehouseIds().stream().map(String::valueOf).collect(Collectors.toList());
            default -> Collections.emptyList();
        };
    }

    private Set<Long> devFallbackLongIds(String objectType) {
        OpenFgaProperties.DevScope dev = properties.getDevScope();
        return switch (objectType) {
            case "company" -> dev.getCompanyIds();
            case "project" -> dev.getProjectIds();
            case "warehouse" -> dev.getWarehouseIds();
            default -> Collections.emptySet();
        };
    }
}
