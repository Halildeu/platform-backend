package com.example.siteops.assist;

import com.example.siteops.conversation.MessageReader;
import com.example.siteops.conversation.Reading;
import com.example.siteops.conversation.ReadingRequest;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Asks the reader over HTTP. The reader has no tools and sees one message at
 * a time; whatever it answers is only a reading. Any failure is the same as
 * no answer: the line then replies as it would without a reader.
 */
@Component
public class BridgeMessageReader implements MessageReader {

    private static final Logger log = LoggerFactory.getLogger(BridgeMessageReader.class);

    private final RestClient client;
    private final AssistProperties properties;

    public BridgeMessageReader(@Qualifier("assistRestClient") RestClient client, AssistProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    @Override
    public Optional<Reading> read(ReadingRequest request) {
        if (!properties.enabled()) {
            return Optional.empty();
        }
        try {
            JsonNode answer = client.post()
                    .uri("/v1/read")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "system", AssistPrompt.SYSTEM,
                            "input", AssistPrompt.input(request),
                            "schema", AssistPrompt.SCHEMA))
                    .retrieve()
                    .body(JsonNode.class);
            return parse(answer == null ? null : answer.path("output"));
        } catch (RuntimeException e) {
            // Never the message text: it is somebody's conversation.
            log.warn("reader did not answer: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    static Optional<Reading> parse(JsonNode output) {
        if (output == null || !output.isObject()) {
            return Optional.empty();
        }
        String command = output.path("command").isTextual() ? output.path("command").asText() : null;
        String text = output.path("text").isTextual() ? output.path("text").asText() : null;
        return switch (output.path("kind").asText("")) {
            case "command" -> Optional.of(new Reading(Reading.Kind.COMMAND, command, null));
            case "ask" -> Optional.of(new Reading(Reading.Kind.ASK, null, text));
            case "none" -> Optional.of(new Reading(Reading.Kind.NONE, null, null));
            default -> Optional.empty();
        };
    }
}
