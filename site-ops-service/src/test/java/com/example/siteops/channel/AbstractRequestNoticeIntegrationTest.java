package com.example.siteops.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.siteops.domain.Task;
import com.example.siteops.domain.TaskStatus;
import com.example.siteops.service.Person;
import com.example.siteops.service.PersonDirectory;
import com.example.siteops.service.RequestStore;
import com.example.siteops.service.SupportRequest;
import com.example.siteops.service.TaskRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Word back to a number outside the directory about the request it left:
 * opened (with the request's number), taken up, solved or closed. What such
 * a number is told names nobody and no task. Off unless switched on; the
 * desk suite covers the line staying silent. Run on H2 and on PostgreSQL by
 * the two subclasses.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "site-ops.waha.enabled=true",
        "site-ops.waha.base-url=http://waha.test",
        "site-ops.waha.api-key=synthetic-api-key",
        "site-ops.waha.session=saha",
        "site-ops.waha.hmac-key=synthetic-webhook-key",
        "site-ops.waha.org-id=5b1f0c1e-0000-4000-8000-0000000000ae",
        "site-ops.waha.send-gap=0ms",
        "site-ops.waha.polling-enabled=false",
        "site-ops.requests.accept-unregistered=true",
        "site-ops.requests.answer-unregistered=true",
})
abstract class AbstractRequestNoticeIntegrationTest {

    private static final UUID ORG = UUID.fromString("5b1f0c1e-0000-4000-8000-0000000000ae");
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
    private TaskRepository taskRepository;
    @Autowired
    private RequestStore requests;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ObjectMapper json;

    @MockitoBean
    private MessagingGateway gateway;

    private final AtomicInteger sequence = new AtomicInteger();
    private Person director;
    private Person engineer;
    private Person foreman;
    private String strangerChat;
    private String strangerPhone;
    private long tasksBefore;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM outbound_message").update();
        jdbc.sql("DELETE FROM inbound_message").update();
        jdbc.sql("DELETE FROM channel_identity").update();
        jdbc.sql("DELETE FROM support_request WHERE org_id = :org").param("org", ORG).update();
        jdbc.sql("UPDATE person SET active = FALSE").update();
        director = person("Halil Demir", null);
        engineer = person("Murat Kaya", director.id());
        foreman = person("Murat Yıldız", engineer.id());
        people.setAdmin(ORG, director.id(), true);
        strangerPhone = "9054" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        strangerChat = strangerPhone + "@c.us";
        when(gateway.phoneOf(strangerChat)).thenReturn(Optional.of(strangerPhone));
        AtomicInteger sent = new AtomicInteger();
        when(gateway.sendText(anyString(), anyString(), any())).thenAnswer(call ->
                Optional.of("true_" + call.getArgument(0) + "_3EB0" + String.format("%08d", sent.incrementAndGet())));
        tasksBefore = count("task");
    }

    @Test
    void aNumberOutsideTheDirectoryHearsThatItsRequestWasOpenedTakenUpAndSolved() throws Exception {
        stranger("Şantiye girişinde su borusu patladı");
        long no = onlyOpen().refNo();
        String opened = "Destek talebiniz açılmıştır. Talep numaranız: *T" + no + "*\n"
                + "İşleme alındığında ve çözüldüğünde size bilgi verilecektir.";
        assertThat(toStranger()).containsExactly(opened);
        // It answers what they wrote, and it is really sent.
        assertThat(jdbc.sql("SELECT reply_to_provider_id FROM outbound_message WHERE chat_id = :chat")
                .param("chat", strangerChat).query(String.class).single()).isEqualTo("false_" + strangerChat + "_N1");
        sender.runOnce();
        verify(gateway).sendText(eq(strangerChat), eq(opened), eq("false_" + strangerChat + "_N1"));

        // More words right after are the same request: they are not told again.
        stranger("Acil, su basıyor");
        assertThat(toStranger()).hasSize(1);

        say(director, "talep ata T" + no + " Murat Yıldız, yarın");
        assertThat(toStranger()).hasSize(2).last()
                .isEqualTo("Talebiniz *T" + no + "* işleme alındı. Çözüldüğünde size bilgi verilecektir.");

        Task task = onlyTask();
        say(foreman, "kabul yarın");
        photo(foreman, "yaptım");
        assertThat(toStranger()).hasSize(2);
        say(director, "onay");

        assertThat(taskRepository.find(ORG, task.id()).orElseThrow().status()).isEqualTo(TaskStatus.CLOSED);
        assertThat(toStranger()).hasSize(3).last().isEqualTo("Talebiniz *T" + no + "* çözüldü. İyi günler dileriz.");
        sender.runOnce();
        verify(gateway).sendText(eq(strangerChat), startsWith("Talebiniz *T" + no + "* çözüldü."), any());
        // Nobody's name, no task number, nothing of what was written inside.
        assertThat(String.join("\n", toStranger())).doesNotContain("Murat").doesNotContain("Halil")
                .doesNotContain("#").doesNotContain("Termin").doesNotContain("kabul");
        // Such a message belongs to no person.
        assertThat(count("outbound_message WHERE chat_id = '" + strangerChat + "' AND person_id IS NOT NULL")).isZero();
    }

    @Test
    void aRequestClosedWithoutWorkIsSaidSoOnce() throws Exception {
        stranger("Yanlış numara oldu galiba, kusura bakmayın");
        long no = onlyOpen().refNo();

        say(director, "talep kapat " + no);
        say(director, "talep kapat " + no);

        assertThat(toStranger()).hasSize(2).last().isEqualTo("Talebiniz *T" + no + "* değerlendirildi ve kapatıldı.");
    }

    @Test
    void theLineCannotBeMadeToTalkWithoutLeavingARequest() throws Exception {
        stranger("ok");
        ObjectNode voice = envelope(next(), strangerChat, null);
        ((ObjectNode) voice.get("payload")).put("hasMedia", true);
        ((ObjectNode) voice.get("payload")).putObject("media").putNull("url").put("mimetype", "audio/ogg");
        deliver(voice);
        processor.runOnce();
        assertThat(toStranger()).isEmpty();

        for (int i = 1; i <= 6; i++) {
            stranger("Talep numara " + i + " için yazıyorum");
            // Each one written long after the one before, so they do not join.
            jdbc.sql("UPDATE support_request SET updated_at = :then WHERE org_id = :org")
                    .param("then", java.time.OffsetDateTime.now().minusHours(2)).param("org", ORG).update();
        }

        // Three open requests is all one number can have; past that it hears nothing more.
        assertThat(requests.countOpen(ORG)).isEqualTo(3);
        assertThat(toStranger()).hasSize(3).allMatch(text -> text.startsWith("Destek talebiniz açılmıştır."));
    }

    @Test
    void somebodyInTheDirectoryIsAnsweredAsAPersonAsBefore() throws Exception {
        say(foreman, "talep Vinç operatörü gelmedi");
        long no = onlyOpen().refNo();
        say(director, "talep ata " + no + " Murat Kaya, yarın");

        assertThat(count("outbound_message WHERE person_id IS NULL")).isZero();
        assertThat(allTo(foreman)).containsExactly(
                "Destek talebiniz açılmıştır. Talep numaranız: *T" + no + "*\n"
                        + "İşleme alındığında ve çözüldüğünde size bilgi verilecektir.",
                "Talebiniz *T" + no + "* Murat Kaya adlı kişiye verildi. Hedef tarih: "
                        + java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy")
                                .format(java.time.LocalDate.now(java.time.ZoneId.of("Europe/Istanbul")).plusDays(1)));
    }

    // ---------- helpers ----------

    private List<String> toStranger() {
        return jdbc.sql("SELECT body FROM outbound_message WHERE chat_id = :chat ORDER BY created_at, dedupe_key")
                .param("chat", strangerChat).query(String.class).list();
    }

    private SupportRequest onlyOpen() {
        List<SupportRequest> open = requests.findOpen(ORG);
        assertThat(open).hasSize(1);
        return open.get(0);
    }

    private Task onlyTask() {
        List<UUID> ids = jdbc.sql("SELECT id FROM task ORDER BY created_at DESC, ref_no DESC LIMIT :n")
                .param("n", count("task") - tasksBefore).query(UUID.class).list();
        assertThat(ids).hasSize(1);
        return taskRepository.find(ORG, ids.get(0)).orElseThrow();
    }

    private Person person(String name, UUID managerId) {
        Person person = people.add(ORG, name,
                "9053" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000)), managerId);
        when(gateway.phoneOf(person.phone() + "@c.us")).thenReturn(Optional.of(person.phone()));
        return person;
    }

    private void say(Person who, String text) throws Exception {
        deliver(envelope(next(), who.phone() + "@c.us", text));
        processor.runOnce();
    }

    private void stranger(String text) throws Exception {
        deliver(envelope(next(), strangerChat, text));
        processor.runOnce();
    }

    private void photo(Person who, String caption) throws Exception {
        ObjectNode event = envelope(next(), who.phone() + "@c.us", caption);
        ObjectNode payload = (ObjectNode) event.get("payload");
        payload.put("hasMedia", true);
        payload.putObject("media").putNull("url").put("mimetype", "image/jpeg");
        deliver(event);
        processor.runOnce();
    }

    private String next() {
        return "N" + sequence.incrementAndGet();
    }

    private void deliver(ObjectNode event) throws Exception {
        byte[] body = json.writeValueAsBytes(event);
        mvc.perform(post(WahaWebhookController.PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                        .header("X-Webhook-Hmac", WahaSignature.sign(KEY, body))
                        .header("X-Webhook-Hmac-Algorithm", "sha512"))
                .andExpect(status().isNoContent());
    }

    private ObjectNode envelope(String id, String from, String text) {
        ObjectNode event = json.createObjectNode();
        event.put("id", "evt_" + id);
        event.put("timestamp", Instant.now().toEpochMilli());
        event.put("event", "message");
        event.put("session", "saha");
        ObjectNode payload = event.putObject("payload");
        payload.put("id", "false_" + from + "_" + id);
        payload.put("timestamp", Instant.now().getEpochSecond());
        payload.put("from", from);
        payload.put("fromMe", false);
        payload.put("to", "900000000000@c.us");
        if (text == null) {
            payload.putNull("body");
        } else {
            payload.put("body", text);
        }
        payload.put("hasMedia", false);
        event.put("engine", "GOWS");
        return event;
    }

    private List<String> allTo(Person person) {
        return jdbc.sql("SELECT body FROM outbound_message WHERE person_id = :p ORDER BY created_at, dedupe_key")
                .param("p", person.id()).query(String.class).list();
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }
}
