package com.example.siteops.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
import com.example.siteops.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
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
 * The number as a help desk: requests from people in the directory and from
 * numbers outside it, decided on by an admin. Every step goes in through the
 * signed webhook. Run on H2 and on PostgreSQL by the two subclasses.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "site-ops.waha.enabled=true",
        "site-ops.waha.base-url=http://waha.test",
        "site-ops.waha.api-key=synthetic-api-key",
        "site-ops.waha.session=saha",
        "site-ops.waha.hmac-key=synthetic-webhook-key",
        "site-ops.waha.org-id=5b1f0c1e-0000-4000-8000-0000000000ac",
        "site-ops.waha.send-gap=0ms",
        "site-ops.waha.polling-enabled=false",
        "site-ops.requests.accept-unregistered=true",
})
abstract class AbstractRequestDeskIntegrationTest {

    private static final UUID ORG = UUID.fromString("5b1f0c1e-0000-4000-8000-0000000000ac");
    private static final String KEY = "synthetic-webhook-key";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");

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
    private Person quality;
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
        quality = person("Zeynep Aksoy", director.id());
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

    // ---------- somebody in the directory ----------

    @Test
    void aRequestReachesTheAdminWhoHandsItOnWithADateAndTheRequesterHearsHowItEnds() throws Exception {
        say(engineer, "Talep 2. kat asansörü çalışmıyor");
        SupportRequest request = onlyOpen();
        assertThat(request.body()).isEqualTo("2. kat asansörü çalışmıyor");
        assertThat(request.requesterPersonId()).isEqualTo(engineer.id());
        assertThat(lastTo(engineer)).isEqualTo("Destek talebiniz açılmıştır. Talep numaranız: *T" + request.refNo()
                + "*\nİşleme alındığında ve çözüldüğünde size bilgi verilecektir.");
        assertThat(lastTo(director)).startsWith("Yeni talep *T" + request.refNo() + "* — Murat Kaya\n"
                + "2. kat asansörü çalışmıyor");
        assertThat(count("task")).isEqualTo(tasksBefore);

        // The admin answers the notice with only a name and a date.
        sender.runOnce();
        answer(director, "Murat Yıldız, yarın", sentId(director, "Yeni talep%"));
        Task task = onlyTask();
        assertThat(task.assigneeId()).isEqualTo(foreman.id());
        assertThat(task.assignerId()).isEqualTo(director.id());
        assertThat(task.status()).isEqualTo(TaskStatus.ASSIGNED);
        assertThat(task.dueDate()).isEqualTo(tasks.today().plusDays(1));
        assertThat(task.title()).isEqualTo("2. kat asansörü çalışmıyor");
        SupportRequest handedOn = requests.findByRefNo(ORG, request.refNo()).orElseThrow();
        assertThat(handedOn.status()).isEqualTo(SupportRequest.Status.ASSIGNED);
        assertThat(handedOn.taskId()).isEqualTo(task.id());
        String date = DAY.format(tasks.today().plusDays(1));
        assertThat(lastTo(foreman)).contains("Talep eden: Murat Kaya").contains("Termin: " + date);
        assertThat(lastTo(engineer)).isEqualTo("Talebiniz *T" + request.refNo()
                + "* Murat Yıldız adlı kişiye verildi. Hedef tarih: " + date);

        // Handed out with a date: a plain yes under the notice takes that date.
        sender.runOnce();
        answer(foreman, "Kabul", sentId(foreman, "Yeni iş%"));
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(reload(task).dueDate()).isEqualTo(tasks.today().plusDays(1));

        photo(foreman, "yaptım");
        say(director, "onay");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.CLOSED);
        assertThat(lastTo(engineer)).startsWith("Talebiniz *T" + request.refNo() + "* tamamlandı.");
    }

    @Test
    void whoeverReceivesTheTaskMayStillNameTheirOwnDate() throws Exception {
        say(engineer, "talep İskele bağlantıları gevşek");
        say(director, "talep ata Zeynep Aksoy, yarın");
        Task task = onlyTask();
        sender.runOnce();

        answer(quality, "3 gün", sentId(quality, "Yeni iş%"));

        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(reload(task).dueDate()).isEqualTo(tasks.today().plusDays(3));
    }

    @Test
    void wordsThatAreNoCommandAreOfferedAsARequestAndOnlyYesSendsThem() throws Exception {
        say(engineer, "Asansör yine bozuldu bakabilir misiniz");
        assertThat(lastTo(engineer)).startsWith("Anlayamadım.").contains("*talep* olarak").contains("*evet*");
        assertThat(requests.countOpen(ORG)).isZero();
        sender.runOnce();
        String offer = sentId(engineer, "Anlayamadım.%");

        answer(engineer, "hayır", offer);
        assertThat(lastTo(engineer)).isEqualTo("Tamam, bir işlem yapmadım.");
        answer(engineer, "ne demek bu", offer);
        assertThat(requests.countOpen(ORG)).isZero();

        answer(engineer, "Evet", offer);
        assertThat(onlyOpen().body()).isEqualTo("Asansör yine bozuldu bakabilir misiniz");
        assertThat(lastTo(director)).startsWith("Yeni talep");

        // A greeting is answered in kind, and a word or two is not worth offering.
        say(quality, "merhaba");
        assertThat(lastTo(quality)).isEqualTo("Merhaba, kolay gelsin. Neler yapabileceğinizi görmek için *menü* yazın.");
        say(quality, "hmm");
        assertThat(lastTo(quality)).isEqualTo("Anlayamadım. Neler yapabileceğinizi görmek için *menü* yazın.");
        assertThat(requests.countOpen(ORG)).isEqualTo(1);
    }

    // ---------- a number outside the directory ----------

    @Test
    void aNumberOutsideTheDirectoryLeavesARequestAndIsNeverWrittenTo() throws Exception {
        stranger("Şantiye girişinde su borusu patladı");

        SupportRequest request = onlyOpen();
        assertThat(request.requesterPersonId()).isNull();
        assertThat(request.requesterLabel()).isEqualTo("Kayıtsız numara +" + strangerPhone);
        assertThat(request.body()).isEqualTo("Şantiye girişinde su borusu patladı");
        // The inbox keeps no stranger's words; they live only as the request.
        assertThat(jdbc.sql("SELECT status || '|' || COALESCE(body, '') FROM inbound_message")
                .query(String.class).single()).isEqualTo("UNKNOWN_SENDER|");
        assertThat(lastTo(director)).startsWith("Yeni talep *T" + request.refNo() + "* — Kayıtsız numara +"
                + strangerPhone + "\nŞantiye girişinde su borusu patladı");

        // More words right after are the same request; the admin is told once.
        stranger("Acil, su basıyor");
        assertThat(onlyOpen().body()).isEqualTo("Şantiye girişinde su borusu patladı\nAcil, su basıyor");
        assertThat(allTo(director)).hasSize(1);

        say(director, "talep ata T" + request.refNo() + " Zeynep Aksoy 3 gün");
        Task task = onlyTask();
        assertThat(task.assigneeId()).isEqualTo(quality.id());
        assertThat(task.dueDate()).isEqualTo(tasks.today().plusDays(3));
        assertThat(lastTo(quality)).contains("Talep eden: Kayıtsız numara +" + strangerPhone);

        // Nothing, at any point, is addressed to the number outside the directory.
        assertThat(count("outbound_message WHERE chat_id = '" + strangerChat + "'")).isZero();
        assertThat(jdbc.sql("SELECT DISTINCT person_id FROM outbound_message").query(UUID.class).list())
                .containsExactlyInAnyOrder(director.id(), quality.id());
    }

    @Test
    void aStrangerCannotFillTheDeskAndWordlessMessagesLeaveNothing() throws Exception {
        stranger("ok");
        ObjectNode voice = envelope(next(), strangerChat, null);
        ((ObjectNode) voice.get("payload")).put("hasMedia", true);
        ((ObjectNode) voice.get("payload")).putObject("media").putNull("url").put("mimetype", "audio/ogg");
        deliver(voice);
        processor.runOnce();
        assertThat(requests.countOpen(ORG)).isZero();

        for (int i = 1; i <= 5; i++) {
            stranger("Talep numara " + i + " için yazıyorum");
            // Each one written long after the one before, so they do not join.
            jdbc.sql("UPDATE support_request SET updated_at = :then WHERE org_id = :org")
                    .param("then", java.time.OffsetDateTime.now().minusHours(2)).param("org", ORG).update();
        }

        assertThat(requests.countOpen(ORG)).isEqualTo(3);
        assertThat(allTo(director)).hasSize(3);
    }

    // ---------- deciding ----------

    @Test
    void onlyAnAdminSeesAndDecidesOnRequests() throws Exception {
        say(foreman, "talep Vinç operatörü gelmedi");
        SupportRequest request = onlyOpen();

        say(engineer, "talepler");
        assertThat(lastTo(engineer)).isEqualTo("Talepleri yalnız yönetici görür ve atar.");
        say(engineer, "talep ata " + request.refNo() + " Zeynep Aksoy, yarın");
        assertThat(lastTo(engineer)).isEqualTo("Talepleri yalnız yönetici görür ve atar.");
        say(engineer, "talep kapat " + request.refNo());
        assertThat(lastTo(engineer)).isEqualTo("Talepleri yalnız yönetici görür ve atar.");

        assertThat(onlyOpen().refNo()).isEqualTo(request.refNo());
        assertThat(count("task")).isEqualTo(tasksBefore);
    }

    @Test
    void aRequestIsDecidedOnce() throws Exception {
        say(foreman, "talep Vinç operatörü gelmedi");
        long no = onlyOpen().refNo();

        say(director, "talep kapat " + no);
        assertThat(lastTo(director)).isEqualTo("*T" + no + "* kapatıldı; iş açılmadı.");
        assertThat(requests.findByRefNo(ORG, no).orElseThrow().status()).isEqualTo(SupportRequest.Status.DISMISSED);
        assertThat(lastTo(foreman)).startsWith("Talebiniz *T" + no + "* yönetici tarafından kapatıldı");

        say(director, "talep ata " + no + " Murat Kaya, yarın");
        assertThat(lastTo(director)).startsWith("*T" + no + "* bulunamadı ya da artık beklemiyor.");
        assertThat(count("task")).isEqualTo(tasksBefore);

        // And one that became a task cannot become a second one.
        say(foreman, "talep Beton pompası arızalı");
        long second = onlyOpen().refNo();
        say(director, "talep ata " + second + " Murat Kaya, yarın");
        say(director, "talep ata " + second + " Zeynep Aksoy, yarın");
        assertThat(count("task")).isEqualTo(tasksBefore + 1);
        assertThat(onlyTask().assigneeId()).isEqualTo(engineer.id());
    }

    @Test
    void handingOnAsksForWhateverIsMissingAndKeepsWhatWasGiven() throws Exception {
        say(foreman, "talep Vinç operatörü gelmedi");
        say(quality, "talep Numune kalıpları eksik");
        List<SupportRequest> open = requests.findOpen(ORG);
        long second = open.get(1).refNo();

        // The admin's own list shows what is waiting.
        say(director, "işlerim");
        assertThat(lastTo(director)).contains("Bekleyen talep: 2 — görmek için *talepler*");
        say(director, "Talepler");
        assertThat(lastTo(director)).startsWith("Bekleyen talepler (2):")
                .contains("*T" + open.get(0).refNo() + "* — Murat Yıldız: Vinç operatörü gelmedi")
                .contains("*T" + second + "* — Zeynep Aksoy: Numune kalıpları eksik");

        // Which one? — then who and by when, each answered on its own.
        say(director, "talep ata Murat Kaya");
        assertThat(lastTo(director)).startsWith("Hangi talep? Bu mesajı yanıtlayıp numarasını yazın:");
        sender.runOnce();
        answer(director, String.valueOf(second), sentId(director, "Hangi talep?%"));
        assertThat(lastTo(director)).startsWith("*T" + second + "* için termin de yazın");
        assertThat(count("task")).isEqualTo(tasksBefore);
        sender.runOnce();
        answer(director, "cuma", sentId(director, "*T" + second + "* için termin%"));

        Task task = onlyTask();
        assertThat(task.assigneeId()).isEqualTo(engineer.id());
        assertThat(task.dueDate()).isEqualTo(tasks.today().with(TemporalAdjusters.next(DayOfWeek.FRIDAY)));
        assertThat(task.title()).isEqualTo("Numune kalıpları eksik");

        // A name nobody answers to hands out nothing.
        say(director, "talep ata " + open.get(0).refNo() + " Olmayan Kişi, yarın");
        assertThat(lastTo(director)).startsWith("\"Olmayan Kişi\" adında kayıtlı kişi bulunamadı.");
        assertThat(count("task")).isEqualTo(tasksBefore + 1);
    }

    @Test
    void anAdminsOwnRequestComesBackReadyToHandOn() throws Exception {
        say(director, "talep Şantiye tabelası düşmüş");
        long no = onlyOpen().refNo();
        assertThat(allTo(director)).hasSize(1);
        assertThat(lastTo(director)).startsWith("Talep *T" + no + "* kaydedildi.");
        sender.runOnce();

        answer(director, "Murat Yıldız, yarın", sentId(director, "Talep *T" + no + "*%"));

        assertThat(onlyTask().assigneeId()).isEqualTo(foreman.id());
    }

    // ---------- answering without quoting ----------

    @Test
    void anAnswerTypedWithoutQuotingCompletesWhatWasJustAsked() throws Exception {
        say(director, "Talep 6 lık demir alınacak");
        long no = onlyOpen().refNo();

        say(director, "Murat Yıldız");
        assertThat(lastTo(director)).startsWith("*T" + no + "* için termin de yazın");
        assertThat(count("task")).isEqualTo(tasksBefore);

        say(director, "2 gün");

        Task task = onlyTask();
        assertThat(task.assigneeId()).isEqualTo(foreman.id());
        assertThat(task.dueDate()).isEqualTo(tasks.today().plusDays(2));
        assertThat(requests.findByRefNo(ORG, no).orElseThrow().status()).isEqualTo(SupportRequest.Status.ASSIGNED);
    }

    @Test
    void noTypedUnderAQuestionDoesNothing() throws Exception {
        say(director, "talep Vinç arızalı");

        say(director, "Hayır");

        assertThat(lastTo(director)).isEqualTo("Tamam, bir işlem yapmadım.");
        assertThat(onlyOpen().status()).isEqualTo(SupportRequest.Status.OPEN);
    }

    @Test
    void aMenuIsNotAQuestionThatTheNextWordsAnswer() throws Exception {
        say(engineer, "talep Vinç arızalı");
        say(director, "menü");

        say(director, "Murat Yıldız, yarın");

        assertThat(lastTo(director)).startsWith("Anlayamadım.");
        assertThat(count("task")).isEqualTo(tasksBefore);
    }

    @Test
    void aNoticeAboutSomebodyElsesMessageNeedsToBeQuoted() throws Exception {
        say(engineer, "talep Vinç arızalı");
        assertThat(lastTo(director)).startsWith("Yeni talep");

        say(director, "Murat Yıldız, yarın");

        assertThat(lastTo(director)).startsWith("Anlayamadım.");
        assertThat(count("task")).isEqualTo(tasksBefore);
    }

    @Test
    void aQuestionIsOpenOnlyWhileItIsTheLastWordAndFresh() throws Exception {
        // Something else reached the admin since: the question has to be quoted.
        say(engineer, "iş ver Murat Yıldız: Korkuluk montajı");
        say(foreman, "kabul yarın");
        photo(foreman, "yaptım");
        say(director, "talep Vinç arızalı");
        say(engineer, "onay");
        assertThat(lastTo(director)).contains("kapandı — Korkuluk montajı");
        say(director, "Murat Yıldız, yarın");
        assertThat(lastTo(director)).startsWith("Anlayamadım.");
        assertThat(count("task")).isEqualTo(tasksBefore + 1);

        // Asked too long ago.
        jdbc.sql("DELETE FROM outbound_message").update();
        say(director, "talep ata");
        assertThat(lastTo(director)).contains("kime verilecek?");
        jdbc.sql("UPDATE outbound_message SET created_at = :then")
                .param("then", java.time.OffsetDateTime.now().minusMinutes(11)).update();
        say(director, "Murat Yıldız, yarın");
        assertThat(lastTo(director)).startsWith("Anlayamadım.");
        assertThat(count("task")).isEqualTo(tasksBefore + 1);
    }

    @Test
    void aVoiceNoteIsNeverTheAnswer() throws Exception {
        say(director, "talep Vinç arızalı");
        ObjectNode event = envelope(next(), director.phone() + "@c.us", "");
        ObjectNode payload = (ObjectNode) event.get("payload");
        payload.put("hasMedia", true);
        payload.putObject("media").putNull("url").put("mimetype", "audio/ogg; codecs=opus");
        deliver(event);
        processor.runOnce();

        assertThat(lastTo(director)).startsWith("Sesli mesajları henüz okuyamıyorum");
        assertThat(onlyOpen().status()).isEqualTo(SupportRequest.Status.OPEN);
    }

    // ---------- how a task ends ----------

    @Test
    void theDeskHearsHowATaskEndsThatItHadNoPartIn() throws Exception {
        say(engineer, "iş ver Murat Yıldız: Korkuluk montajı");
        Task task = onlyTask();
        say(foreman, "kabul yarın");
        photo(foreman, "yaptım");
        assertThat(allTo(director)).isEmpty();

        say(engineer, "onay");

        assertThat(reload(task).status()).isEqualTo(TaskStatus.CLOSED);
        assertThat(allTo(director)).containsExactly("*#" + task.refNo() + "* kapandı — Korkuluk montajı\n"
                + "Yapan: Murat Yıldız · Onaylayan: Murat Kaya · 1 fotoğraf");
        // Somebody who is no admin and had no part in it hears nothing.
        assertThat(allTo(quality)).isEmpty();
    }

    @Test
    void anAdminWhoClosedItOrWasToldAlreadyHearsItOnce() throws Exception {
        // The admin approves: the answer is all there is.
        say(director, "iş ver Murat Yıldız: Kalıp sökümü");
        Task own = onlyTask();
        say(foreman, "kabul yarın");
        photo(foreman, "yaptım");
        say(director, "onay");
        assertThat(reload(own).status()).isEqualTo(TaskStatus.CLOSED);
        assertThat(aboutClosing(director)).containsExactly("*#" + own.refNo() + "* kapandı.");

        // The admin handed it out and somebody else closes it: one word, as for any assigner.
        jdbc.sql("DELETE FROM outbound_message").update();
        say(director, "iş ver Murat Yıldız: Beton kürü, onay: Zeynep Aksoy");
        say(foreman, "kabul yarın");
        photo(foreman, "yaptım");
        say(director, "onay");
        say(quality, "onay");
        assertThat(aboutClosing(director)).hasSize(1);
        assertThat(aboutClosing(director).get(0)).contains("onaylandı ve kapandı — Zeynep Aksoy");
    }

    @Test
    void somebodyWhoLeftIsNotToldEvenAsAnAdmin() throws Exception {
        people.setAdmin(ORG, quality.id(), true);
        jdbc.sql("UPDATE person SET active = FALSE WHERE id = :id").param("id", quality.id()).update();
        say(engineer, "iş ver Murat Yıldız: Korkuluk montajı");
        say(foreman, "kabul yarın");
        photo(foreman, "yaptım");

        say(engineer, "onay");

        assertThat(allTo(quality)).isEmpty();
        assertThat(aboutClosing(director)).hasSize(1);
    }

    // ---------- helpers ----------

    private List<String> aboutClosing(Person person) {
        return allTo(person).stream().filter(text -> text.contains("kapandı")).toList();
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

    private Task reload(Task task) {
        return taskRepository.find(ORG, task.id()).orElseThrow();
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

    private void answer(Person who, String text, String quotedId) throws Exception {
        ObjectNode event = envelope(next(), who.phone() + "@c.us", text);
        ((ObjectNode) event.get("payload")).putObject("replyTo").put("id", quotedId);
        deliver(event);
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

    private String sentId(Person person, String like) {
        return jdbc.sql("""
                SELECT provider_message_id FROM outbound_message
                 WHERE person_id = :p AND body LIKE :like AND provider_message_id IS NOT NULL
                 ORDER BY created_at DESC LIMIT 1
                """).param("p", person.id()).param("like", like).query(String.class).single();
    }

    private String next() {
        return "R" + sequence.incrementAndGet();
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

    private String lastTo(Person person) {
        List<String> all = jdbc.sql("""
                SELECT body FROM outbound_message WHERE person_id = :p
                 ORDER BY created_at DESC, dedupe_key DESC LIMIT 1
                """).param("p", person.id()).query(String.class).list();
        assertThat(all).as("a message for " + person.fullName()).hasSize(1);
        return all.get(0);
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }
}
