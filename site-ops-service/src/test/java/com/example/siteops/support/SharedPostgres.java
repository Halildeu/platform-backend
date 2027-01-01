package com.example.siteops.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * One PostgreSQL for every test class that runs on the real engine, started
 * on first use and removed when the JVM exits. The service connects to it
 * with its production settings: own schema, search_path, Flyway history table.
 */
public final class SharedPostgres {

    private static PostgreSQLContainer<?> container;

    private SharedPostgres() {
    }

    /**
     * Whether the PostgreSQL suites must run. On a developer machine without
     * Docker they are skipped; in CI they are never skipped — a missing Docker
     * then fails the container start, so the build cannot go green without
     * having run against PostgreSQL.
     */
    public static boolean expected() {
        if ("true".equalsIgnoreCase(System.getenv("CI"))) {
            return true;
        }
        return DockerClientFactory.instance().isDockerAvailable();
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> started().getJdbcUrl());
        registry.add("spring.datasource.username", () -> started().getUsername());
        registry.add("spring.datasource.password", () -> started().getPassword());
    }

    private static synchronized PostgreSQLContainer<?> started() {
        if (container == null) {
            PostgreSQLContainer<?> created = new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("site_ops")
                    .withUsername("site_ops_test")
                    .withPassword("synthetic-test-password");
            created.start();
            container = created;
        }
        return container;
    }
}
