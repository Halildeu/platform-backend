package com.example.siteops.service;

import com.example.siteops.support.OnPostgres;

/** The same storage contract on a real PostgreSQL, through the production configuration. */
class TaskServicePostgresIntegrationTest extends AbstractTaskServiceIntegrationTest implements OnPostgres {
}
