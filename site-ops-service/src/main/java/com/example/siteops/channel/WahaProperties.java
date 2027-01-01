package com.example.siteops.channel;

import java.time.Duration;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Connection to the WAHA gateway that holds the WhatsApp session.
 *
 * @param enabled  off by default: nothing is received or sent until this is on
 * @param session  WAHA session name; one session is one WhatsApp number
 * @param hmacKey  shared key WAHA signs every webhook call with
 * @param orgId    the organisation the number serves; senders are looked up there
 * @param sendGap  pause between two outgoing messages, so replies never burst
 */
@ConfigurationProperties("site-ops.waha")
public record WahaProperties(
        @DefaultValue("false") boolean enabled,
        String baseUrl,
        String apiKey,
        @DefaultValue("default") String session,
        String hmacKey,
        UUID orgId,
        @DefaultValue("1500ms") Duration sendGap) {

    /** Refuses to run half-configured: a missing key must stop startup, not skip a check. */
    public void requireComplete() {
        require(baseUrl, "base-url");
        require(apiKey, "api-key");
        require(session, "session");
        require(hmacKey, "hmac-key");
        if (orgId == null) {
            throw new IllegalStateException("site-ops.waha.org-id is required when site-ops.waha.enabled=true");
        }
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "site-ops.waha." + name + " is required when site-ops.waha.enabled=true");
        }
    }
}
