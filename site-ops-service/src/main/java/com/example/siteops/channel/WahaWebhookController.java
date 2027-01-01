package com.example.siteops.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Where WAHA delivers what arrives on the WhatsApp number.
 *
 * <p>The signature is the only thing that lets a call in: no key configured
 * means the endpoint is closed, not open. The call does one thing — store the
 * message — and answers; understanding it happens later, from storage.
 *
 * <p>There is deliberately no check on the timestamp header: the signature
 * covers the body only, so that header proves nothing. A replayed call is
 * harmless instead, because a message id is stored once.
 */
@RestController
public class WahaWebhookController {

    public static final String PATH = "/internal/channel/waha/webhook";
    static final int MAX_BODY_BYTES = 256 * 1024;
    private static final Logger log = LoggerFactory.getLogger(WahaWebhookController.class);

    private final WahaProperties properties;
    private final InboundStore inbound;
    private final ObjectMapper json;
    private final Clock clock;

    public WahaWebhookController(WahaProperties properties, InboundStore inbound, ObjectMapper json, Clock clock) {
        this.properties = properties;
        this.inbound = inbound;
        this.json = json;
        this.clock = clock;
    }

    @PostMapping(PATH)
    public ResponseEntity<Void> receive(
            HttpServletRequest request,
            @RequestHeader(value = "X-Webhook-Hmac", required = false) String signature,
            @RequestHeader(value = "X-Webhook-Hmac-Algorithm", required = false) String algorithm)
            throws IOException {
        // Everything that can be refused without touching the body is refused
        // first: the caller is not authenticated yet.
        if (!properties.enabled() || properties.hmacKey() == null || properties.hmacKey().isBlank()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        if (signature == null || !WahaSignature.ALGORITHM_HEADER_VALUE.equalsIgnoreCase(algorithm)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        }
        // The declared length can be absent or untrue (chunked transfer), so
        // the read itself stops one byte past the limit.
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        }
        if (body.length == 0 || !WahaSignature.matches(properties.hmacKey(), body, signature)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        JsonNode event;
        try {
            event = json.readTree(body);
        } catch (IOException e) {
            return ResponseEntity.badRequest().build();
        }
        if (event == null || !event.isObject()) {
            return ResponseEntity.badRequest().build();
        }
        if (!"message".equals(event.path("event").asText())
                || !properties.session().equals(event.path("session").asText())) {
            // Other events and other sessions are not ours to store; say so
            // with success, otherwise WAHA keeps retrying them.
            return ResponseEntity.noContent().build();
        }

        JsonNode payload = event.path("payload");
        String chatId = payload.path("from").asText("");
        if (payload.path("fromMe").asBoolean(false) || !isDirectChat(chatId)) {
            return ResponseEntity.noContent().build();
        }
        String messageId = payload.path("id").asText("");
        if (messageId.isBlank() || messageId.length() > 200 || chatId.length() > 100) {
            return ResponseEntity.badRequest().build();
        }

        JsonNode media = payload.path("media");
        boolean stored = inbound.insertIfNew(
                messageId,
                chatId,
                text(payload.path("body")),
                limited(text(media.path("url")), 1000),
                limited(text(media.path("mimetype")), 100),
                payload.path("hasMedia").asBoolean(false),
                limited(text(payload.path("replyTo").path("id")), 200),
                sentAt(payload));
        if (!stored) {
            log.debug("duplicate delivery ignored");
        }
        return ResponseEntity.noContent().build();
    }

    /** One person writing to the number. Groups, broadcasts and channels are not handled. */
    private static boolean isDirectChat(String chatId) {
        return chatId.endsWith("@c.us") || chatId.endsWith("@lid");
    }

    private Instant sentAt(JsonNode payload) {
        long seconds = payload.path("timestamp").asLong(0);
        return seconds > 0 ? Instant.ofEpochSecond(seconds) : clock.instant();
    }

    private static String text(JsonNode node) {
        return node.isTextual() && !node.asText().isEmpty() ? node.asText() : null;
    }

    private static String limited(String value, int max) {
        return value == null || value.length() <= max ? value : null;
    }
}
