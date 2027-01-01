package com.example.siteops.support;

import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Implemented by a test class to run it on real PostgreSQL instead of H2.
 * No test profile is active on such a class, on purpose.
 */
@EnabledIf("com.example.siteops.support.SharedPostgres#expected")
public interface OnPostgres {

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        SharedPostgres.register(registry);
    }
}
