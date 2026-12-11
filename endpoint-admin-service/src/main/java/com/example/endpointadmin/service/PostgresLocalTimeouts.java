package com.example.endpointadmin.service;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.time.Duration;

/**
 * Applies PostgreSQL {@code SET LOCAL lock_timeout / statement_timeout} inside the
 * current transaction (ADR rev 4 §2). {@code SET LOCAL} ends with the transaction, so
 * nothing leaks into the pooled connection. Other databases (H2 in slice tests) are
 * skipped, as {@code EndpointComplianceService} does for advisory locks.
 */
final class PostgresLocalTimeouts {

    private final JdbcTemplate jdbc;
    private volatile Boolean postgres;

    PostgresLocalTimeouts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void apply(Duration lockTimeout, Duration statementTimeout) {
        if (!isPostgres()) {
            return;
        }
        if (lockTimeout != null) {
            jdbc.execute("SET LOCAL lock_timeout = '" + Math.max(1, lockTimeout.toMillis()) + "ms'");
        }
        if (statementTimeout != null) {
            jdbc.execute("SET LOCAL statement_timeout = '" + Math.max(1, statementTimeout.toMillis()) + "ms'");
        }
    }

    boolean isPostgres() {
        Boolean known = postgres;
        if (known == null) {
            known = Boolean.TRUE.equals(jdbc.execute((Connection c) ->
                    c.getMetaData().getDatabaseProductName().toLowerCase().contains("postgresql")));
            postgres = known;
        }
        return known;
    }
}
