package com.example.endpointadmin.service;

import com.example.endpointadmin.model.DeviceStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PostgreSQL side of the initial-inventory sweeper (ADR rev 4): the V84 checkpoint
 * row and the raw keyset window. Every call is its own short transaction with a
 * statement timeout; no transaction spans the round, so the sweeper holds at most one
 * pooled connection at a time. Every lease/quota condition is evaluated in ONE
 * conditional statement against {@code clock_timestamp()} (the real instant, not the
 * transaction start that {@code now()} returns).
 */
final class JdbcInitialInventorySweepStore
        implements InitialInventorySweepRound.Checkpoint, InitialInventorySweepRound.Window {

    static final String NAME = "auto-initial-inventory";

    private static final String CLAIM = """
            UPDATE %1$sendpoint_scheduler_checkpoints
               SET lease_token = ?, lease_until = clock_timestamp() + make_interval(secs => ?),
                   updated_at = clock_timestamp()
             WHERE name = ?
               AND next_run_at <= clock_timestamp()
               AND (lease_until IS NULL OR lease_until <= clock_timestamp())
            RETURNING cursor_id
            """;
    // Codex 5th review N2: renew = token + still valid by the DB clock, in one statement;
    // it extends the lease from NOW and persists the progress so far (small checkpoint unit).
    private static final String RENEW = """
            UPDATE %1$sendpoint_scheduler_checkpoints
               SET cursor_id = ?, lease_until = clock_timestamp() + make_interval(secs => ?),
                   updated_at = clock_timestamp()
             WHERE name = ? AND lease_token = ? AND lease_until > clock_timestamp()
            """;
    private static final String FINISH_WITH_CURSOR = """
            UPDATE %1$sendpoint_scheduler_checkpoints
               SET cursor_id = ?, next_run_at = clock_timestamp() + make_interval(secs => ?),
                   lease_token = NULL, lease_until = NULL, updated_at = clock_timestamp()
             WHERE name = ? AND lease_token = ? AND lease_until > clock_timestamp()
            """;
    private static final String FINISH_KEEP_CURSOR = """
            UPDATE %1$sendpoint_scheduler_checkpoints
               SET next_run_at = clock_timestamp() + make_interval(secs => ?),
                   lease_token = NULL, lease_until = NULL, updated_at = clock_timestamp()
             WHERE name = ? AND lease_token = ? AND lease_until > clock_timestamp()
            """;
    private static final String WINDOW_COLUMNS = """
            SELECT d.id, d.tenant_id, d.status,
                   EXISTS (SELECT 1 FROM %1$sendpoint_software_inventory_snapshots s WHERE s.device_id = d.id)
                       AS has_snapshot,
                   -- SQL twin of InitialInventoryAutoCollectService.isStillDeliverable: an
                   -- auto/operator collect the claim path can still hand out (or one under a
                   -- live lease) makes the evaluation a no-op, so it must not spend an attempt.
                   EXISTS (SELECT 1 FROM %1$sendpoint_commands c
                            WHERE c.device_id = d.id AND c.command_type = 'COLLECT_INVENTORY'
                              AND c.status IN ('QUEUED', 'DELIVERED', 'ACKED', 'RUNNING')
                              AND (c.locked_until > ?
                                   OR ((c.expires_at IS NULL OR c.expires_at > ?)
                                       AND c.attempt_count < c.max_attempts)))
                       AS has_deliverable_collect,
                   hb.received_at AS hb_received_at,
                   (hb.payload -> 'capabilities')::text AS hb_capabilities
              FROM %1$sendpoint_devices d
              LEFT JOIN LATERAL (
                    SELECT h.received_at, h.payload FROM %1$sendpoint_heartbeats h
                     WHERE h.device_id = d.id
                     ORDER BY h.received_at DESC, h.id DESC
                     LIMIT 1) hb ON true
            """;
    private static final String WINDOW_FIRST = WINDOW_COLUMNS + " ORDER BY d.id LIMIT ?";
    private static final String WINDOW_AFTER = WINDOW_COLUMNS + " WHERE d.id > ? ORDER BY d.id LIMIT ?";

    private final JdbcTemplate jdbc;
    private final String claimSql;
    private final String renewSql;
    private final String finishWithCursorSql;
    private final String finishKeepCursorSql;
    private final String windowFirstSql;
    private final String windowAfterSql;
    private final String rowExistsSql;
    private final PlatformTransactionManager transactionManager;
    private final PostgresLocalTimeouts timeouts;
    private final ObjectMapper mapper;
    private final Duration shortStatementTimeout;
    private final Duration windowTimeout;

    JdbcInitialInventorySweepStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                   ObjectMapper mapper, Duration shortStatementTimeout, Duration windowTimeout,
                                   String schema) {
        this.jdbc = jdbc;
        // Raw SQL is schema-qualified like EndpointCommandRepositoryImpl (hibernate default_schema).
        String resolved = schema == null ? "" : schema.trim();
        if (!resolved.isEmpty() && !resolved.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalStateException("Invalid endpoint admin schema name.");
        }
        String prefix = resolved.isEmpty() ? "" : resolved + ".";
        this.claimSql = CLAIM.formatted(prefix);
        this.renewSql = RENEW.formatted(prefix);
        this.finishWithCursorSql = FINISH_WITH_CURSOR.formatted(prefix);
        this.finishKeepCursorSql = FINISH_KEEP_CURSOR.formatted(prefix);
        this.windowFirstSql = WINDOW_FIRST.formatted(prefix);
        this.windowAfterSql = WINDOW_AFTER.formatted(prefix);
        this.rowExistsSql = "SELECT count(*) FROM %1$sendpoint_scheduler_checkpoints WHERE name = ?".formatted(prefix);
        this.transactionManager = transactionManager;
        this.timeouts = new PostgresLocalTimeouts(jdbc);
        this.mapper = mapper;
        this.shortStatementTimeout = shortStatementTimeout;
        this.windowTimeout = windowTimeout;
    }

    /** Readiness probe, bounded like every other call (statement + transaction timeout). */
    boolean rowExists() {
        Integer n = inTransaction(shortStatementTimeout, true,
                () -> jdbc.queryForObject(rowExistsSql, Integer.class, NAME));
        return n != null && n == 1;
    }

    @Override
    public Optional<InitialInventorySweepRound.Claim> claim(UUID token, Duration lease) {
        return inTransaction(shortStatementTimeout, false, () -> jdbc.query(claimSql,
                rs -> rs.next()
                        ? Optional.of(new InitialInventorySweepRound.Claim((UUID) rs.getObject(1)))
                        : Optional.<InitialInventorySweepRound.Claim>empty(),
                token, seconds(lease), NAME));
    }

    @Override
    public boolean renew(UUID token, UUID cursor, Duration lease) {
        Integer n = inTransaction(shortStatementTimeout, false,
                () -> jdbc.update(renewSql, cursor, seconds(lease), NAME, token));
        return n != null && n == 1;
    }

    @Override
    public boolean finish(UUID token, UUID cursor, boolean writeCursor, Duration period) {
        Integer n = inTransaction(shortStatementTimeout, false, () -> writeCursor
                ? jdbc.update(finishWithCursorSql, cursor, seconds(period), NAME, token)
                : jdbc.update(finishKeepCursorSql, seconds(period), NAME, token));
        return n != null && n == 1;
    }

    @Override
    public List<InitialInventorySweepRound.Row> read(UUID cursorOrNull, int limit, Instant now) {
        Timestamp at = Timestamp.from(now);
        return inTransaction(windowTimeout, true, () -> cursorOrNull == null
                ? jdbc.query(windowFirstSql, (rs, i) -> row(rs), at, at, limit)
                : jdbc.query(windowAfterSql, (rs, i) -> row(rs), at, at, cursorOrNull, limit));
    }

    private InitialInventorySweepRound.Row row(ResultSet rs) throws SQLException {
        Timestamp received = rs.getTimestamp("hb_received_at");
        String capabilities = rs.getString("hb_capabilities");
        Object parsed = null;
        if (capabilities != null) {
            try {
                parsed = mapper.readValue(capabilities, Object.class);
            } catch (Exception ignored) {
                parsed = null;   // malformed capabilities are "not advertised" (fail closed)
            }
        }
        return new InitialInventorySweepRound.Row(
                (UUID) rs.getObject("id"),
                (UUID) rs.getObject("tenant_id"),
                DeviceStatus.valueOf(rs.getString("status")),
                rs.getBoolean("has_snapshot"),
                rs.getBoolean("has_deliverable_collect"),
                received == null ? null : received.toInstant(),
                parsed);
    }

    private <T> T inTransaction(Duration statementTimeout, boolean readOnly, java.util.function.Supplier<T> work) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setReadOnly(readOnly);
        tx.setTimeout((int) Math.max(1, statementTimeout.plusSeconds(1).toSeconds()));
        return tx.execute(status -> {
            timeouts.apply(null, statementTimeout);
            return work.get();
        });
    }

    private static double seconds(Duration duration) {
        return duration.toMillis() / 1000.0;
    }
}
