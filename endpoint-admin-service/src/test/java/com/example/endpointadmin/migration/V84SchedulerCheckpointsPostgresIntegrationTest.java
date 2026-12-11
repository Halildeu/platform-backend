package com.example.endpointadmin.migration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CM-040 / platform-backend#1206 — V84 creates the sweeper checkpoint table with exactly the
 * planning columns (no tenant, inventory or personal content), seeds its single row and keeps
 * the lease token/expiry pair consistent.
 */
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class V84SchedulerCheckpointsPostgresIntegrationTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("endpoint_admin").withUsername("test").withPassword("test");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.default-schema", () -> "public");
        registry.add("spring.flyway.schemas", () -> "public");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> "public");
    }

    @Autowired private JdbcTemplate jdbc;

    @Test
    void createsTheTableWithOnlyPlanningColumnsAndSeedsTheSweeperRow() {
        List<String> columns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'endpoint_scheduler_checkpoints' "
                        + "ORDER BY ordinal_position", String.class);
        assertThat(columns).containsExactly(
                "name", "cursor_id", "lease_token", "lease_until", "next_run_at", "updated_at");

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT name, cursor_id, lease_token, lease_until, next_run_at <= clock_timestamp() AS due "
                        + "FROM endpoint_scheduler_checkpoints");
        assertThat(row.get("name")).isEqualTo("auto-initial-inventory");
        assertThat(row.get("cursor_id")).isNull();
        assertThat(row.get("lease_token")).isNull();
        assertThat(row.get("lease_until")).isNull();
        assertThat(row.get("due")).isEqualTo(true);

        assertThat(jdbc.queryForObject(
                "SELECT version FROM endpoint_admin_flyway_history WHERE version = '84'", String.class))
                .isEqualTo("84");
    }

    @Test
    void aLeaseTokenWithoutExpiryIsRejected() {
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE endpoint_scheduler_checkpoints SET lease_token = gen_random_uuid(), lease_until = NULL "
                        + "WHERE name = 'auto-initial-inventory'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
