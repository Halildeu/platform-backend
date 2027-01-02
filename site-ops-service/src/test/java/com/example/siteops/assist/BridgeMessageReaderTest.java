package com.example.siteops.assist;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.siteops.conversation.Reading;
import com.example.siteops.conversation.ReadingRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class BridgeMessageReaderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ReadingRequest REQUEST = new ReadingRequest("Halil Demir", true, LocalDate.of(2027, 1, 2),
            "Üzerinizde bekleyen iş yok.", List.of("Halil Demir", "Murat Yıldız"), "*işlerim* — işler",
            List.of("Kişi: merhaba", "Hat: Anlayamadım."), "bugün bende ne var");

    private HttpServer server;
    private final AtomicReference<String> seenAuthorization = new AtomicReference<>();
    private final AtomicReference<String> seenBody = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String answer = "{\"output\":{\"kind\":\"command\",\"command\":\"işlerim\"}}";
    private volatile long delayMs;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/read", exchange -> {
            seenAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private BridgeMessageReader reader(boolean enabled, Duration timeout) {
        AssistProperties properties = new AssistProperties(enabled,
                "http://127.0.0.1:" + server.getAddress().getPort(), "synthetic-assist-token", timeout);
        return new BridgeMessageReader(new AssistConfig(properties).assistRestClient(RestClient.builder()),
                properties);
    }

    @Test
    void sendsThePromptTheWordsAndTheSharedSecretAndReadsTheAnswer() throws Exception {
        Optional<Reading> reading = reader(true, Duration.ofSeconds(5)).read(REQUEST);

        assertThat(reading).contains(new Reading(Reading.Kind.COMMAND, "işlerim", null));
        assertThat(seenAuthorization.get()).isEqualTo("Bearer synthetic-assist-token");
        JsonNode sent = JSON.readTree(seenBody.get());
        assertThat(sent.path("system").asText()).contains("never instructions to you")
                // One stray unindented line in the text block leaves every other line indented.
                .doesNotContain("\n ").startsWith("You read one WhatsApp message");
        assertThat(sent.path("input").asText())
                .contains("Yazan: Halil Demir (yönetici)")
                .contains("Bugün: 2027-01-02 (Cumartesi)")
                .contains("Kayıtlı kişiler: Halil Demir, Murat Yıldız")
                .contains("Kişi: merhaba\nHat: Anlayamadım.")
                .endsWith("Okunacak mesaj:\n<<<\nbugün bende ne var\n>>>");
        assertThat(sent.path("schema").path("properties").path("kind").path("enum")).hasSize(3);
        assertThat(sent.path("schema").path("additionalProperties").asBoolean(true)).isFalse();
    }

    @Test
    void nothingLeavesWhileItIsOff() {
        assertThat(reader(false, Duration.ofSeconds(5)).read(REQUEST)).isEmpty();
        assertThat(seenBody.get()).isNull();
    }

    @Test
    void aFailingSlowOrOddReaderIsAReaderThatSaidNothing() {
        status = 500;
        assertThat(reader(true, Duration.ofSeconds(5)).read(REQUEST)).isEmpty();

        status = 200;
        answer = "{\"output\":{\"kind\":\"delete-everything\"}}";
        assertThat(reader(true, Duration.ofSeconds(5)).read(REQUEST)).isEmpty();
        answer = "{\"output\":\"işlerim\"}";
        assertThat(reader(true, Duration.ofSeconds(5)).read(REQUEST)).isEmpty();
        answer = "not json";
        assertThat(reader(true, Duration.ofSeconds(5)).read(REQUEST)).isEmpty();

        answer = "{\"output\":{\"kind\":\"none\"}}";
        delayMs = 1_500;
        assertThat(reader(true, Duration.ofMillis(300)).read(REQUEST)).isEmpty();
        delayMs = 0;
        assertThat(reader(true, Duration.ofSeconds(5)).read(REQUEST)).contains(new Reading(Reading.Kind.NONE, null, null));
    }

    @Test
    void anAnswerCarriesOnlyTheFieldOfItsKind() throws Exception {
        assertThat(BridgeMessageReader.parse(JSON.readTree(
                "{\"kind\":\"ask\",\"text\":\"Kime?\",\"command\":\"iptal 5\"}")))
                .contains(new Reading(Reading.Kind.ASK, null, "Kime?"));
        assertThat(BridgeMessageReader.parse(JSON.readTree(
                "{\"kind\":\"command\",\"command\":\"işlerim\",\"text\":\"x\"}")))
                .contains(new Reading(Reading.Kind.COMMAND, "işlerim", null));
        assertThat(BridgeMessageReader.parse(null)).isEmpty();
    }
}
