package com.example.siteops.channel;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/** Talks to WAHA's HTTP API. */
@Component
public class WahaGateway implements MessagingGateway {

    private static final String DIRECT_CHAT_SUFFIX = "@c.us";

    private final RestClient client;
    private final WahaProperties properties;

    public WahaGateway(@Qualifier("wahaRestClient") RestClient client, WahaProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    @Override
    public Optional<String> sendText(String chatId, String text, String replyToMessageId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("session", properties.session());
        body.put("chatId", chatId);
        body.put("text", text);
        if (replyToMessageId != null) {
            body.put("reply_to", replyToMessageId);
        }
        JsonNode response = client.post()
                .uri("/api/sendText")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        return messageId(response);
    }

    @Override
    public Optional<String> phoneOf(String chatId) {
        if (chatId.endsWith(DIRECT_CHAT_SUFFIX)) {
            return digits(chatId);
        }
        JsonNode response;
        try {
            response = client.get()
                    .uri("/api/{session}/lids/{lid}", properties.session(), chatId)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
                return Optional.empty();
            }
            throw e;
        }
        if (response == null || !response.path("pn").isTextual()) {
            return Optional.empty();
        }
        return digits(response.path("pn").asText());
    }

    /** The id comes back as a plain string or as an object, depending on the engine. */
    private static Optional<String> messageId(JsonNode response) {
        if (response == null) {
            return Optional.empty();
        }
        JsonNode id = response.path("id");
        if (id.isTextual() && !id.asText().isBlank()) {
            return Optional.of(id.asText());
        }
        JsonNode serialized = id.path("_serialized");
        if (serialized.isTextual() && !serialized.asText().isBlank()) {
            return Optional.of(serialized.asText());
        }
        return Optional.empty();
    }

    private static Optional<String> digits(String address) {
        int at = address.indexOf('@');
        String user = at < 0 ? address : address.substring(0, at);
        return user.matches("[0-9]{10,15}") ? Optional.of(user) : Optional.empty();
    }
}
