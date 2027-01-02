package com.example.siteops.assist;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Connection to the reader that makes sense of words that are no command.
 *
 * @param enabled off by default: no message leaves the service until this is on
 * @param baseUrl where the reader listens
 * @param token   shared secret sent with every call
 * @param timeout how long one reading may take before the line answers without it
 */
@ConfigurationProperties("site-ops.assist")
public record AssistProperties(
        @DefaultValue("false") boolean enabled,
        String baseUrl,
        String token,
        @DefaultValue("45s") Duration timeout) {

    /** Refuses to run half-configured: a missing value must stop startup, not skip a check. */
    public void requireComplete() {
        require(baseUrl, "base-url");
        require(token, "token");
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "site-ops.assist." + name + " is required when site-ops.assist.enabled=true");
        }
    }
}
