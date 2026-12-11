package com.example.endpointadmin.service;

import com.example.endpointadmin.config.ConditionalOnPrimaryEndpointPlane;
import com.example.endpointadmin.repository.EndpointDeviceRepository;
import com.example.endpointadmin.repository.EndpointHeartbeatRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Progress guarantee for the automatic first inventory (platform-backend#1206,
 * Cross-AI review R2, ADR rev 4). The heartbeat listener stays the low-latency
 * trigger; this sweeper pages through the devices in id order with a persistent
 * checkpoint (V84) so every eligible device is reached whatever the heartbeat timing,
 * across restarts and instance changes.
 *
 * <p>Runs on its own single daemon thread (it never delays the shared Spring
 * scheduler) and only when the feature flag AND the sweeper flag are on: when either
 * is off it is never scheduled and touches no database at all. A round is
 * {@link InitialInventorySweepRound}: lease claim, one raw window, bounded attempts,
 * fenced finish. At most one pooled connection is in use per JVM at any time.
 */
@Component
@ConditionalOnPrimaryEndpointPlane
public class InitialInventorySweeper implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(InitialInventorySweeper.class);

    private final boolean active;
    private final Duration tick;
    private final InitialInventorySweepRound round;
    private final JdbcInitialInventorySweepStore store;
    private final String leaseProblem;
    private volatile ScheduledExecutorService executor;

    public InitialInventorySweeper(
            InitialInventoryAutoCollectService service,
            EndpointDeviceRepository deviceRepository,
            EndpointHeartbeatRepository heartbeatRepository,
            PlatformTransactionManager transactionManager,
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            Clock clock,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-enabled:true}") boolean sweeperEnabled,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-tick:PT15S}") Duration tick,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-period:PT60S}") Duration period,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-window:1000}") int window,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-max-attempts:100}") int maxAttempts,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-evaluation-budget:PT20S}") Duration budget,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-lease:PT120S}") Duration lease,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-evaluation-timeout:PT10S}") Duration evalTimeout,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-lock-timeout:PT5S}") Duration lockTimeout,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-window-timeout:PT10S}") Duration windowTimeout,
            @Value("${endpoint-admin.commands.auto-initial-inventory.sweeper-statement-timeout:PT2S}") Duration shortTimeout,
            @Value("${endpoint-admin.commands.auto-initial-inventory.heartbeat-clock-skew:PT30S}") Duration clockSkew,
            @Value("${endpoint-admin.device-staleness.stale-ttl:PT5M}") Duration freshness,
            @Value("${spring.jpa.properties.hibernate.default_schema:endpoint_admin_service}") String schema,
            @Value("${spring.datasource.hikari.connection-timeout:30000}") long connectionTimeoutMillis) {
        this.active = service.isEnabled() && sweeperEnabled;
        this.tick = tick;
        this.store = new JdbcInitialInventorySweepStore(jdbc, transactionManager, mapper, shortTimeout,
                windowTimeout, schema);
        InitialInventorySweepEvaluator evaluator = new InitialInventorySweepEvaluator(service, deviceRepository,
                heartbeatRepository, transactionManager, jdbc, clock, evalTimeout, lockTimeout, freshness, clockSkew);
        this.leaseProblem = leaseContractViolation(lease, Duration.ofMillis(Math.max(0, connectionTimeoutMillis)),
                windowTimeout, evalTimeout, shortTimeout);
        this.round = new InitialInventorySweepRound(store, store, evaluator, clock, System::nanoTime,
                UUID::randomUUID, new InitialInventorySweepRound.Settings(Math.max(1, window),
                        Math.max(1, maxAttempts), budget, lease, period, freshness, clockSkew));
    }

    /** Commit, scheduling and short-pause slack inside one lease (ADR rev 5). */
    static final Duration LEASE_SLACK = Duration.ofSeconds(5);

    /**
     * Lease contract (Codex 5th review N2). Every short call may wait for its own pooled
     * connection (Tacq). Between two lease writes (claim/renew -> renew/finish) at most one
     * window read or one evaluation runs, followed by the next write:
     * {@code L >= 2*Tacq + max(Twindow, Teval) + Tstmt + slack}. The lease is never
     * silently stretched: a violation is reported and the sweeper does not run.
     *
     * @return {@code null} when the contract holds, otherwise the reason
     */
    static String leaseContractViolation(Duration lease, Duration acquire, Duration window, Duration eval,
                                         Duration statement) {
        Duration slowest = window.compareTo(eval) >= 0 ? window : eval;
        Duration required = acquire.multipliedBy(2).plus(slowest).plus(statement).plus(LEASE_SLACK);
        if (lease.compareTo(required) < 0) {
            return "sweeper-lease " + lease + " is shorter than 2 x connection-timeout + max(window, evaluation)"
                    + " timeout + statement timeout + " + LEASE_SLACK + " = " + required;
        }
        return null;
    }

    /** One round now (operations and tests); a no-op unless both flags are on and the lease contract holds. */
    InitialInventorySweepRound.Outcome runOnce() {
        if (!active || leaseProblem != null) {
            return new InitialInventorySweepRound.Outcome(InitialInventorySweepRound.Kind.SKIPPED, 0, 0, null);
        }
        return round.run();
    }

    private void tickSafely() {
        try {
            InitialInventorySweepRound.Outcome outcome = round.run();
            if (outcome.attempts() > 0 || outcome.kind() != InitialInventorySweepRound.Kind.SKIPPED) {
                log.debug("Initial-inventory sweep: {} attempts={} failures={}",
                        outcome.kind(), outcome.attempts(), outcome.failures());
            }
        } catch (RuntimeException ex) {
            log.warn("Initial-inventory sweep round failed ({}); next tick retries", ex.getClass().getSimpleName());
        }
    }

    @Override
    public void start() {
        if (!active) {
            log.info("Initial-inventory sweeper is off (feature or sweeper flag disabled)");
            return;
        }
        if (leaseProblem != null) {
            log.error("Initial-inventory sweeper NOT running: {}", leaseProblem);
            return;
        }
        if (tick.isZero() || tick.isNegative()) {
            return;   // manual mode (tests): runOnce() only
        }
        boolean ready;
        try {
            ready = store.rowExists();
        } catch (RuntimeException ex) {
            ready = false;   // e.g. a schema without V84; never fail application start-up for this
        }
        if (!ready) {
            log.warn("Initial-inventory sweeper disabled: checkpoint row missing (V84 not applied?)");
            return;
        }
        ScheduledExecutorService ses = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "auto-initial-inventory-sweeper");
            t.setDaemon(true);
            return t;
        });
        ses.scheduleWithFixedDelay(this::tickSafely, tick.toMillis(), tick.toMillis(), TimeUnit.MILLISECONDS);
        executor = ses;
    }

    @Override
    public void stop() {
        ScheduledExecutorService ses = executor;
        executor = null;
        if (ses != null) {
            ses.shutdown();
            try {
                if (!ses.awaitTermination(10, TimeUnit.SECONDS)) {
                    ses.shutdownNow();
                }
            } catch (InterruptedException e) {
                ses.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }
}
