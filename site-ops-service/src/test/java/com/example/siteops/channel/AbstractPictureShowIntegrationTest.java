package com.example.siteops.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.siteops.domain.Task;
import com.example.siteops.domain.TaskCommand;
import com.example.siteops.domain.TaskKind;
import com.example.siteops.domain.TaskStatus;
import com.example.siteops.service.Person;
import com.example.siteops.service.PersonDirectory;
import com.example.siteops.service.TaskRepository;
import com.example.siteops.service.TaskService;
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
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.HttpServerErrorException;

/**
 * Showing a report's pictures to the people who decide on it, with the
 * switch on. Run on H2 and on PostgreSQL by the two subclasses.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "site-ops.waha.enabled=true",
        "site-ops.waha.base-url=http://waha.test",
        "site-ops.waha.api-key=synthetic-api-key",
        "site-ops.waha.session=saha",
        "site-ops.waha.hmac-key=synthetic-webhook-key",
        "site-ops.waha.org-id=5b1f0c1e-0000-4000-8000-0000000000ab",
        "site-ops.waha.send-gap=0ms",
        "site-ops.waha.polling-enabled=false",
        "site-ops.pictures.show-enabled=true",
        "site-ops.pictures.per-notice=2",
})
abstract class AbstractPictureShowIntegrationTest {

    private static final UUID ORG = UUID.fromString("5b1f0c1e-0000-4000-8000-0000000000ab");
    private static final String KEY = "synthetic-webhook-key";
    private static final ReceivedPicture JPEG =
            new ReceivedPicture(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3}, "image/jpeg");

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
    private TaskRepository taskRepository;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ObjectMapper json;

    @MockitoBean
    private MessagingGateway gateway;

    private final AtomicInteger sequence = new AtomicInteger();
    private Person director;
    private Person engineer;
    private Person quality;
    private Person foreman;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM outbound_message").update();
        jdbc.sql("DELETE FROM inbound_message").update();
        jdbc.sql("DELETE FROM channel_identity").update();
        jdbc.sql("UPDATE person SET active = FALSE").update();
        director = person("Halil Demir", null);
        engineer = person("Murat Kaya", director.id());
        quality = person("Zeynep Aksoy", director.id());
        foreman = person("Murat Yıldız", engineer.id());
        when(gateway.sendText(anyString(), anyString(), any())).thenReturn(Optional.of("true_sent"));
        when(gateway.sendPicture(anyString(), any(), anyString())).thenReturn(Optional.of("true_picture"));
    }

    @Test
    void whoeverChecksTheWorkGetsTheWordsFirstAndThenThePictureItself() throws Exception {
        Task task = accepted(null);
        String photo = photo(engineer, "yaptım " + task.refNo());

        assertThat(queuedFor(director)).containsExactly(
                "text|*#" + task.refNo() + "* tamamlandı bildirildi — Murat Kaya, 1 fotoğraf",
                "picture of " + photo + " in " + chat(engineer) + "|*#" + task.refNo() + "* fotoğraf 1/1");
        // The sender's own picture is not sent back to them.
        assertThat(queuedFor(engineer)).allMatch(line -> line.startsWith("text|"));

        when(gateway.fetchPicture(new PictureRef(chat(engineer), photo))).thenReturn(Optional.of(JPEG));
        sender.runOnce();

        InOrder order = inOrder(gateway);
        order.verify(gateway).sendText(eq(chat(director)), anyString(), any());
        order.verify(gateway).sendPicture(chat(director), JPEG, "*#" + task.refNo() + "* fotoğraf 1/1");
        assertThat(outboundStatuses()).containsOnly("SENT");
    }

    @Test
    void picturesSentAroundTheWordsAllArriveAndTheRestCanBeAskedFor() throws Exception {
        Task task = accepted(null);
        long no = task.refNo();
        String first = photo(engineer, null);
        String second = photo(engineer, null);
        String third = photo(engineer, "yaptım " + no);

        // Two per notice in this test; the last line says how to see the rest.
        assertThat(pictureLines(director)).containsExactly(
                "picture of " + first + " in " + chat(engineer) + "|*#" + no + "* fotoğraf 1/3",
                "picture of " + second + " in " + chat(engineer) + "|*#" + no + "* fotoğraf 2/3 — kalanlar için: *foto "
                        + no + "*");

        // One more, sent after the words, joins the report and is shown on its own.
        String late = photo(engineer, null);
        assertThat(pictureLines(director)).last().isEqualTo(
                "picture of " + late + " in " + chat(engineer) + "|*#" + no + "* ek fotoğraf — Murat Kaya");

        jdbc.sql("DELETE FROM outbound_message").update();
        say(director, "foto " + no);
        assertThat(pictureLines(director)).containsExactly(
                "picture of " + first + " in " + chat(engineer) + "|*#" + no + "* fotoğraf 1/4",
                "picture of " + second + " in " + chat(engineer) + "|*#" + no + "* fotoğraf 2/4",
                "picture of " + third + " in " + chat(engineer) + "|*#" + no + "* fotoğraf 3/4",
                "picture of " + late + " in " + chat(engineer) + "|*#" + no + "* fotoğraf 4/4");
    }

    @Test
    void theSecondSignerSeesTheReportBeingDecidedNotTheOneThatWasSentBack() throws Exception {
        Task task = accepted(quality.id());
        long no = task.refNo();
        photo(engineer, "yaptım " + no);
        say(director, "iade " + no + " 1");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.RETURNED);
        String redone = photo(engineer, "yaptım " + no);

        say(director, "onay " + no);

        assertThat(reload(task).status()).isEqualTo(TaskStatus.CLOSURE_PENDING);
        assertThat(pictureLines(quality)).containsExactly(
                "picture of " + redone + " in " + chat(engineer) + "|*#" + no + "* fotoğraf 1/1");
    }

    @Test
    void somebodyWhoIsNotOnTheTaskIsNotShownItsPictures() throws Exception {
        Task task = accepted(null);
        photo(engineer, "yaptım " + task.refNo());

        say(foreman, "foto " + task.refNo());

        assertThat(queuedFor(foreman)).containsExactly(
                "text|*#" + task.refNo() + "* Bu işlemi bu işte siz yapamazsınız.");
        assertThat(jdbc.sql("SELECT body FROM outbound_message WHERE person_id = :p")
                .param("p", foreman.id()).query(String.class).single()).doesNotContain(task.title());
    }

    @Test
    void whenThePictureCannotBeHadTheWordsStillArriveAndSaySo() throws Exception {
        Task task = accepted(null);
        photo(engineer, "yaptım " + task.refNo());
        // The mocked gateway has no picture to give.

        sender.runOnce();

        verify(gateway).sendText(chat(director),
                "*#" + task.refNo() + "* fotoğraf 1/1" + OutboundSender.PICTURE_UNAVAILABLE, null);
        verify(gateway, never()).sendPicture(anyString(), any(), anyString());
        assertThat(outboundStatuses()).containsOnly("SENT");
    }

    @Test
    void aGatewayThatCannotBeReachedIsAskedAgainLater() throws Exception {
        Task task = accepted(null);
        photo(engineer, "yaptım " + task.refNo());
        when(gateway.fetchPicture(any())).thenThrow(HttpServerErrorException.create(
                HttpStatus.BAD_GATEWAY, "Bad Gateway", null, null, null));

        sender.runOnce();

        verify(gateway, never()).sendPicture(anyString(), any(), anyString());
        assertThat(jdbc.sql("""
                SELECT status || '|' || attempts FROM outbound_message WHERE relay_chat_id IS NOT NULL
                """).query(String.class).single()).isEqualTo("PENDING|1");
    }

    // ---------- a picture that shows the work ----------

    @Test
    void aPictureThatShowsTheWorkGoesOnTheTaskAndToWhoeverHoldsIt() throws Exception {
        Task task = accepted(null);
        long no = task.refNo();

        String photo = photo(director, "foto ekle " + no + " çatlak sol köşede");

        assertThat(queuedFor(director)).containsExactly(
                "text|*#" + no + "* işine 1 açıklama fotoğrafı eklendi. Murat Kaya adlı kişiye gönderildi.");
        assertThat(queuedFor(engineer)).containsExactly(
                "picture of " + photo + " in " + chat(director) + "|*#" + no + "* açıklama fotoğrafı — Halil Demir");
        assertThat(jdbc.sql("SELECT body FROM outbound_message WHERE person_id = :p").param("p", engineer.id())
                .query(String.class).single())
                .isEqualTo("*#" + no + "* açıklama fotoğrafı — Halil Demir\nPerde betonu\nçatlak sol köşede");
        // It says nothing about where the task stands.
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(taskRepository.countEvidence(ORG, task.id())).isZero();
        assertThat(taskRepository.countGuidePictures(ORG, task.id())).isEqualTo(1);

        when(gateway.fetchPicture(new PictureRef(chat(director), photo))).thenReturn(Optional.of(JPEG));
        sender.runOnce();
        verify(gateway).sendPicture(chat(engineer), JPEG,
                "*#" + no + "* açıklama fotoğrafı — Halil Demir\nPerde betonu\nçatlak sol köşede");
    }

    @Test
    void aPictureThatShowsTheWorkNeverProvesItDone() throws Exception {
        Task task = accepted(null);
        long no = task.refNo();

        // The holder shows what they found; whoever gave the task sees it.
        String photo = photo(engineer, "foto ekle " + no);
        assertThat(pictureLines(director)).containsExactly(
                "picture of " + photo + " in " + chat(engineer) + "|*#" + no + "* açıklama fotoğrafı — Murat Kaya");

        say(engineer, "yaptım " + no);

        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(taskRepository.countEvidence(ORG, task.id())).isZero();
        assertThat(queuedFor(engineer)).last().asString().contains("fotoğraf gerekli");
    }

    @Test
    void picturesSentJustBeforeTheWordsGoOnTogetherAndAreShownBeforeTheReport() throws Exception {
        Task task = accepted(null);
        long no = task.refNo();
        String first = photo(director, null);
        String second = photo(director, null);

        say(director, "foto ekle " + no);

        assertThat(taskRepository.countGuidePictures(ORG, task.id())).isEqualTo(2);
        assertThat(pictureLines(engineer)).containsExactly(
                "picture of " + first + " in " + chat(director) + "|*#" + no + "* açıklama fotoğrafı 1/2 — Halil Demir",
                "picture of " + second + " in " + chat(director) + "|*#" + no + "* açıklama fotoğrafı 2/2 — Halil Demir");
        // Said once more, there is nothing left to put on it.
        say(director, "foto ekle " + no);
        assertThat(taskRepository.countGuidePictures(ORG, task.id())).isEqualTo(2);
        assertThat(queuedFor(director)).last().asString().contains("fotoğraf gerekli");

        String done = photo(engineer, "yaptım " + no);
        jdbc.sql("DELETE FROM outbound_message").update();
        say(director, "foto " + no);

        assertThat(queuedFor(director)).containsExactly(
                "picture of " + first + " in " + chat(director) + "|*#" + no + "* açıklama fotoğrafı 1/2",
                "picture of " + second + " in " + chat(director) + "|*#" + no + "* açıklama fotoğrafı 2/2",
                "picture of " + done + " in " + chat(engineer) + "|*#" + no + "* fotoğraf 1/1");
    }

    @Test
    void aTaskGivenUnderAPictureCarriesThatPicture() throws Exception {
        String photo = photo(director, "iş ver Murat Kaya: Çatlak onarımı");

        long no = jdbc.sql("SELECT MAX(ref_no) FROM task WHERE org_id = :org").param("org", ORG)
                .query(Long.class).single();
        Task task = taskRepository.findByRefNo(ORG, no).orElseThrow();
        assertThat(task.title()).isEqualTo("Çatlak onarımı");
        assertThat(taskRepository.countGuidePictures(ORG, task.id())).isEqualTo(1);
        assertThat(jdbc.sql("SELECT body FROM outbound_message WHERE person_id = :p").param("p", director.id())
                .query(String.class).single()).endsWith("Fotoğraf işe eklendi.");
        assertThat(queuedFor(engineer)).containsExactly(
                "text|Yeni iş *#" + no + "*: Çatlak onarımı",
                "picture of " + photo + " in " + chat(director) + "|*#" + no + "* açıklama fotoğrafı — Halil Demir");
    }

    @Test
    void aJobGivenToSeveralUnderAPictureShowsEachOfThemThatPicture() throws Exception {
        String photo = photo(director, "iş ver Murat Kaya, Murat Yıldız: Çatlak onarımı");

        long last = jdbc.sql("SELECT MAX(ref_no) FROM task WHERE org_id = :org").param("org", ORG)
                .query(Long.class).single();
        assertThat(taskRepository.countGuidePictures(ORG, taskRepository.findByRefNo(ORG, last - 1).orElseThrow().id()))
                .isEqualTo(1);
        assertThat(taskRepository.countGuidePictures(ORG, taskRepository.findByRefNo(ORG, last).orElseThrow().id()))
                .isEqualTo(1);
        assertThat(jdbc.sql("SELECT body FROM outbound_message WHERE person_id = :p").param("p", director.id())
                .query(String.class).single()).endsWith("Fotoğraf işlere eklendi.");
        assertThat(pictureLines(engineer)).containsExactly("picture of " + photo + " in " + chat(director) + "|*#"
                + (last - 1) + "* açıklama fotoğrafı — Halil Demir");
        assertThat(pictureLines(foreman)).containsExactly("picture of " + photo + " in " + chat(director) + "|*#"
                + last + "* açıklama fotoğrafı — Halil Demir");
    }

    @Test
    void aNonconformanceOpenedUnderAPictureCarriesThatPicture() throws Exception {
        String photo = photo(quality, "ncr Murat Kaya: Kolon paspayı yetersiz");

        long no = jdbc.sql("SELECT MAX(ref_no) FROM task WHERE org_id = :org").param("org", ORG)
                .query(Long.class).single();
        Task ncr = taskRepository.findByRefNo(ORG, no).orElseThrow();
        assertThat(ncr.kind()).isEqualTo(TaskKind.NCR);
        assertThat(taskRepository.countGuidePictures(ORG, ncr.id())).isEqualTo(1);
        assertThat(queuedFor(engineer)).containsExactly(
                "text|Yeni NCR *#" + no + "*: Kolon paspayı yetersiz",
                "picture of " + photo + " in " + chat(quality) + "|*#" + no + "* açıklama fotoğrafı — Zeynep Aksoy");
        // The picture of the fault is not the proof that it was put right.
        tasks.apply(ORG, ncr.id(), new TaskCommand.Accept(engineer.id(), tasks.today().plusDays(1)));
        say(engineer, "yaptım " + no);
        assertThat(reload(ncr).status()).isEqualTo(TaskStatus.ACCEPTED);
    }

    @Test
    void onlyThePeopleOnAnOpenTaskPutPicturesOnItAndOnlyPictures() throws Exception {
        Task task = accepted(null);
        long no = task.refNo();

        photo(quality, "foto ekle " + no);
        assertThat(queuedFor(quality)).containsExactly("text|*#" + no + "* Bu işlemi bu işte siz yapamazsınız.");

        ObjectNode file = envelope("M" + sequence.incrementAndGet(), chat(director), "foto ekle " + no);
        ((ObjectNode) file.get("payload")).put("hasMedia", true);
        ((ObjectNode) file.get("payload")).putObject("media").putNull("url").put("mimetype", "application/pdf");
        deliver(file);
        processor.runOnce();
        assertThat(queuedFor(director)).containsExactly("text|*#" + no + "* işine yalnız fotoğraf eklenebilir.");

        jdbc.sql("UPDATE task SET status = 'CANCELLED' WHERE id = :id").param("id", task.id()).update();
        photo(director, "foto ekle " + no);
        assertThat(queuedFor(director)).last().asString()
                .isEqualTo("text|*#" + no + "* Bu iş şu an bu işleme uygun durumda değil.");

        assertThat(taskRepository.countGuidePictures(ORG, task.id())).isZero();
        assertThat(pictureLines(engineer)).isEmpty();
    }

    @Test
    void aTaskCarriesOnlySoManyPicturesAndAPictureAnswersTheQuestionForOne() throws Exception {
        Task task = accepted(null);
        long no = task.refNo();

        // Asked for a picture, the picture alone is the answer.
        say(director, "foto ekle " + no);
        assertThat(queuedFor(director)).containsExactly("text|*#" + no + "* için fotoğraf gerekli. Fotoğrafı bu mesaja "
                + "yanıt olarak gönderin; ya da gönderirken açıklamasına *foto ekle " + no + "* yazın.");
        photo(director, null);
        assertThat(taskRepository.countGuidePictures(ORG, task.id())).isEqualTo(1);

        for (int i = 0; i < TaskService.MAX_GUIDE_PICTURES - 1; i++) {
            photo(director, "foto ekle " + no);
        }
        assertThat(taskRepository.countGuidePictures(ORG, task.id())).isEqualTo(TaskService.MAX_GUIDE_PICTURES);

        photo(director, "foto ekle " + no);

        assertThat(taskRepository.countGuidePictures(ORG, task.id())).isEqualTo(TaskService.MAX_GUIDE_PICTURES);
        assertThat(queuedFor(director)).last().asString().isEqualTo("text|*#" + no + "* işinde en fazla "
                + TaskService.MAX_GUIDE_PICTURES + " açıklama fotoğrafı olabilir.");
    }

    // ---------- helpers ----------

    private Person person(String name, UUID managerId) {
        Person person = people.add(ORG, name, randomPhone(), managerId);
        when(gateway.phoneOf(chat(person))).thenReturn(Optional.of(person.phone()));
        return person;
    }

    private Task accepted(UUID closureApproverId) {
        Task task = tasks.assign(ORG, TaskKind.TASK, "Perde betonu", null, director.id(), engineer.id(),
                closureApproverId);
        return tasks.apply(ORG, task.id(), new TaskCommand.Accept(engineer.id(), tasks.today().plusDays(2)));
    }

    private Task reload(Task task) {
        return taskRepository.find(ORG, task.id()).orElseThrow();
    }

    private static String chat(Person person) {
        return person.phone() + "@c.us";
    }

    /** What is queued for a person, oldest first: the first line of the text, and the picture when there is one. */
    private List<String> queuedFor(Person person) {
        return jdbc.sql("""
                SELECT body, relay_chat_id, relay_provider_message_id FROM outbound_message
                 WHERE person_id = :p ORDER BY created_at, dedupe_key
                """).param("p", person.id())
                .query((rs, row) -> (rs.getString(2) == null ? "text"
                        : "picture of " + rs.getString(3) + " in " + rs.getString(2))
                        + "|" + rs.getString(1).lines().findFirst().orElse(""))
                .list();
    }

    private List<String> pictureLines(Person person) {
        return queuedFor(person).stream().filter(line -> line.startsWith("picture")).toList();
    }

    private List<String> outboundStatuses() {
        return jdbc.sql("SELECT DISTINCT status FROM outbound_message").query(String.class).list();
    }

    private void say(Person who, String text) throws Exception {
        deliver(envelope("M" + sequence.incrementAndGet(), chat(who), text));
        processor.runOnce();
    }

    /** A photo as it arrives when the gateway does not hand over the bytes; returns the message's id. */
    private String photo(Person who, String caption) throws Exception {
        ObjectNode event = envelope("M" + sequence.incrementAndGet(), chat(who), caption);
        ObjectNode payload = (ObjectNode) event.get("payload");
        payload.put("hasMedia", true);
        payload.putObject("media").putNull("url").put("mimetype", "image/jpeg");
        deliver(event);
        processor.runOnce();
        return payload.get("id").asText();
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

    private static String randomPhone() {
        return "9054" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
    }
}
