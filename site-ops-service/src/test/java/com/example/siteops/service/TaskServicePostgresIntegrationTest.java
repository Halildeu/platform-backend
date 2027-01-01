package com.example.siteops.service;

import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The same storage contract on a real PostgreSQL, through the production
 * configuration: the service's own schema, its search_path and its Flyway
 * history table. No test profile is active here on purpose.
 *
 * <p>Without Docker this is skipped on a developer machine, but never in CI:
 * there a missing Docker makes the container start fail, so the suite cannot
 * go green without having run against PostgreSQL.
 */
@Testcontainers
@EnabledIf("postgresExpected")
class TaskServicePostgresIntegrationTest extends AbstractTaskServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("site_ops")
                    .withUsername("site_ops_test")
                    .withPassword("synthetic-test-password");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    static boolean postgresExpected() {
        if ("true".equalsIgnoreCase(System.getenv("CI"))) {
            return true;
        }
        return DockerClientFactory.instance().isDockerAvailable();
    }
}
