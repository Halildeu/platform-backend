package com.example.siteops;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;

/**
 * Site task assignment and follow-up.
 *
 * <p>No interactive login exists in this service, so the auto-configured
 * in-memory user (and its generated password in the log) is switched off.
 */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class SiteOpsServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(SiteOpsServiceApplication.class, args);
    }
}
