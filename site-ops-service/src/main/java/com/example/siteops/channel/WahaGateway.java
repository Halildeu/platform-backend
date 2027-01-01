package com.example.siteops.channel;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.InputStream;
import java.net.URI;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/** Talks to WAHA's HTTP API. */
@Component
public class WahaGateway implements MessagingGateway {

    private static final String DIRECT_CHAT_SUFFIX = "@c.us";
    /** Where the gateway serves what it downloaded; nothing is fetched from anywhere else. */
    private static final String FILES_PATH = "/api/files/";
    /** A phone photo is a few hundred kilobytes; anything far beyond that is not one. */
    static final int MAX_PICTURE_BYTES = 5 * 1024 * 1024;
    private static final byte[] JPEG_START = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] PNG_START = {(byte) 0x89, 'P', 'N', 'G'};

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

    /**
     * Asks the gateway to download one message's picture and hands the bytes
     * over. The gateway answers with a link to its own file store; only the
     * path of that link is used, against the gateway address configured here,
     * so the bytes can come from nowhere else. The content is never opened:
     * the declared type and the first bytes have to say JPEG or PNG, and that
     * is all that is looked at.
     */
    @Override
    public Optional<ReceivedPicture> fetchPicture(PictureRef picture) {
        JsonNode message;
        try {
            message = client.get()
                    .uri("/api/{session}/chats/{chatId}/messages/{messageId}?downloadMedia=true",
                            properties.session(), picture.chatId(), picture.providerMessageId())
                    .retrieve()
                    .body(JsonNode.class);
        } catch (HttpClientErrorException.NotFound e) {
            // The gateway no longer has the message; asking again will not bring it back.
            return Optional.empty();
        }
        JsonNode media = message == null ? null : message.get("media");
        if (media == null || !media.path("url").isTextual() || media.path("url").asText().isBlank()) {
            return Optional.empty();
        }
        String mimeType = baseType(media.path("mimetype").asText(""));
        if (!mimeType.equals("image/jpeg") && !mimeType.equals("image/png")) {
            return Optional.empty();
        }
        URI link = URI.create(media.path("url").asText());
        String path = link.getRawPath();
        if (path == null || !path.startsWith(FILES_PATH) || path.contains("..")) {
            throw new IllegalStateException("provider answered with a file link outside its file store");
        }
        URI target = URI.create(stripTrailingSlash(properties.baseUrl()) + path
                + (link.getRawQuery() == null ? "" : "?" + link.getRawQuery()));
        byte[] bytes = client.get().uri(target).exchange((request, response) -> {
            if (response.getStatusCode().isError()) {
                throw new IllegalStateException("file store answered http=" + response.getStatusCode().value());
            }
            try (InputStream in = response.getBody()) {
                return in.readNBytes(MAX_PICTURE_BYTES + 1);
            }
        });
        if (bytes == null || bytes.length > MAX_PICTURE_BYTES || !startsAsDeclared(bytes, mimeType)) {
            return Optional.empty();
        }
        return Optional.of(new ReceivedPicture(bytes, mimeType));
    }

    @Override
    public Optional<String> sendPicture(String chatId, ReceivedPicture picture, String caption) {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("mimetype", picture.mimeType());
        file.put("filename", picture.mimeType().equals("image/png") ? "foto.png" : "foto.jpg");
        file.put("data", Base64.getEncoder().encodeToString(picture.bytes()));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("session", properties.session());
        body.put("chatId", chatId);
        body.put("file", file);
        body.put("caption", caption);
        JsonNode response = client.post()
                .uri("/api/sendImage")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        return messageId(response);
    }

    private static String baseType(String mimeType) {
        int semicolon = mimeType.indexOf(';');
        return (semicolon < 0 ? mimeType : mimeType.substring(0, semicolon)).strip().toLowerCase(Locale.ROOT);
    }

    private static boolean startsAsDeclared(byte[] bytes, String mimeType) {
        byte[] start = mimeType.equals("image/png") ? PNG_START : JPEG_START;
        if (bytes.length < start.length) {
            return false;
        }
        for (int i = 0; i < start.length; i++) {
            if (bytes[i] != start[i]) {
                return false;
            }
        }
        return true;
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    @Override
    public Optional<String> phoneOf(String chatId) {
        if (chatId.endsWith(DIRECT_CHAT_SUFFIX)) {
            return digits(chatId);
        }
        // "Unknown" is only what the provider says in so many words: a
        // successful answer whose pn is null. Any error status, 404 included,
        // may just as well be a missing session or a wrong address, so it is
        // raised and the message is tried again instead of being written off.
        JsonNode response = client.get()
                .uri("/api/{session}/lids/{lid}", properties.session(), chatId)
                .retrieve()
                .body(JsonNode.class);
        if (response == null || !response.has("pn")) {
            throw new IllegalStateException("provider answer has no pn field");
        }
        JsonNode pn = response.get("pn");
        if (pn.isNull()) {
            return Optional.empty();
        }
        if (!pn.isTextual()) {
            throw new IllegalStateException("provider answer has an unexpected pn field");
        }
        return digits(pn.asText());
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
