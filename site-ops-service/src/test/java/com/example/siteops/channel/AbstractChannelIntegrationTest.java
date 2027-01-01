package com.example.siteops.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.siteops.domain.Task;
import com.example.siteops.domain.TaskCommand;
import com.example.siteops.domain.TaskKind;
import com.example.siteops.service.Person;
import com.example.siteops.service.PersonDirectory;
import com.example.siteops.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.client.HttpClientErrorException;

/**
 * The channel from the signed webhook call to the queued and sent reply, with
 * only the provider itself replaced. Run on H2 and on PostgreSQL by the two
 * subclasses.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "site-ops.waha.enabled=true",
        "site-ops.waha.base-url=http://waha.test",
        "site-ops.waha.api-key=synthetic-api-key",
        "site-ops.waha.session=saha",
        "site-ops.waha.hmac-key=synthetic-webhook-key",
        "site-ops.waha.org-id=5b1f0c1e-0000-4000-8000-0000000000aa",
        "site-ops.waha.send-gap=0ms",
        // The tests drive the two workers themselves.
        "site-ops.waha.polling-enabled=false",
})
abstract class AbstractChannelIntegrationTest {

    private static final UUID ORG = UUID.fromString("5b1f0c1e-0000-4000-8000-0000000000aa");
    private static final String KEY = "synthetic-webhook-key";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private InboundProcessor processor;
    @Autowired
    private OutboundSender sender;
    @Autowired
    private PersonDirectory people;
    @Autowired
    private TaskService tasks;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ObjectMapper json;
    @MockitoBean
    private MessagingGateway gateway;

    private Person director;
    private Person engineer;
    private String engineerChat;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM outbound_message").update();
        jdbc.sql("DELETE FROM inbound_message").update();
        jdbc.sql("DELETE FROM channel_identity").update();
        director = people.add(ORG, "Proje Müdürü", randomPhone(), null);
        engineer = people.add(ORG, "Saha Mühendisi", randomPhone(), director.id());
        engineerChat = engineer.phone() + "@c.us";
        when(gateway.phoneOf(engineerChat)).thenReturn(Optional.of(engineer.phone()));
        when(gateway.sendText(anyString(), anyString(), any())).thenReturn(Optional.of("true_sent"));
    }

    // ---------- the door ----------

    @Test
    void anUnsignedCallIsRefusedAndNothingIsStored() throws Exception {
        byte[] body = message("M1", engineerChat, "işlerim");

        mvc.perform(post(WahaWebhookController.PATH).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());

        assertThat(count("inbound_message")).isZero();
    }

    @Test
    void aCallSignedWithAnotherKeyOrAnotherAlgorithmIsRefused() throws Exception {
        byte[] body = message("M1", engineerChat, "işlerim");

        mvc.perform(post(WahaWebhookController.PATH).contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Webhook-Hmac", WahaSignature.sign("another-key", body))
                        .header("X-Webhook-Hmac-Algorithm", "sha512"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(WahaWebhookController.PATH).contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Webhook-Hmac", WahaSignature.sign(KEY, body))
                        .header("X-Webhook-Hmac-Algorithm", "sha256"))
                .andExpect(status().isUnauthorized());
        byte[] tampered = message("M1", engineerChat, "ata herkese: her şeyi");
        mvc.perform(post(WahaWebhookController.PATH).contentType(MediaType.APPLICATION_JSON).content(tampered)
                        .header("X-Webhook-Hmac", WahaSignature.sign(KEY, body))
                        .header("X-Webhook-Hmac-Algorithm", "sha512"))
                .andExpect(status().isUnauthorized());

        assertThat(count("inbound_message")).isZero();
    }

    @Test
    void theSameDeliveryTwiceIsStoredOnce() throws Exception {
        deliver(message("M1", engineerChat, "işlerim")).andExpect(status().isNoContent());
        deliver(message("M1", engineerChat, "işlerim")).andExpect(status().isNoContent());

        assertThat(count("inbound_message")).isEqualTo(1);
    }

    @Test
    void whatIsNotADirectMessageToOurNumberIsAcknowledgedAndDropped() throws Exception {
        ObjectNode statusEvent = envelope("M1", engineerChat, "x");
        statusEvent.put("event", "session.status");
        ObjectNode ownMessage = envelope("M2", engineerChat, "x");
        ((ObjectNode) ownMessage.get("payload")).put("fromMe", true);
        ObjectNode otherSession = envelope("M3", engineerChat, "x");
        otherSession.put("session", "someone-else");

        deliver(json.writeValueAsBytes(statusEvent)).andExpect(status().isNoContent());
        deliver(json.writeValueAsBytes(ownMessage)).andExpect(status().isNoContent());
        deliver(json.writeValueAsBytes(otherSession)).andExpect(status().isNoContent());
        deliver(message("M4", "120363000000000000@g.us", "x")).andExpect(status().isNoContent());
        deliver(message("M5", "status@broadcast", "x")).andExpect(status().isNoContent());

        assertThat(count("inbound_message")).isZero();
    }

    @Test
    void aSignedCallThatIsNotJsonIsRejected() throws Exception {
        deliver("not json".getBytes(StandardCharsets.UTF_8)).andExpect(status().isBadRequest());
    }

    // ---------- from question to answer ----------

    @Test
    void aKnownPersonAskingForTheirWorkGetsItBackOnTheSameChat() throws Exception {
        Task waiting = tasks.assign(ORG, TaskKind.TASK, "C Blok 2. kat kolon kalıbı", null,
                director.id(), engineer.id(), null);
        Task accepted = tasks.assign(ORG, TaskKind.TASK, "Perde beton dökümü", null,
                director.id(), engineer.id(), null);
        tasks.apply(ORG, accepted.id(), new TaskCommand.Accept(engineer.id(), tasks.today().plusDays(3)));
        String due = DateTimeFormatter.ofPattern("dd.MM.yyyy").format(tasks.today().plusDays(3));

        deliver(message("ASK1", engineerChat, "İşlerim")).andExpect(status().isNoContent());
        assertThat(processor.runOnce()).isEqualTo(1);

        String reply = jdbc.sql("SELECT body FROM outbound_message").query(String.class).single();
        assertThat(reply).isEqualTo("Üzerinizdeki işler (2):\n"
                + "#" + accepted.refNo() + " Perde beton dökümü — termin " + due + "\n"
                + "#" + waiting.refNo() + " C Blok 2. kat kolon kalıbı — kabulünüzü bekliyor");
        assertThat(jdbc.sql("SELECT status FROM inbound_message").query(String.class).single()).isEqualTo("HANDLED");
        assertThat(jdbc.sql("SELECT person_id FROM inbound_message").query(UUID.class).single())
                .isEqualTo(engineer.id());

        assertThat(sender.runOnce()).isEqualTo(1);

        verify(gateway).sendText(engineerChat, reply, providerId("ASK1", engineerChat));
        assertThat(jdbc.sql("SELECT status FROM outbound_message").query(String.class).single()).isEqualTo("SENT");
        assertThat(jdbc.sql("SELECT provider_message_id FROM outbound_message").query(String.class).single())
                .isEqualTo("true_sent");
    }

    @Test
    void aLateTaskIsMarkedLate() throws Exception {
        Task task = tasks.assign(ORG, TaskKind.TASK, "İskele kontrolü", null, director.id(), engineer.id(), null);
        tasks.apply(ORG, task.id(), new TaskCommand.Accept(engineer.id(), tasks.today()));
        jdbc.sql("UPDATE task SET due_date = :d WHERE id = :id")
                .param("d", tasks.today().minusDays(2)).param("id", task.id()).update();

        deliver(message("ASK1", engineerChat, "islerim")).andExpect(status().isNoContent());
        processor.runOnce();

        assertThat(jdbc.sql("SELECT body FROM outbound_message").query(String.class).single())
                .endsWith("(GECİKTİ)");
    }

    @Test
    void someoneWithNothingOpenIsToldSoAndOtherWordsGetAShortNote() throws Exception {
        deliver(message("ASK1", engineerChat, "ISLERIM")).andExpect(status().isNoContent());
        deliver(message("ASK2", engineerChat, "merhaba, nasılsınız")).andExpect(status().isNoContent());
        processor.runOnce();

        assertThat(jdbc.sql("SELECT body FROM outbound_message ORDER BY created_at, dedupe_key")
                .query(String.class).list())
                .containsExactlyInAnyOrder(
                        "Üzerinizde bekleyen iş yok.",
                        "Anlayamadım. Neler yapabileceğinizi görmek için *menü* yazın.\n"
                                + "Bunu *talep* olarak yöneticiye iletmemi isterseniz bu mesajı yanıtlayıp *evet* yazın.");
    }

    @Test
    void anotherPersonsWorkIsNeverShown() throws Exception {
        tasks.assign(ORG, TaskKind.TASK, "Müdürün kendi işi", null, director.id(), director.id(), null);

        deliver(message("ASK1", engineerChat, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();

        assertThat(jdbc.sql("SELECT body FROM outbound_message").query(String.class).single())
                .isEqualTo("Üzerinizde bekleyen iş yok.");
    }

    // ---------- who is writing ----------

    @Test
    void aStrangerGetsNoAnswer() throws Exception {
        String strangerChat = "905559990000@c.us";
        when(gateway.phoneOf(strangerChat)).thenReturn(Optional.of("905559990000"));

        deliver(message("S1", strangerChat, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();
        sender.runOnce();

        assertThat(jdbc.sql("SELECT status FROM inbound_message").query(String.class).single())
                .isEqualTo("UNKNOWN_SENDER");
        assertThat(count("outbound_message")).isZero();
        verify(gateway, never()).sendText(anyString(), anyString(), any());
    }

    @Test
    void someoneWhoHasLeftIsAStranger() throws Exception {
        people.setActive(ORG, engineer.id(), false);

        deliver(message("S1", engineerChat, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();

        assertThat(jdbc.sql("SELECT status FROM inbound_message").query(String.class).single())
                .isEqualTo("UNKNOWN_SENDER");
        assertThat(count("outbound_message")).isZero();
        assertThat(count("channel_identity")).isZero();
    }

    @Test
    void aHiddenAddressIsLookedUpOnceAndThenRemembered() throws Exception {
        String hidden = "111222333444555@lid";
        when(gateway.phoneOf(hidden)).thenReturn(Optional.of(engineer.phone()));

        deliver(message("H1", hidden, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();
        deliver(message("H2", hidden, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();

        verify(gateway, times(1)).phoneOf(hidden);
        assertThat(count("outbound_message")).isEqualTo(2);
        assertThat(jdbc.sql("SELECT COUNT(DISTINCT person_id) FROM inbound_message WHERE status = 'HANDLED'")
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void aMemoryMadeFromAnOldPhoneNumberIsNotHonoured() throws Exception {
        String hidden = "999888777666555@lid";
        when(gateway.phoneOf(hidden)).thenReturn(Optional.of(engineer.phone()));
        deliver(message("H1", hidden, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();
        assertThat(count("channel_identity")).isEqualTo(1);

        // The directory now says the engineer is on another number; the old
        // WhatsApp account must stop being the engineer.
        jdbc.sql("UPDATE person SET phone = :p WHERE id = :id")
                .param("p", randomPhone()).param("id", engineer.id()).update();
        deliver(message("H2", hidden, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();

        assertThat(jdbc.sql("SELECT status FROM inbound_message WHERE provider_message_id = :id")
                .param("id", providerId("H2", hidden)).query(String.class).single())
                .isEqualTo("UNKNOWN_SENDER");
        assertThat(count("channel_identity")).isZero();
        assertThat(count("outbound_message")).as("only the first message was answered").isEqualTo(1);
    }

    @Test
    void aForeignNumberThatLooksLikeALocalOneIsNotSomebodyElse() throws Exception {
        // 5016223344 is a complete number in another country. Completing it
        // the way a hand-typed Turkish mobile is completed would turn it into
        // the victim's 905016223344.
        String victimPhone = "9050" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        Person victim = people.add(ORG, "Kurban", victimPhone, director.id());
        String foreignDigits = victimPhone.substring(2);
        String foreignChat = foreignDigits + "@c.us";
        when(gateway.phoneOf(foreignChat)).thenReturn(Optional.of(foreignDigits));

        deliver(message("X1", foreignChat, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();

        assertThat(jdbc.sql("SELECT status FROM inbound_message").query(String.class).single())
                .isEqualTo("UNKNOWN_SENDER");
        assertThat(count("outbound_message")).isZero();
        assertThat(count("channel_identity")).isZero();
        assertThat(people.findByInternationalPhone(ORG, victimPhone)).map(Person::id).contains(victim.id());
    }

    @Test
    void aPersonRegisteredWithAForeignNumberIsRecognisedAndTheLookalikeIsNot() throws Exception {
        String national = "50" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        Person abroad = people.add(ORG, "Yurt Dışı Danışman", "+" + national, director.id());
        assertThat(abroad.phone()).as("stored as written, not completed with 90").isEqualTo(national);
        String realChat = national + "@c.us";
        String lookalikeChat = "90" + national + "@c.us";
        when(gateway.phoneOf(realChat)).thenReturn(Optional.of(national));
        when(gateway.phoneOf(lookalikeChat)).thenReturn(Optional.of("90" + national));

        deliver(message("A1", realChat, "işlerim")).andExpect(status().isNoContent());
        deliver(message("A2", lookalikeChat, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();

        assertThat(jdbc.sql("SELECT status FROM inbound_message WHERE chat_id = :c")
                .param("c", realChat).query(String.class).single()).isEqualTo("HANDLED");
        assertThat(jdbc.sql("SELECT person_id FROM inbound_message WHERE chat_id = :c")
                .param("c", realChat).query(UUID.class).single()).isEqualTo(abroad.id());
        assertThat(jdbc.sql("SELECT status FROM inbound_message WHERE chat_id = :c")
                .param("c", lookalikeChat).query(String.class).single()).isEqualTo("UNKNOWN_SENDER");
        assertThat(count("outbound_message")).isEqualTo(1);
    }

    @Test
    void anOversizedCallIsCutOffAtTheLimit() throws Exception {
        byte[] huge = new byte[WahaWebhookController.MAX_BODY_BYTES + 1];
        java.util.Arrays.fill(huge, (byte) ' ');

        deliver(huge).andExpect(status().isPayloadTooLarge());

        assertThat(count("inbound_message")).isZero();
    }

    // ---------- when something is down ----------

    @Test
    void aProviderOutageWhileFindingTheSenderKeepsTheMessageForLater() throws Exception {
        String hidden = "123123123123123@lid";
        when(gateway.phoneOf(hidden)).thenThrow(HttpClientErrorException.create(
                HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY,
                "{\"message\":\"synthetic-private-detail 905001112233\"}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));

        deliver(message("O1", hidden, "işlerim")).andExpect(status().isNoContent());
        assertThat(processor.runOnce()).isEqualTo(1);

        assertThat(jdbc.sql("SELECT status FROM inbound_message").query(String.class).single())
                .as("not written off as a stranger").isEqualTo("NEW");
        assertThat(jdbc.sql("SELECT attempts FROM inbound_message").query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT next_attempt_at FROM inbound_message").query(OffsetDateTime.class).single())
                .isAfter(OffsetDateTime.now());
        assertThat(processor.runOnce()).as("waits before the next try").isZero();
        assertThat(jdbc.sql("SELECT last_error FROM inbound_message").query(String.class).single())
                .as("kind and status only, nothing the provider said").isEqualTo("NotFound http=404");
    }

    @Test
    void aFailedSendStaysQueuedAndIsNotHammered() throws Exception {
        when(gateway.sendText(anyString(), anyString(), any())).thenThrow(HttpClientErrorException.create(
                HttpStatus.BAD_REQUEST, "Bad Request", HttpHeaders.EMPTY,
                "synthetic-private-message".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
        deliver(message("F1", engineerChat, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();

        assertThat(sender.runOnce()).isZero();
        assertThat(sender.runOnce()).isZero();

        verify(gateway, times(1)).sendText(anyString(), anyString(), any());
        assertThat(jdbc.sql("SELECT status FROM outbound_message").query(String.class).single()).isEqualTo("PENDING");
        assertThat(jdbc.sql("SELECT attempts FROM outbound_message").query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT last_error FROM outbound_message").query(String.class).single())
                .as("kind and status only, nothing the provider said").isEqualTo("BadRequest http=400");
    }

    @Test
    void handlingTheSameMessageAgainDoesNotQueueASecondAnswer() throws Exception {
        deliver(message("D1", engineerChat, "işlerim")).andExpect(status().isNoContent());
        processor.runOnce();
        // As after a crash right before the message was marked handled.
        jdbc.sql("UPDATE inbound_message SET status = 'NEW'").update();
        processor.runOnce();

        assertThat(count("outbound_message")).isEqualTo(1);
        assertThat(jdbc.sql("SELECT status FROM inbound_message").query(String.class).single()).isEqualTo("HANDLED");
    }

    // ---------- helpers ----------

    private ResultActions deliver(byte[] body) throws Exception {
        return mvc.perform(post(WahaWebhookController.PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .header("X-Webhook-Hmac", WahaSignature.sign(KEY, body))
                .header("X-Webhook-Hmac-Algorithm", "sha512"));
    }

    private byte[] message(String id, String from, String text) throws Exception {
        return json.writeValueAsBytes(envelope(id, from, text));
    }

    /** The shape WAHA posts for an incoming message. */
    private ObjectNode envelope(String id, String from, String text) {
        ObjectNode event = json.createObjectNode();
        event.put("id", "evt_" + id);
        event.put("timestamp", 1798800000000L);
        event.put("event", "message");
        event.put("session", "saha");
        event.putObject("me").put("id", "900000000000@c.us").put("pushName", "Saha Hattı");
        ObjectNode payload = event.putObject("payload");
        payload.put("id", providerId(id, from));
        payload.put("timestamp", 1798800000L);
        payload.put("from", from);
        payload.put("fromMe", false);
        payload.put("to", "900000000000@c.us");
        payload.put("body", text);
        payload.put("hasMedia", false);
        event.put("engine", "GOWS");
        return event;
    }

    private static String providerId(String id, String from) {
        return "false_" + from + "_" + id;
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }

    private static String randomPhone() {
        return "9053" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
    }
}
