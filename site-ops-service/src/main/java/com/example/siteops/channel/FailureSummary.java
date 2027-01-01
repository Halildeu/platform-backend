package com.example.siteops.channel;

import org.springframework.web.client.RestClientResponseException;

/**
 * What is safe to keep about a failure. Exception messages are not: an HTTP
 * client puts the provider's response body into them, and that body can quote
 * a message or a phone number. Only the kind of failure and, for HTTP, the
 * status code are kept.
 */
final class FailureSummary {

    private FailureSummary() {
    }

    static String of(Throwable failure) {
        String kind = failure.getClass().getSimpleName();
        if (failure instanceof RestClientResponseException http) {
            return kind + " http=" + http.getStatusCode().value();
        }
        return kind;
    }
}
