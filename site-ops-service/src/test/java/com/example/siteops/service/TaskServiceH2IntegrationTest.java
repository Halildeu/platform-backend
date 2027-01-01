package com.example.siteops.service;

import org.springframework.test.context.ActiveProfiles;

/** The storage contract on H2 in PostgreSQL mode: runs anywhere, no Docker. */
@ActiveProfiles("test")
class TaskServiceH2IntegrationTest extends AbstractTaskServiceIntegrationTest {
}
