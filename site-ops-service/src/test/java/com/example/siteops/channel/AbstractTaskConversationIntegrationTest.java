package com.example.siteops.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.siteops.conversation.TaskConversation;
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
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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
 * A task lived entirely in chat: every step goes in through the signed
 * webhook and is read back from what was stored and queued. Run on H2 and on
 * PostgreSQL by the two subclasses.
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
        "site-ops.waha.polling-enabled=false",
})
abstract class AbstractTaskConversationIntegrationTest {

    private static final UUID ORG = UUID.fromString("5b1f0c1e-0000-4000-8000-0000000000aa");
    private static final String KEY = "synthetic-webhook-key";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    @Autowired
    private MockMvc mvc;
    @Autowired
    private InboundProcessor processor;
    @Autowired
    private OutboundSender sender;
    @Autowired
    private OutboundStore outboundStore;
    @Autowired
    private PersonDirectory people;
    @Autowired
    private TaskService tasks;
    @Autowired
    private TaskRepository taskRepository;
    @Autowired
    private TaskConversation conversation;
    @Autowired
    private WahaProperties properties;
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
        // Names are looked up among active people; earlier tests' people must not answer to them.
        jdbc.sql("UPDATE person SET active = FALSE").update();
        director = person("Halil Demir", null);
        engineer = person("Murat Kaya", director.id());
        quality = person("Zeynep Aksoy", director.id());
        foreman = person("Murat Yıldız", engineer.id());
        AtomicInteger sent = new AtomicInteger();
        when(gateway.sendText(anyString(), anyString(), any())).thenAnswer(call ->
                Optional.of("true_" + call.getArgument(0) + "_3EB0" + String.format("%08d", sent.incrementAndGet())));
    }

    // ---------- the whole life ----------

    @Test
    void aTaskGoesFromHandedOutToClosedWithoutLeavingTheChat() throws Exception {
        say(director, "İş ver Murat Kaya: C Blok 2. kat  kolon kalıbı, onay: Zeynep Aksoy");
        Task task = onlyTask();
        assertThat(task.status()).isEqualTo(TaskStatus.ASSIGNED);
        assertThat(task.title()).isEqualTo("C Blok 2. kat kolon kalıbı");
        assertThat(task.assigneeId()).isEqualTo(engineer.id());
        assertThat(task.closureApproverId()).isEqualTo(quality.id());
        long no = task.refNo();
        assertThat(lastTo(director)).startsWith("*#" + no + "* açıldı → Murat Kaya");
        assertThat(lastTo(engineer)).startsWith("Yeni iş *#" + no + "*: C Blok 2. kat kolon kalıbı\nVeren: Halil Demir");

        // The only task waiting for acceptance needs no number.
        say(engineer, "kabul yarın");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(reload(task).dueDate()).isEqualTo(tasks.today().plusDays(1));
        assertThat(lastTo(director)).contains("kabul edildi — Murat Kaya")
                .contains("Termin: " + DAY.format(tasks.today().plusDays(1)));

        photo(engineer, "yaptım " + no);
        assertThat(reload(task).status()).isEqualTo(TaskStatus.DONE_REPORTED);
        assertThat(taskRepository.countEvidence(ORG, task.id())).isEqualTo(1);
        assertThat(lastTo(director)).contains("tamamlandı bildirildi — Murat Kaya, 1 fotoğraf");

        say(director, "onay");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.CLOSURE_PENDING);
        assertThat(lastTo(quality)).startsWith("*#" + no + "* kapanış onayınızı bekliyor").contains("1 fotoğraf");

        say(quality, "onay " + no);
        assertThat(reload(task).status()).isEqualTo(TaskStatus.CLOSED);
        assertThat(lastTo(engineer)).startsWith("*#" + no + "* onaylandı ve kapandı — Zeynep Aksoy");
        assertThat(lastTo(director)).startsWith("*#" + no + "* onaylandı ve kapandı — Zeynep Aksoy");
        assertThat(statuses()).containsOnly("HANDLED");
    }

    @Test
    void withoutASecondSignOffTheReviewersApprovalClosesTheTask() throws Exception {
        say(director, "ata murat kaya: İskele kontrolü");
        Task task = onlyTask();
        say(engineer, "kabul " + task.refNo() + " 3 gün");
        assertThat(reload(task).dueDate()).isEqualTo(tasks.today().plusDays(3));
        photo(engineer, "Yaptım");
        say(director, "onay " + task.refNo());
        assertThat(reload(task).status()).isEqualTo(TaskStatus.CLOSED);
    }

    // ---------- evidence ----------

    @Test
    void doneWithoutAPhotoChangesNothingAndSaysWhy() throws Exception {
        Task task = accepted("Perde betonu");
        say(engineer, "yaptım " + task.refNo());
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(lastTo(engineer)).contains("fotoğraf gerekli");
    }

    @Test
    void aPhotoSentJustBeforeTheWordsCountsAndIsNotUsedTwice() throws Exception {
        Task first = accepted("Perde betonu");
        Task second = accepted("Döşeme kalıbı");
        photo(engineer, null);
        assertThat(lastTo(engineer)).startsWith("Fotoğraf alındı.");

        say(engineer, "yaptım " + first.refNo());
        assertThat(reload(first).status()).isEqualTo(TaskStatus.DONE_REPORTED);
        assertThat(taskRepository.countEvidence(ORG, first.id())).isEqualTo(1);

        // The same photo cannot prove a second piece of work.
        say(engineer, "yaptım " + second.refNo());
        assertThat(reload(second).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(taskRepository.countEvidence(ORG, second.id())).isZero();
    }

    @Test
    void whileShowingPicturesIsOffNoPictureIsEverAskedFromTheGateway() throws Exception {
        Task task = accepted("Perde betonu");
        photo(engineer, "yaptım " + task.refNo());
        photo(engineer, null);
        say(director, "foto " + task.refNo());

        assertThat(lastTo(director)).isEqualTo("*#" + task.refNo()
                + "* için 2 fotoğraf kayıtlı. Fotoğraf gösterme henüz açık değil.");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM outbound_message WHERE relay_chat_id IS NOT NULL")
                .query(Long.class).single()).isZero();
        sender.runOnce();
        org.mockito.Mockito.verify(gateway, org.mockito.Mockito.never()).fetchPicture(any());
    }

    // ---------- the same job for several people, and a task opened for another ----------

    @Test
    void theSameJobGoesToSeveralPeopleEachWithATaskOfTheirOwn() throws Exception {
        long before = count("task");

        say(director, "iş ver Murat Kaya, Zeynep Aksoy ve Murat Yıldız: Kalıp sökümü, onay: Zeynep Aksoy");

        List<Task> opened = newest((int) (count("task") - before));
        assertThat(opened).hasSize(3).allMatch(task -> task.title().equals("Kalıp sökümü")
                && task.status() == TaskStatus.ASSIGNED && task.assignerId().equals(director.id())
                && task.closureApproverId().equals(quality.id()));
        assertThat(opened).extracting(Task::assigneeId)
                .containsExactly(engineer.id(), quality.id(), foreman.id());
        long no = opened.get(0).refNo();
        assertThat(lastTo(director)).isEqualTo("3 iş açıldı: Kalıp sökümü\n*#" + no + "* → Murat Kaya\n*#" + (no + 1)
                + "* → Zeynep Aksoy\n*#" + (no + 2) + "* → Murat Yıldız\nKapanış onayı: Zeynep Aksoy");
        assertThat(lastTo(engineer)).startsWith("Yeni iş *#" + no + "*: Kalıp sökümü");
        assertThat(lastTo(quality)).startsWith("Yeni iş *#" + (no + 1) + "*: Kalıp sökümü");
        assertThat(lastTo(foreman)).startsWith("Yeni iş *#" + (no + 2) + "*: Kalıp sökümü");

        // Each answers for their own: one accepting says nothing about the others.
        say(foreman, "kabul yarın");
        assertThat(reload(opened.get(2)).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(reload(opened.get(0)).status()).isEqualTo(TaskStatus.ASSIGNED);

        say(director, "verdiklerim");
        assertThat(lastTo(director)).isEqualTo("Verdiğiniz açık işler (3):\n#" + no + " Kalıp sökümü — Murat Kaya · "
                + "kabul bekleniyor\n#" + (no + 1) + " Kalıp sökümü — Zeynep Aksoy · kabul bekleniyor\n#" + (no + 2)
                + " Kalıp sökümü — Murat Yıldız · termin " + DAY.format(tasks.today().plusDays(1)));
    }

    @Test
    void nothingIsOpenedUnlessEverybodyNamedIsKnownAndNobodyTwice() throws Exception {
        long before = count("task");

        say(director, "iş ver Murat Kaya, Ahmet: Kalıp sökümü");
        assertThat(lastTo(director)).startsWith("*Ahmet*: ");
        say(director, "iş ver Zeynep, Murat: Kalıp sökümü");
        assertThat(lastTo(director)).startsWith("*Murat*: ");
        assertThat(count("task")).isEqualTo(before);

        // The same person named twice gets it once.
        say(director, "iş ver Zeynep Aksoy, zeynep aksoy: Numune alımı");
        assertThat(count("task")).isEqualTo(before + 1);
        assertThat(lastTo(director)).startsWith("*#" + newest(1).get(0).refNo() + "* açıldı → Zeynep Aksoy");

        say(engineer, "verdiklerim");
        assertThat(lastTo(engineer)).isEqualTo("Verdiğiniz açık iş yok.");
    }

    @Test
    void aTaskOpenedForAnotherIsItsOwnTaskAndItsEndIsHeardWhereItBelongs() throws Exception {
        Task job = accepted("Karot alımı");
        long no = job.refNo();

        // The holder needs something bought before the job can be done.
        say(engineer, "bağlı iş " + no + " Murat Yıldız: Karot makinesi kiralama");

        Task linked = newest(1).get(0);
        long sub = linked.refNo();
        assertThat(linked.assignerId()).isEqualTo(engineer.id());
        assertThat(linked.assigneeId()).isEqualTo(foreman.id());
        assertThat(taskRepository.findParent(ORG, linked.id())).map(Task::id).contains(job.id());
        assertThat(lastTo(engineer)).isEqualTo("*#" + sub + "* açıldı → Murat Yıldız\nKarot makinesi kiralama\n*#" + no
                + "* işine bağlı: Karot alımı");
        assertThat(lastTo(foreman)).startsWith("Yeni iş *#" + sub + "*: Karot makinesi kiralama")
                .endsWith("Bağlı olduğu iş: *#" + no + "* Karot alımı");
        // Whoever gave the job hears what was opened for it.
        assertThat(lastTo(director)).isEqualTo("*#" + no + "* işine bağlı iş açıldı — Murat Kaya\nKarot alımı\n*#"
                + sub + "* → Murat Yıldız: Karot makinesi kiralama");

        say(engineer, "işlerim");
        assertThat(lastTo(engineer)).contains("#" + no + " Karot alımı — termin "
                + DAY.format(tasks.today().plusDays(2)) + " (bağlı açık iş: #" + sub + ")");
        say(foreman, "işlerim");
        assertThat(lastTo(foreman)).contains("#" + sub + " Karot makinesi kiralama — kabulünüzü bekliyor (bağlı: #"
                + no + ")");
        say(engineer, "verdiklerim");
        assertThat(lastTo(engineer)).isEqualTo("Verdiğiniz açık işler (1):\n#" + sub
                + " Karot makinesi kiralama — Murat Yıldız · kabul bekleniyor (bağlı: #" + no + ")");

        // Reporting the job done while that is still open is said, not forbidden.
        photo(engineer, "yaptım " + no);
        assertThat(reload(job).status()).isEqualTo(TaskStatus.DONE_REPORTED);
        assertThat(lastTo(engineer)).endsWith("Dikkat: bu işe bağlı 1 iş hâlâ açık: #" + sub);
        assertThat(lastTo(director)).endsWith("Dikkat: bu işe bağlı 1 iş hâlâ açık: #" + sub);

        say(foreman, "kabul " + sub + " yarın");
        photo(foreman, "yaptım " + sub);
        say(engineer, "onay " + sub);

        assertThat(reload(linked).status()).isEqualTo(TaskStatus.CLOSED);
        assertThat(lastTo(director)).isEqualTo("*#" + sub + "* kapandı — *#" + no + "* işine bağlıydı.\n"
                + "Karot makinesi kiralama\nBu işe bağlı açık iş kalmadı.");
        // What is closed is no longer among what was handed out.
        say(engineer, "verdiklerim");
        assertThat(lastTo(engineer)).isEqualTo("Verdiğiniz açık iş yok.");
    }

    @Test
    void onlyThePeopleOnAnOpenJobOpenTasksForItAndOnlyOneStepDeep() throws Exception {
        Task job = accepted("Karot alımı");
        long no = job.refNo();
        long before = count("task");

        say(quality, "bağlı iş " + no + " Murat Yıldız: Karot makinesi kiralama");
        assertThat(lastTo(quality)).isEqualTo("*#" + no + "* Bu işlemi bu işte siz yapamazsınız.");
        // Somebody it does not belong to is not even asked for the rest.
        say(quality, "bağlı iş " + no);
        assertThat(lastTo(quality)).isEqualTo("*#" + no + "* Bu işlemi bu işte siz yapamazsınız.");

        // Without the rest it is asked for, and the answer completes it.
        say(director, "bağlı iş " + no);
        assertThat(lastTo(director)).startsWith("Şöyle yazın: *bağlı iş " + no + " Ad Soyad: iş tanımı*");
        say(director, "Murat Yıldız, Zeynep Aksoy: Numune kabı temini");
        assertThat(count("task")).isEqualTo(before + 2);
        List<Task> linked = newest(2);
        assertThat(linked).allMatch(task -> taskRepository.findParent(ORG, task.id()).isPresent());
        assertThat(lastTo(director)).isEqualTo("2 iş açıldı: Numune kabı temini\n*#" + linked.get(0).refNo()
                + "* → Murat Yıldız\n*#" + linked.get(1).refNo() + "* → Zeynep Aksoy\n*#" + no
                + "* işine bağlı: Karot alımı");
        // The holder of the job hears it once, with both.
        assertThat(lastTo(engineer)).isEqualTo("*#" + no + "* işine bağlı iş açıldı — Halil Demir\nKarot alımı\n*#"
                + linked.get(0).refNo() + "* → Murat Yıldız: Numune kabı temini\n*#" + linked.get(1).refNo()
                + "* → Zeynep Aksoy: Numune kabı temini");

        long sub = linked.get(0).refNo();
        say(foreman, "bağlı iş " + sub + " Zeynep Aksoy: Kap etiketi");
        assertThat(lastTo(foreman)).startsWith("*#" + sub + "* zaten *#" + no + "* işine bağlı; bağlı işe bağlı iş "
                + "açılamaz.");

        jdbc.sql("UPDATE task SET status = 'CANCELLED' WHERE id = :id").param("id", job.id()).update();
        say(director, "bağlı iş " + no + " Murat Yıldız: Başka bir şey");
        assertThat(lastTo(director)).isEqualTo("*#" + no + "* Bu iş şu an bu işleme uygun durumda değil.");
        say(director, "bağlı iş " + no);
        assertThat(lastTo(director)).isEqualTo("*#" + no + "* Bu iş şu an bu işleme uygun durumda değil.");
        assertThat(count("task")).isEqualTo(before + 2);
    }

    // ---------- nonconformances and observations ----------

    @Test
    void aNonconformanceIsOpenedGivenAcceptedProvedAndClosedLikeATaskUnderItsOwnName() throws Exception {
        long before = count("task");

        say(quality, "ncr Murat Kaya: 3. kat kolon paspayı yetersiz");

        Task ncr = newest(1).get(0);
        long no = ncr.refNo();
        assertThat(count("task")).isEqualTo(before + 1);
        assertThat(ncr.kind()).isEqualTo(TaskKind.NCR);
        assertThat(ncr.assignerId()).isEqualTo(quality.id());
        assertThat(ncr.assigneeId()).isEqualTo(engineer.id());
        assertThat(lastTo(quality)).isEqualTo("NCR *#" + no + "* açıldı → Murat Kaya\n3. kat kolon paspayı yetersiz");
        assertThat(lastTo(engineer)).startsWith("Yeni NCR *#" + no + "*: 3. kat kolon paspayı yetersiz\n"
                + "Veren: Zeynep Aksoy");

        say(engineer, "kabul " + no + " 3 gün");
        say(engineer, "işlerim");
        assertThat(lastTo(engineer)).contains("#" + no + " [NCR] 3. kat kolon paspayı yetersiz — termin "
                + DAY.format(tasks.today().plusDays(3)));
        say(quality, "ncrlar");
        assertThat(lastTo(quality)).isEqualTo("Açık NCR'lar (1):\n#" + no + " 3. kat kolon paspayı yetersiz — "
                + "Murat Kaya · termin " + DAY.format(tasks.today().plusDays(3)) + " (açan: Zeynep Aksoy)");
        say(quality, "gözlemler");
        assertThat(lastTo(quality)).isEqualTo("Açık gözlem yok.");

        // Closed only with evidence, and by whoever opened it.
        say(engineer, "yaptım " + no);
        assertThat(reload(ncr).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(lastTo(engineer)).contains("fotoğraf gerekli");
        photo(engineer, "yaptım " + no);
        assertThat(reload(ncr).status()).isEqualTo(TaskStatus.DONE_REPORTED);
        say(quality, "onay " + no);

        assertThat(reload(ncr).status()).isEqualTo(TaskStatus.CLOSED);
        say(quality, "ncrlar");
        assertThat(lastTo(quality)).isEqualTo("Açık NCR yok.");
    }

    @Test
    void anObservationGoesToSeveralAndTheDeskSeesAllWhileOthersSeeOnlyTheirOwn() throws Exception {
        people.setAdmin(ORG, director.id(), true);

        say(quality, "gözlem Murat Kaya, Murat Yıldız: Cephe iskelesinde korkuluk eksik");

        List<Task> opened = newest(2);
        long no = opened.get(0).refNo();
        assertThat(opened).allMatch(task -> task.kind() == TaskKind.OBSERVATION);
        assertThat(lastTo(quality)).isEqualTo("2 gözlem açıldı: Cephe iskelesinde korkuluk eksik\n*#" + no
                + "* → Murat Kaya\n*#" + (no + 1) + "* → Murat Yıldız");
        assertThat(lastTo(foreman)).startsWith("Yeni gözlem *#" + (no + 1) + "*: Cephe iskelesinde korkuluk eksik");

        say(director, "gözlemler");
        assertThat(lastTo(director)).isEqualTo("Açık gözlemler (2):\n#" + no + " Cephe iskelesinde korkuluk eksik — "
                + "Murat Kaya · kabul bekleniyor (açan: Zeynep Aksoy)\n#" + (no + 1)
                + " Cephe iskelesinde korkuluk eksik — Murat Yıldız · kabul bekleniyor (açan: Zeynep Aksoy)");
        // Somebody who is no admin sees the one that is theirs.
        say(foreman, "gözlemler");
        assertThat(lastTo(foreman)).isEqualTo("Açık gözlemler (1):\n#" + (no + 1)
                + " Cephe iskelesinde korkuluk eksik — Murat Yıldız · kabul bekleniyor (açan: Zeynep Aksoy)");
        say(foreman, "ncrlar");
        assertThat(lastTo(foreman)).isEqualTo("Açık NCR yok.");
        // An ordinary task is neither.
        say(quality, "iş ver Murat Yıldız: Numune kabı");
        say(director, "gözlemler");
        assertThat(lastTo(director)).startsWith("Açık gözlemler (2):");
        say(quality, "verdiklerim");
        assertThat(lastTo(quality)).contains("#" + no + " [Gözlem] Cephe iskelesinde korkuluk eksik — Murat Kaya")
                .contains(" Numune kabı — Murat Yıldız").doesNotContain("[Gözlem] Numune");
    }

    @Test
    void openingOneWithoutTheRestIsAskedForAndTalkAboutThemOpensNothing() throws Exception {
        long before = count("task");

        say(quality, "ncr");
        assertThat(lastTo(quality)).startsWith("Şöyle yazın: *ncr Ad Soyad: uygunsuzluk tanımı*");
        say(quality, "Murat Kaya: Numune alınmadı");
        assertThat(count("task")).isEqualTo(before + 1);
        assertThat(newest(1).get(0).kind()).isEqualTo(TaskKind.NCR);

        say(quality, "gözlem");
        assertThat(lastTo(quality)).startsWith("Şöyle yazın: *gözlem Ad Soyad: gözlem tanımı*");
        say(quality, "hayır");

        say(quality, "NCR açmak istiyorum");
        say(quality, "ncr Ahmet: Numune alınmadı");
        assertThat(count("task")).isEqualTo(before + 1);
    }

    @Test
    void whileShowingPicturesIsOffAPictureOnATaskIsToldInWords() throws Exception {
        Task task = accepted("Perde betonu");
        long no = task.refNo();

        photo(director, "foto ekle " + no + " çatlak sol köşede");

        assertThat(taskRepository.countGuidePictures(ORG, task.id())).isEqualTo(1);
        assertThat(lastTo(director)).isEqualTo("*#" + no + "* işine 1 açıklama fotoğrafı eklendi. "
                + "Murat Kaya adlı kişiye bildirildi.");
        assertThat(lastTo(engineer)).isEqualTo("*#" + no + "* işine 1 açıklama fotoğrafı eklendi — Halil Demir\n"
                + "Perde betonu\nçatlak sol köşede");
        say(engineer, "foto " + no);
        assertThat(lastTo(engineer)).isEqualTo("*#" + no
                + "* için 1 fotoğraf kayıtlı. Fotoğraf gösterme henüz açık değil.");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM outbound_message WHERE relay_chat_id IS NOT NULL")
                .query(Long.class).single()).isZero();
    }

    @Test
    void aLoosePictureIsAskedWhichTaskItIsForAndWhetherItShowsOrProves() throws Exception {
        photo(engineer, null);

        assertThat(lastTo(engineer)).isEqualTo("Fotoğraf alındı. Hangi işe ait olduğunu yazın: iş bittiyse "
                + "*yaptım 12*, yapılacak işi anlatıyorsa *foto ekle 12* (12 yerine iş numarası). "
                + "Son 30 dakikada gönderdiğiniz fotoğraflar o işe eklenir.");
    }

    @Test
    void theRestOfAnAlbumJoinsTheReportQuietly() throws Exception {
        Task task = accepted("Perde betonu");
        photo(engineer, "yaptım " + task.refNo());
        long queued = count("outbound_message");

        photo(engineer, null);
        photo(engineer, null);

        assertThat(taskRepository.countEvidence(ORG, task.id())).isEqualTo(3);
        assertThat(count("outbound_message")).isEqualTo(queued);
        assertThat(statuses()).containsOnly("HANDLED");
    }

    @Test
    void severalLoosePhotosGetOneQuestionNotOneEach() throws Exception {
        photo(engineer, null);
        photo(engineer, null);
        photo(engineer, "kat planı");
        assertThat(count("outbound_message")).isEqualTo(1);
        assertThat(lastTo(engineer)).startsWith("Fotoğraf alındı.");
    }

    @Test
    void aVoiceNoteIsNeitherACommandNorEvidence() throws Exception {
        Task task = accepted("Perde betonu");

        voice(engineer);
        assertThat(lastTo(engineer)).isEqualTo("Sesli mesajları henüz okuyamıyorum; lütfen yazarak gönderin.");
        say(engineer, "yaptım " + task.refNo());

        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(taskRepository.countEvidence(ORG, task.id())).isZero();
        assertThat(lastTo(engineer)).contains("fotoğraf gerekli");
    }

    // ---------- refusals ----------

    @Test
    void aRefusedCommandIsAnsweredAndUndoesOnlyItself() throws Exception {
        Task task = assigned("Kolon donatısı");

        // Refused inside the service, after it had joined the message's transaction.
        say(engineer, "kabul " + task.refNo() + " 01.01.2020");
        assertThat(lastTo(engineer)).isEqualTo("*#" + task.refNo() + "* Termin geçmiş bir tarih olamaz.");
        // The holder cannot approve their own work.
        say(engineer, "onay " + task.refNo());
        assertThat(lastTo(engineer)).isEqualTo("*#" + task.refNo() + "* Bu iş şu an bu işleme uygun durumda değil.");

        assertThat(reload(task).status()).isEqualTo(TaskStatus.ASSIGNED);
        assertThat(statuses()).containsOnly("HANDLED");
        assertThat(count("task_event WHERE task_id = '" + task.id() + "'")).isEqualTo(1);
    }

    @Test
    void somebodyWhoIsNotAPartyLearnsNothingAboutTheTask() throws Exception {
        Task task = assigned("Gizli keşif: B2 bodrum su yalıtımı");

        say(quality, "kabul " + task.refNo() + " yarın");
        say(quality, "iptal " + task.refNo() + " 1");
        say(quality, "yaptım " + task.refNo());
        say(quality, "onay");

        assertThat(reload(task).status()).isEqualTo(TaskStatus.ASSIGNED);
        assertThat(allTo(quality)).isNotEmpty().allSatisfy(text -> assertThat(text).doesNotContain("Gizli"));
        assertThat(allTo(engineer)).isEmpty();
    }

    @Test
    void aCommandThatIsOnlyHalfThereAsksForTheRestAndChangesNothing() throws Exception {
        Task task = assigned("Kolon donatısı");
        long no = task.refNo();

        say(engineer, "kabul " + no);
        assertThat(lastTo(engineer)).startsWith("*#" + no + "* için tarih yazın");
        say(engineer, "kabul " + no + " haftaya bir ara");
        assertThat(lastTo(engineer)).startsWith("*#" + no + "* için tarih yazın");
        say(engineer, "ret " + no);
        assertThat(lastTo(engineer)).startsWith("*#" + no + "* için neden seçin").contains("1 — Yetiştiremiyorum");
        say(engineer, "ret " + no + " 9");
        assertThat(lastTo(engineer)).startsWith("*#" + no + "* için neden seçin");
        say(engineer, "kabul 999999 yarın");
        assertThat(lastTo(engineer)).isEqualTo("*#999999* numaralı iş bulunamadı.");
        say(director, "iş ver Murat Kaya");
        assertThat(lastTo(director)).startsWith("Şöyle yazın: *iş ver Ad Soyad: iş tanımı*");

        assertThat(reload(task).status()).isEqualTo(TaskStatus.ASSIGNED);
        assertThat(count("task")).isEqualTo(countTasksBefore + 1);
    }

    // ---------- declining, handing up, giving on ----------

    @Test
    void aDeclinedTaskGoesBackToWhoeverGaveItAndCanBeGivenToSomeoneElse() throws Exception {
        Task task = assigned("Kolon donatısı");
        long no = task.refNo();

        say(engineer, "ret " + no + " 3");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.REJECTED);
        assertThat(lastTo(director)).contains("reddedildi — Murat Kaya: Malzeme / ekipman yok");

        say(director, "aktar zeynep");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ASSIGNED);
        assertThat(reload(task).assigneeId()).isEqualTo(quality.id());
        assertThat(lastTo(quality)).startsWith("Yeni iş *#" + no + "*");
        assertThat(lastTo(engineer)).startsWith("*#" + no + "* başkasına verildi (Zeynep Aksoy)");
    }

    @Test
    void aTaskHandedUpReachesTheSuperiorWhoCanGiveMoreTime() throws Exception {
        Task task = accepted("Perde betonu");
        long no = task.refNo();

        say(engineer, "devret " + no + " 1");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ESCALATED);
        assertThat(reload(task).assigneeId()).isEqualTo(director.id());
        assertThat(lastTo(director)).startsWith("*#" + no + "* size devredildi — Murat Kaya: Yetiştiremiyorum");

        // Not later than the date it already has: refused, nothing moves.
        say(director, "süre " + no + " " + DAY.format(tasks.today().plusDays(2)));
        assertThat(lastTo(director)).contains("mevcut terminden sonra olmalı");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ESCALATED);

        say(director, "süre " + no + " " + DAY.format(tasks.today().plusDays(9)));
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(reload(task).assigneeId()).isEqualTo(engineer.id());
        assertThat(reload(task).dueDate()).isEqualTo(tasks.today().plusDays(9));
        assertThat(lastTo(engineer)).contains("ek süre verildi — Halil Demir").contains("İş sizde.");
    }

    @Test
    void supportIsAskedFromWhoeverIsNamedSuperiorOrNot() throws Exception {
        Task task = accepted("Perde betonu");
        long no = task.refNo();

        // Zeynep is not above Murat; being in the directory is what counts.
        say(engineer, "destek " + no + " Zeynep Aksoy");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ESCALATED);
        assertThat(reload(task).assigneeId()).isEqualTo(quality.id());
        assertThat(lastReason(task)).isEqualTo("NEEDS_SUPPORT");
        assertThat(lastTo(engineer)).isEqualTo("*#" + no + "* Zeynep Aksoy adlı kişiye iletildi (Destek gerekiyor).");
        assertThat(lastTo(quality)).startsWith("*#" + no + "* size iletildi — Murat Kaya: Destek gerekiyor\nPerde betonu");
        assertThat(lastTo(director)).startsWith("*#" + no + "* başkasına iletildi: Murat Kaya → Zeynep Aksoy");

        // Whoever received it decides, the way a superior would.
        say(quality, "süre " + no + " " + DAY.format(tasks.today().plusDays(9)));
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(reload(task).assigneeId()).isEqualTo(engineer.id());
    }

    @Test
    void handingOnToANamedPersonTakesTheReasonTypedAndAsksWhenThereIsNone() throws Exception {
        Task task = accepted("Perde betonu");
        long no = task.refNo();

        say(engineer, "devret " + no + " zeynep");
        assertThat(lastTo(engineer)).startsWith("*#" + no + "* için neden seçin; numarasıyla yazın, ör. *devret "
                + no + " zeynep 1*:");
        say(engineer, "devret " + no + " zeynep 9");
        assertThat(lastTo(engineer)).startsWith("*#" + no + "* için neden seçin");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);

        say(engineer, "devret " + no + " zeynep 2");
        assertThat(reload(task).assigneeId()).isEqualTo(quality.id());
        assertThat(lastReason(task)).isEqualTo("NO_AUTHORITY");
    }

    @Test
    void supportCannotBeAskedFromSomebodyOutsideTheListOrFromOneself() throws Exception {
        Task task = accepted("Perde betonu");
        long no = task.refNo();
        people.setActive(ORG, foreman.id(), false);

        say(engineer, "destek " + no + " Ahmet Usta");
        assertThat(lastTo(engineer)).isEqualTo("\"Ahmet Usta\" adında kayıtlı kişi bulunamadı.");
        // Somebody who has left is not in the list any more.
        say(engineer, "destek " + no + " Murat Yıldız");
        assertThat(lastTo(engineer)).isEqualTo("\"Murat Yıldız\" adında kayıtlı kişi bulunamadı.");
        say(engineer, "destek " + no + " Murat Kaya");
        assertThat(lastTo(engineer)).isEqualTo("*#" + no + "* İş zaten o kişide.");

        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(reload(task).assigneeId()).isEqualTo(engineer.id());
        assertThat(allTo(quality)).isEmpty();
    }

    @Test
    void somebodyAtTheTopCanStillAskANamedPersonForSupport() throws Exception {
        say(quality, "iş ver Halil Demir: Hakediş onayı");
        Task task = onlyTask();

        say(director, "destek " + task.refNo() + " Murat Kaya");

        assertThat(reload(task).status()).isEqualTo(TaskStatus.ESCALATED);
        assertThat(reload(task).assigneeId()).isEqualTo(engineer.id());
    }

    @Test
    void somebodyWithNobodyAboveThemIsToldSo() throws Exception {
        say(quality, "iş ver Halil Demir: Hakediş onayı");
        Task task = onlyTask();
        say(director, "devret " + task.refNo() + " 2");
        assertThat(lastTo(director)).contains("üst amiriniz tanımlı değil");
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ASSIGNED);
    }

    // ---------- who and which ----------

    @Test
    void aNameThatFitsTwoPeopleOrNobodyHandsOutNothing() throws Exception {
        say(director, "iş ver Murat: Kalıp sökümü");
        assertThat(lastTo(director)).contains("birden fazla kişiye uyuyor").contains("Murat Kaya").contains("Murat Yıldız");
        say(director, "iş ver Ahmet: Kalıp sökümü");
        assertThat(lastTo(director)).isEqualTo("\"Ahmet\" adında kayıtlı kişi bulunamadı.");
        say(director, "iş ver Murat Kaya: Kalıp sökümü, onay: Hüseyin");
        assertThat(lastTo(director)).startsWith("Kapanış onayı için: \"Hüseyin\" adında");
        assertThat(count("task")).isEqualTo(countTasksBefore);

        // Enough of the name to mean one person is enough.
        say(director, "iş ver murat yıl: Kalıp sökümü");
        assertThat(onlyTask().assigneeId()).isEqualTo(foreman.id());
    }

    @Test
    void someoneWhoHasLeftCannotBeGivenWork() throws Exception {
        people.setActive(ORG, quality.id(), false);
        say(director, "iş ver Zeynep Aksoy: Numune alımı");
        assertThat(lastTo(director)).isEqualTo("\"Zeynep Aksoy\" adında kayıtlı kişi bulunamadı.");
        assertThat(count("task")).isEqualTo(countTasksBefore);
    }

    @Test
    void withTwoTasksWaitingTheNumberIsAskedForUnlessTheAnswerQuotesTheTasksMessage() throws Exception {
        say(director, "iş ver Murat Kaya: Birinci iş");
        say(director, "iş ver Murat Kaya: İkinci iş");
        sender.runOnce();
        List<Task> both = taskRepository.findHeldBy(ORG, engineer.id(), List.of(TaskStatus.ASSIGNED));
        Task second = both.stream().filter(t -> t.title().equals("İkinci iş")).findFirst().orElseThrow();
        Task first = both.stream().filter(t -> t.title().equals("Birinci iş")).findFirst().orElseThrow();

        say(engineer, "kabul yarın");
        assertThat(lastTo(engineer)).startsWith("Hangi iş? Bu mesajı yanıtlayıp numarasını yazın:")
                .contains("#" + first.refNo() + " Birinci iş").contains("#" + second.refNo() + " İkinci iş");
        assertThat(reload(second).status()).isEqualTo(TaskStatus.ASSIGNED);

        String sentId = jdbc.sql("""
                SELECT provider_message_id FROM outbound_message
                 WHERE person_id = :p AND task_id = :t AND body LIKE 'Yeni iş%'
                """).param("p", engineer.id()).param("t", second.id()).query(String.class).single();
        // Providers quote either the whole id or only its last part.
        answer(engineer, "kabul yarın", sentId.substring(sentId.lastIndexOf('_') + 1));
        assertThat(reload(second).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(reload(first).status()).isEqualTo(TaskStatus.ASSIGNED);
    }

    @Test
    void aMessageSentToSomebodyElseDoesNotLeadToItsTask() throws Exception {
        say(director, "iş ver Murat Kaya: Birinci iş");
        say(director, "iş ver Murat Kaya: İkinci iş");
        sender.runOnce();
        String sentToEngineer = jdbc.sql("""
                SELECT provider_message_id FROM outbound_message WHERE person_id = :p AND body LIKE 'Yeni iş%'
                 ORDER BY created_at LIMIT 1
                """).param("p", engineer.id()).query(String.class).single();

        answer(quality, "kabul yarın", sentToEngineer);

        assertThat(lastTo(quality)).startsWith("Bu komuta uyan bekleyen işiniz yok.");
        assertThat(taskRepository.findHeldBy(ORG, engineer.id(), List.of(TaskStatus.ASSIGNED))).hasSize(2);
    }

    // ---------- asking, and the morning summary ----------

    @Test
    void whatIsWaitingCoversReviewsAndSignOffsNotOnlyOnesOwnWork() throws Exception {
        Task reported = accepted("Perde betonu");
        photo(engineer, "yaptım " + reported.refNo());
        Task declined = assigned("Kolon donatısı");
        say(engineer, "ret " + declined.refNo() + " 1");

        say(director, "işlerim");

        assertThat(lastTo(director)).isEqualTo(
                "Kontrolünüzü bekleyenler (1):\n#" + reported.refNo() + " Perde betonu — Murat Kaya tamamladı: *onay "
                        + reported.refNo() + "* / *iade " + reported.refNo() + "*\n\n"
                        + "Reddedilen işleriniz (1):\n#" + declined.refNo() + " Kolon donatısı — Murat Kaya reddetti: *aktar "
                        + declined.refNo() + " Ad Soyad* / *iptal " + declined.refNo() + "*");
    }

    @Test
    void theMorningSummaryReachesOnlyPeopleWithSomethingWaitingOnceADay() throws Exception {
        accepted("Perde betonu");
        jdbc.sql("DELETE FROM outbound_message").update();
        ZoneId zone = ZoneId.of("Europe/Istanbul");
        ZonedDateTime monday = ZonedDateTime.of(2027, 1, 4, 9, 0, 0, 0, zone);

        assertThat(digestAt(monday.withHour(8).withMinute(29)).runOnce()).isZero();
        assertThat(digestAt(monday.withHour(11).withMinute(30)).runOnce()).isZero();
        assertThat(digestAt(monday.plusDays(6)).runOnce()).isZero(); // Sunday
        assertThat(count("outbound_message")).isZero();

        assertThat(digestAt(monday).runOnce()).isEqualTo(1);
        assertThat(digestAt(monday.plusMinutes(1)).runOnce()).isEqualTo(1);

        assertThat(count("outbound_message")).isEqualTo(1);
        assertThat(lastTo(engineer)).startsWith("Günaydın. Bugün sizi bekleyenler:\n\nÜzerinizdeki işler (1):");
        assertThat(jdbc.sql("SELECT chat_id FROM outbound_message").query(String.class).single())
                .isEqualTo(engineer.phone() + "@c.us");

        // The next working day is a new summary.
        assertThat(digestAt(monday.plusDays(1)).runOnce()).isEqualTo(1);
        assertThat(count("outbound_message")).isEqualTo(2);
    }

    // ---------- somebody we do not know ----------

    @Test
    void whatAStrangerWroteIsNotKept() throws Exception {
        String strangerChat = "905559990000@c.us";
        when(gateway.phoneOf(strangerChat)).thenReturn(Optional.of("905559990000"));
        // Other suites share the database; what matters is that this message adds nothing.
        long requestsBefore = count("support_request");
        ObjectNode event = envelope("X1", strangerChat, "özel bir mesaj");
        ObjectNode payload = (ObjectNode) event.get("payload");
        payload.put("hasMedia", true);
        payload.putObject("media").put("mimetype", "image/jpeg");
        payload.putObject("replyTo").put("id", "3EB0AAAAAAAA");
        deliver(event);
        assertThat(jdbc.sql("SELECT body FROM inbound_message").query(String.class).single())
                .isEqualTo("özel bir mesaj");

        processor.runOnce();

        assertThat(jdbc.sql("""
                SELECT status || '|' || COALESCE(body, '') || COALESCE(media_mime, '')
                       || COALESCE(reply_to_provider_id, '') || '|' || has_media
                  FROM inbound_message
                """).query(String.class).single().toLowerCase()).isIn("unknown_sender||false", "unknown_sender||f");
        assertThat(count("outbound_message")).isZero();
        // Requests from outside the directory are not taken unless switched on.
        assertThat(count("support_request")).isEqualTo(requestsBefore);
    }

    // ---------- answering by replying ----------

    @Test
    void theMenuOffersWhatFitsAndAReplyToOneOfItsMessagesIsThatAction() throws Exception {
        say(engineer, "Menü");
        assertThat(allTo(engineer)).extracting(line -> line.lines().findFirst().orElse(""))
                .containsExactly(
                        "Ne yapmak istersiniz? Aşağıdaki mesajlardan birini *yanıtlayın* (mesajı sağa kaydırın); "
                                + "komut yazmanız gerekmez.",
                        "*İşlerim* — bu mesajı yanıtlayın, üzerinizdeki işleri göstereyim.",
                        "*İş ver* — bu mesajı yanıtlayıp yazın: *Ad Soyad: iş tanımı*",
                        "*Talep bildir* — bir sorunu ya da isteği yöneticiye iletmek için yanıtlayıp yazın.",
                        "*Kişiler* — yanıtlayın, listede kayıtlı kişileri göstereyim.");

        // Handing out: only the name and the work are written.
        say(director, "yardım");
        sender.runOnce();
        answer(director, "Murat Kaya: Perde betonu", sentId(director, "*İş ver*%"));
        Task task = onlyTask();
        assertThat(task.assigneeId()).isEqualTo(engineer.id());
        assertThat(task.title()).isEqualTo("Perde betonu");

        // Accepting: the notice is answered with only the date.
        sender.runOnce();
        answer(engineer, "yarın", sentId(engineer, "Yeni iş%"));
        assertThat(reload(task).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(reload(task).dueDate()).isEqualTo(tasks.today().plusDays(1));

        // Reporting: now the menu offers it, and the photo is the whole answer.
        jdbc.sql("DELETE FROM outbound_message WHERE person_id = :p").param("p", engineer.id()).update();
        say(engineer, "menü");
        assertThat(allTo(engineer)).anyMatch(line -> line.startsWith("*Yaptım*"))
                .anyMatch(line -> line.startsWith("*Destek iste*"))
                .noneMatch(line -> line.startsWith("*Kabul et*"));
        sender.runOnce();
        photoAnswering(engineer, sentId(engineer, "*Yaptım*%"));
        assertThat(reload(task).status()).isEqualTo(TaskStatus.DONE_REPORTED);
        assertThat(taskRepository.countEvidence(ORG, task.id())).isEqualTo(1);

        // Approving: replying is the approval — but "no" under the offer is not.
        jdbc.sql("DELETE FROM outbound_message WHERE person_id = :p").param("p", director.id()).update();
        say(director, "menü");
        sender.runOnce();
        answer(director, "Hayır.", sentId(director, "*Onayla*%"));
        assertThat(reload(task).status()).isEqualTo(TaskStatus.DONE_REPORTED);
        assertThat(lastTo(director)).isEqualTo("Tamam, bir işlem yapmadım.");
        answer(director, "tamam", sentId(director, "*Onayla*%"));
        assertThat(reload(task).status()).isEqualTo(TaskStatus.CLOSED);
    }

    @Test
    void aQuestionIsAnsweredWithOnlyWhatWasMissing() throws Exception {
        say(director, "iş ver Murat Kaya: Birinci iş");
        say(director, "iş ver Murat Kaya: İkinci iş");
        List<Task> both = taskRepository.findHeldBy(ORG, engineer.id(), List.of(TaskStatus.ASSIGNED));
        Task first = both.stream().filter(t -> t.title().equals("Birinci iş")).findFirst().orElseThrow();
        Task second = both.stream().filter(t -> t.title().equals("İkinci iş")).findFirst().orElseThrow();

        // "Which one?" takes the number alone and keeps the date already given.
        say(engineer, "kabul yarın");
        sender.runOnce();
        answer(engineer, String.valueOf(second.refNo()), sentId(engineer, "Hangi iş?%"));
        assertThat(reload(second).status()).isEqualTo(TaskStatus.ACCEPTED);
        assertThat(reload(second).dueDate()).isEqualTo(tasks.today().plusDays(1));
        assertThat(reload(first).status()).isEqualTo(TaskStatus.ASSIGNED);

        // "Why?" takes the reason's number; it is not mistaken for a task number.
        say(engineer, "ret " + first.refNo());
        sender.runOnce();
        answer(engineer, "2", sentId(engineer, "*#" + first.refNo() + "* için neden seçin%"));
        assertThat(reload(first).status()).isEqualTo(TaskStatus.REJECTED);
        assertThat(lastReason(first)).isEqualTo(
                com.example.siteops.domain.ReasonCode.forUse(com.example.siteops.domain.ReasonCode.Use.CANNOT_DO)
                        .stream().sorted().toList().get(1).name());
    }

    @Test
    void aCommandTypedInAReplyStandsOnItsOwn() throws Exception {
        say(director, "iş ver Murat Kaya: Perde betonu");
        Task task = onlyTask();
        sender.runOnce();

        // The notice offers acceptance, but the person wrote another command:
        // it is read as that command, not as a date for accepting.
        answer(engineer, "ret", sentId(engineer, "Yeni iş%"));

        assertThat(reload(task).status()).isEqualTo(TaskStatus.ASSIGNED);
        assertThat(lastTo(engineer)).startsWith("*#" + task.refNo() + "* için neden seçin");
    }

    @Test
    void aReplyToAMessageSentToSomebodyElseIsNotAnAction() throws Exception {
        say(director, "menü");
        sender.runOnce();

        answer(foreman, "Murat Kaya: Perde betonu", sentId(director, "*İş ver*%"));

        assertThat(count("task")).isEqualTo(countTasksBefore);
        assertThat(lastTo(foreman)).startsWith("Anlayamadım.");
    }

    // ---------- the directory ----------

    @Test
    void onlyAnAdminAddsPeopleAndWhoeverIsAddedIsKnownFromTheirFirstMessage() throws Exception {
        String national = "05" + String.format("%09d", ThreadLocalRandom.current().nextInt(300_000_000, 599_999_999));
        String typed = national.substring(0, 4) + " " + national.substring(4, 7) + " " + national.substring(7);
        String stored = "90" + national.substring(1);
        long before = count("person");

        say(director, "kişi ekle Ayşe Yılmaz, " + typed);
        assertThat(lastTo(director)).isEqualTo("Listeye kişi eklemeyi yalnız yönetici yapabilir.");
        assertThat(count("person")).isEqualTo(before);

        people.setAdmin(ORG, director.id(), true);
        say(director, "Kişi ekle Ayşe  Yılmaz, " + typed + ", amir: Murat Kaya");
        assertThat(lastTo(director)).startsWith("*Ayşe Yılmaz* listeye eklendi. Amiri: Murat Kaya.");
        Person added = people.findByInternationalPhone(ORG, stored).orElseThrow();
        assertThat(added.fullName()).isEqualTo("Ayşe Yılmaz");
        assertThat(added.managerId()).isEqualTo(engineer.id());
        assertThat(people.isAdmin(ORG, added.id())).isFalse();
        // Nothing is sent to the new number by adding it.
        assertThat(count("outbound_message WHERE person_id = '" + added.id() + "'")).isZero();

        // The same number or the same name is not added twice.
        say(director, "kişi ekle Başka Biri, " + typed);
        assertThat(lastTo(director)).isEqualTo("Bu numara zaten kayıtlı: Ayşe Yılmaz");
        say(director, "kişi ekle ayşe yılmaz, 0532 000 00 01");
        assertThat(lastTo(director)).startsWith("\"ayşe yılmaz\" adıyla kayıtlı biri var.");
        say(director, "kişi ekle Numarasız Kişi");
        assertThat(lastTo(director)).startsWith("Şöyle yazın: *kişi ekle Ad Soyad, 0532 123 45 67*");
        assertThat(count("person")).isEqualTo(before + 1);

        // Work can be given to them at once, and they are answered when they write.
        say(director, "iş ver Ayşe Yılmaz: Kalıp yağı");
        when(gateway.phoneOf(added.phone() + "@c.us")).thenReturn(Optional.of(added.phone()));
        say(added, "işlerim");
        assertThat(lastTo(added)).contains("Kalıp yağı");
    }

    @Test
    void theMenuOffersAddingPeopleOnlyToAnAdminAndTheAnswerIsJustTheNameAndNumber() throws Exception {
        say(engineer, "menü");
        assertThat(allTo(engineer)).noneMatch(line -> line.startsWith("*Kişi ekle*"));

        people.setAdmin(ORG, director.id(), true);
        say(director, "menü");
        // Two people's menus are more than one sending round carries.
        sender.runOnce();
        sender.runOnce();
        String national = "5" + String.format("%09d", ThreadLocalRandom.current().nextInt(300_000_000, 599_999_999));
        answer(director, "Kemal Usta, " + national, sentId(director, "*Kişi ekle*%"));

        assertThat(people.findByInternationalPhone(ORG, "90" + national)).map(Person::fullName).contains("Kemal Usta");
    }

    @Test
    void theListOfPeopleShowsNamesAndSuperiorsButNoPhoneNumber() throws Exception {
        say(foreman, "kişiler");

        String list = lastTo(foreman);
        assertThat(list).startsWith("Kayıtlı kişiler (4):")
                .contains("Murat Yıldız — amiri: Murat Kaya")
                .contains("Halil Demir\n");
        assertThat(list).doesNotContainPattern("[0-9]{7,}");
    }

    // ---------- helpers ----------

    /** The provider's id of a message already sent to this person, found by how its text starts. */
    private String sentId(Person person, String like) {
        return jdbc.sql("""
                SELECT provider_message_id FROM outbound_message
                 WHERE person_id = :p AND body LIKE :like AND provider_message_id IS NOT NULL
                 ORDER BY created_at DESC LIMIT 1
                """).param("p", person.id()).param("like", like).query(String.class).single();
    }

    /** A photo with no words, sent as a reply to one of our messages. */
    private void photoAnswering(Person who, String quotedId) throws Exception {
        ObjectNode event = envelope(next(), who.phone() + "@c.us", null);
        ObjectNode payload = (ObjectNode) event.get("payload");
        payload.put("hasMedia", true);
        payload.putObject("media").putNull("url").put("mimetype", "image/jpeg");
        payload.putObject("replyTo").put("id", quotedId);
        deliver(event);
        processor.runOnce();
    }

    private long countTasksBefore;

    @BeforeEach
    void rememberTaskCount() {
        countTasksBefore = count("task");
    }

    private Person person(String name, UUID managerId) {
        Person person = people.add(ORG, name, randomPhone(), managerId);
        when(gateway.phoneOf(person.phone() + "@c.us")).thenReturn(Optional.of(person.phone()));
        return person;
    }

    private Task assigned(String title) {
        return tasks.assign(ORG, TaskKind.TASK, title, null, director.id(), engineer.id(), null);
    }

    private Task accepted(String title) {
        Task task = assigned(title);
        return tasks.apply(ORG, task.id(), new TaskCommand.Accept(engineer.id(), tasks.today().plusDays(2)));
    }

    private String lastReason(Task task) {
        return jdbc.sql("SELECT reason_code FROM task_event WHERE task_id = :t ORDER BY created_at DESC, id DESC LIMIT 1")
                .param("t", task.id()).query(String.class).single();
    }

    /** The tasks opened last, oldest number first. */
    private List<Task> newest(int howMany) {
        List<Long> numbers = jdbc.sql("SELECT ref_no FROM task WHERE org_id = :org ORDER BY ref_no DESC LIMIT :n")
                .param("org", ORG).param("n", howMany).query(Long.class).list();
        return numbers.stream().sorted().map(no -> taskRepository.findByRefNo(ORG, no).orElseThrow()).toList();
    }

    private Task reload(Task task) {
        return taskRepository.find(ORG, task.id()).orElseThrow();
    }

    /** The one task created since this test began. */
    private Task onlyTask() {
        List<UUID> ids = jdbc.sql("SELECT id FROM task ORDER BY created_at DESC, ref_no DESC LIMIT :n")
                .param("n", count("task") - countTasksBefore).query(UUID.class).list();
        assertThat(ids).hasSize(1);
        return taskRepository.find(ORG, ids.get(0)).orElseThrow();
    }

    private DailyDigest digestAt(ZonedDateTime moment) {
        return new DailyDigest(properties, taskRepository, people, conversation, outboundStore,
                Clock.fixed(moment.toInstant(), ZoneId.of("UTC")), "Europe/Istanbul", true, "08:30",
                Duration.ofHours(3), Set.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
                        DayOfWeek.THURSDAY, DayOfWeek.FRIDAY, DayOfWeek.SATURDAY));
    }

    private void say(Person who, String text) throws Exception {
        deliver(envelope(next(), who.phone() + "@c.us", text));
        processor.runOnce();
    }

    private void answer(Person who, String text, String quotedId) throws Exception {
        ObjectNode event = envelope(next(), who.phone() + "@c.us", text);
        ((ObjectNode) event.get("payload")).putObject("replyTo").put("id", quotedId);
        deliver(event);
        processor.runOnce();
    }

    /** A photo as it arrives when the gateway does not hand over the bytes. */
    private void photo(Person who, String caption) throws Exception {
        ObjectNode event = envelope(next(), who.phone() + "@c.us", caption);
        ObjectNode payload = (ObjectNode) event.get("payload");
        payload.put("hasMedia", true);
        payload.putObject("media").putNull("url").put("mimetype", "image/jpeg");
        deliver(event);
        processor.runOnce();
    }

    private void voice(Person who) throws Exception {
        ObjectNode event = envelope(next(), who.phone() + "@c.us", null);
        ObjectNode payload = (ObjectNode) event.get("payload");
        payload.put("hasMedia", true);
        payload.putObject("media").putNull("url").put("mimetype", "audio/ogg; codecs=opus");
        deliver(event);
        processor.runOnce();
    }

    private String next() {
        return "M" + sequence.incrementAndGet();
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

    /** The newest message queued for a person; queue order is the order things happened in. */
    private String lastTo(Person person) {
        List<String> all = jdbc.sql("""
                SELECT body FROM outbound_message WHERE person_id = :p
                 ORDER BY created_at DESC, dedupe_key DESC LIMIT 1
                """).param("p", person.id()).query(String.class).list();
        assertThat(all).as("a message for " + person.fullName()).hasSize(1);
        return all.get(0);
    }

    private List<String> statuses() {
        return jdbc.sql("SELECT DISTINCT status FROM inbound_message").query(String.class).list();
    }

    private long count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }

    private static String randomPhone() {
        return "9053" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
    }
}
