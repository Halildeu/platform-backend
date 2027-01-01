package com.example.siteops.channel;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WahaSignatureTest {

    private static final String KEY = "synthetic-webhook-key";
    private static final byte[] BODY = "{\"event\":\"message\",\"session\":\"saha\"}".getBytes(StandardCharsets.UTF_8);
    /** Computed outside this code base: printf '%s' BODY | openssl dgst -sha512 -hmac KEY */
    private static final String OPENSSL = "877f9a0f1347f1596a1dc99d581d694a4581a4e399002c6106b2b87a7ee6e2f9"
            + "f045cff3571609abdf489f036ba29c160bb1bafc97af176ef4bf754fea8ac5db";

    @Test
    void producesTheSameValueAsAnIndependentImplementation() {
        assertThat(WahaSignature.sign(KEY, BODY)).isEqualTo(OPENSSL);
    }

    @Test
    void acceptsTheRightSignatureInEitherCase() {
        assertThat(WahaSignature.matches(KEY, BODY, OPENSSL)).isTrue();
        assertThat(WahaSignature.matches(KEY, BODY, OPENSSL.toUpperCase())).isTrue();
    }

    @Test
    void refusesAnythingElse() {
        byte[] tampered = "{\"event\":\"message\",\"session\":\"saha\" }".getBytes(StandardCharsets.UTF_8);

        assertThat(WahaSignature.matches(KEY, tampered, OPENSSL)).as("body changed").isFalse();
        assertThat(WahaSignature.matches("another-key", BODY, OPENSSL)).as("other key").isFalse();
        assertThat(WahaSignature.matches(KEY, BODY, null)).as("no signature").isFalse();
        assertThat(WahaSignature.matches(KEY, BODY, "")).as("empty signature").isFalse();
        assertThat(WahaSignature.matches(KEY, BODY, OPENSSL.substring(0, 64))).as("truncated").isFalse();
    }
}
