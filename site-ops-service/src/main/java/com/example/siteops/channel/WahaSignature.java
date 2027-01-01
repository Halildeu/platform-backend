package com.example.siteops.channel;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * WAHA signs each webhook call: hex HMAC-SHA512 of the raw request body with
 * a shared key, in the X-Webhook-Hmac header.
 */
final class WahaSignature {

    static final String ALGORITHM_HEADER_VALUE = "sha512";
    private static final String JCA_NAME = "HmacSHA512";

    private WahaSignature() {
    }

    static String sign(String key, byte[] body) {
        try {
            Mac mac = Mac.getInstance(JCA_NAME);
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), JCA_NAME));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA512 unavailable", e);
        }
    }

    /** Constant-time comparison; a missing or malformed signature simply does not match. */
    static boolean matches(String key, byte[] body, String presentedHex) {
        if (presentedHex == null) {
            return false;
        }
        byte[] expected = sign(key, body).getBytes(StandardCharsets.US_ASCII);
        byte[] presented = presentedHex.strip().toLowerCase(java.util.Locale.ROOT)
                .getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, presented);
    }
}
