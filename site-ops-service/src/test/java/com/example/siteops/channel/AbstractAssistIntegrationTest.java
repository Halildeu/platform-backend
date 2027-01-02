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

import com.example.siteops.conversation.MessageReader;
import com.example.siteops.conversation.Reading;
import com.example.siteops.conversation.ReadingRequest;
import com.example.siteops.service.Person;
import com.example.siteops.service.PersonDirectory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Words the line cannot make sense of, read by a reader. The reader is a
 * stand-in here: what is proven is what the line does with a reading, and
 * which words ever reach a reader. Run on H2 and on PostgreSQL.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "site-ops.waha.enabled=true",
        "site-ops.waha.base-url=http://waha.test",
        "site-ops.waha.api-key=synthetic-api-key",
        "site-ops.waha.session=saha",
        "site-ops.waha.hmac-key=synthetic-webhook-key",
        "site-ops.waha.org-id=5b1f0c1e-0000-4000-8000-0000000000ad",
        "site-ops.waha.send-gap=0ms",
        "site-ops.waha.polling-enabled=false",
        "site-ops.assist.enabled=true",
        "site-ops.assist.base-url=http://assist.test",
        "site-ops.assist.token=synthetic-assist-token",
        "site-ops.assist.persons=5b1f0c1e-0000-4000-8000-0000000a0001",
})
abstract class AbstractAssistIntegrationTest {

    private static final UUID ORG = UUID.fromString("5b1f0c1e-0000-4000-8000-0000000000ad");
    private static final UUID READ_FOR = UUID.fromString("5b1f0c1e-0000-4000-8000-0000000a0001");
    private static final String READ_FOR_PHONE = "905300000001";
    private static final String KEY = "synthetic-webhook-key";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private InboundProcessor processor;
    @Autowired
    private PersonDirectory people;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private ObjectMapper json;

    @MockitoBean
    private MessagingGateway gateway;
    @MockitoBean
    private MessageReader reader;

    private final AtomicInteger sequence = new AtomicInteger();
    private Person director;
    private Person foreman;
    private long tasksBefore;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM outbound_message").update();
        jdbc.sql("DELETE FROM inbound_message").update();
        jdbc.sql("DELETE FROM channel_identity").update();
        jdbc.sql("DELETE FROM support_request WHERE org_id = :org").param("org", ORG).update();
        // What one scenario left waiting on the person named must not answer the next one's command.
        for (String table : List.of("task_guide_picture", "task_message_evidence", "task_evidence", "task_event",
                "task")) {
            jdbc.sql("DELETE FROM " + table + " WHERE org_id = :org").param("org", ORG).update();
        }
        jdbc.sql("UPDATE person SET active = FALSE").update();
        // The one person the configuration names has to keep the same id between runs.
        if (people.find(ORG, READ_FOR).isEmpty()) {
            jdbc.sql("""
                    INSERT INTO person (id, org_id, full_name, phone, manager_id, active, created_at)
                    VALUES (:id, :org, 'Halil Demir', :phone, NULL, TRUE, :now)
                    """).param("id", READ_FOR).param("org", ORG).param("phone", READ_FOR_PHONE)
                    .param("now", OffsetDateTime.now()).update();
        }
        jdbc.sql("UPDATE person SET active = TRUE WHERE id = :id").param("id", READ_FOR).update();
        people.setAdmin(ORG, READ_FOR, true);
        director = people.find(ORG, READ_FOR).orElseThrow();
        when(gateway.phoneOf(READ_FOR_PHONE + "@c.us")).thenReturn(Optional.of(READ_FOR_PHONE));
        foreman = person("Murat Yıldız", director.id());
        when(gateway.sendText(anyString(), anyString(), any())).thenReturn(Optional.of("true_x_3EB000000001"));
        tasksBefore = count("task");
    }

    @Test
    void lookingSomethingUpRunsAtOnce() throws Exception {
        reads(new Reading(Reading.Kind.COMMAND, "kişiler", null));

        say(director, "kimler kayıtlı acaba");

        assertThat(lastTo(director)).startsWith("Kayıtlı kişiler (2):");
    }

    @Test
    void aCommandThatChangesSomethingIsPutToTheWriterAndRunsOnTheirYes() throws Exception {
        reads(new Reading(Reading.Kind.COMMAND, "iş ver Murat Yıldız: Korkuluk montajı", null));

        say(director, "Murat ustaya korkuluk montajını verelim");

        assertThat(lastTo(director)).isEqualTo("Şunu yapmamı mı istiyorsunuz?\n"
                + "*iş ver Murat Yıldız: Korkuluk montajı*\nDoğruysa *evet* yazın; değilse ne istediğinizi yazın.");
        assertThat(count("task")).isEqualTo(tasksBefore);

        say(director, "Evet");

        assertThat(count("task")).isEqualTo(tasksBefore + 1);
        assertThat(lastTo(foreman)).startsWith("Yeni iş");
        // The yes is an answer to the line's own question: it never leaves the service.
        verify(reader, times(1)).read(any());
    }

    @Test
    void anythingButYesLeavesItUndoneAndIsReadAgain() throws Exception {
        reads(new Reading(Reading.Kind.COMMAND, "iş ver Murat Yıldız: Korkuluk montajı", null));
        say(director, "Murat ustaya korkuluk montajını verelim");

        reads(new Reading(Reading.Kind.ASK, null, "Korkuluk montajını kime verelim?"));
        say(director, "yok ona değil başkasına");

        assertThat(lastTo(director)).isEqualTo("Korkuluk montajını kime verelim?");
        assertThat(count("task")).isEqualTo(tasksBefore);
        verify(reader, times(2)).read(any());
    }

    @Test
    void noUnderAProposalDoesNothingAndIsNotRead() throws Exception {
        reads(new Reading(Reading.Kind.COMMAND, "iş ver Murat Yıldız: Korkuluk montajı", null));
        say(director, "Murat ustaya korkuluk montajını verelim");

        say(director, "hayır");

        assertThat(lastTo(director)).isEqualTo("Tamam, bir işlem yapmadım.");
        assertThat(count("task")).isEqualTo(tasksBefore);
        verify(reader, times(1)).read(any());
    }

    @Test
    void aQuestionFromTheReaderGoesBackAsItIs() throws Exception {
        reads(new Reading(Reading.Kind.ASK, null, "Hangi işi kastediyorsunuz?"));

        say(director, "şu iş ne oldu");

        assertThat(lastTo(director)).isEqualTo("Hangi işi kastediyorsunuz?");
    }

    @Test
    void whenTheReaderSaysNothingTheLineAnswersAsBefore() throws Exception {
        when(reader.read(any())).thenReturn(Optional.empty());
        say(director, "bugün hava çok güzel oldu");
        assertThat(lastTo(director)).startsWith("Anlayamadım.");

        reads(new Reading(Reading.Kind.NONE, null, null));
        say(director, "yarın da güzel olacak galiba");
        assertThat(lastTo(director)).startsWith("Anlayamadım.");

        when(reader.read(any())).thenThrow(new IllegalStateException("reader down"));
        say(director, "öbür gün belli değil ama");
        assertThat(lastTo(director)).startsWith("Anlayamadım.");
        assertThat(count("inbound_message WHERE status = 'HANDLED'")).isEqualTo(3);
    }

    @Test
    void aReadingThatIsNoCommandIsNeverOffered() throws Exception {
        for (String command : List.of("merhaba dünya", "iş ver Murat Yıldız: {} kalıp",
                "iş ver Murat Yıldız: " + "a".repeat(200), "  ")) {
            reads(new Reading(Reading.Kind.COMMAND, command, null));
            say(director, "bir şeyler yapılsın artık " + next());
            assertThat(lastTo(director)).as(command).startsWith("Anlayamadım.");
        }
        assertThat(count("task")).isEqualTo(tasksBefore);
    }

    @Test
    void theWritersOwnRightsStillDecide() throws Exception {
        people.setAdmin(ORG, READ_FOR, false);
        reads(new Reading(Reading.Kind.COMMAND, "talep ata 1 Murat Yıldız, yarın", null));
        say(director, "birinci talebi Murat ustaya verelim yarına");

        say(director, "evet");

        assertThat(lastTo(director)).isEqualTo("Talepleri yalnız yönetici görür ve atar.");
        assertThat(count("task")).isEqualTo(tasksBefore);
    }

    @Test
    void onlyThePeopleNamedAreRead() throws Exception {
        say(foreman, "bugün hava çok güzel oldu");

        assertThat(lastTo(foreman)).startsWith("Anlayamadım.");
        verify(reader, never()).read(any());
    }

    @Test
    void commandsAnswersAndMediaNeverLeaveTheService() throws Exception {
        say(director, "işlerim");
        say(director, "talep Vinç arızalı");
        say(director, "Murat Yıldız, yarın");
        assertThat(count("task")).isEqualTo(tasksBefore + 1);
        ObjectNode voice = envelope(next(), READ_FOR_PHONE + "@c.us", "bunu bir dinle lütfen");
        ObjectNode payload = (ObjectNode) voice.get("payload");
        payload.put("hasMedia", true);
        payload.putObject("media").putNull("url").put("mimetype", "audio/ogg; codecs=opus");
        deliver(voice);
        processor.runOnce();

        verify(reader, never()).read(any());
    }

    @Test
    void theReaderIsGivenOnlyWhatTheWriterCouldSee() throws Exception {
        say(foreman, "bana özel bir not yazıyorum");
        reads(new Reading(Reading.Kind.ASK, null, "Ne yapmak istersiniz?"));
        say(director, "önce bir şey soracaktım");
        say(director, "şantiyede durum nedir bugün");

        ArgumentCaptor<ReadingRequest> asked = ArgumentCaptor.forClass(ReadingRequest.class);
        verify(reader, times(2)).read(asked.capture());
        ReadingRequest last = asked.getAllValues().get(1);
        assertThat(last.writer()).isEqualTo("Halil Demir");
        assertThat(last.admin()).isTrue();
        assertThat(last.message()).isEqualTo("şantiyede durum nedir bugün");
        assertThat(last.people()).containsExactly("Halil Demir", "Murat Yıldız");
        assertThat(last.commands()).contains("*işlerim*").contains("*talep ata 5 Ad Soyad, yarın*");
        assertThat(last.situation()).contains("Bekleyen talep yok.");
        assertThat(last.recent()).containsExactly("Kişi: önce bir şey soracaktım", "Hat: Ne yapmak istersiniz?");
        // No phone number, nobody else's words.
        assertThat(last.toString()).doesNotContain(foreman.phone()).doesNotContain(READ_FOR_PHONE)
                .doesNotContain("özel bir not");
    }

    @Test
    void anAnswerTheRulesCannotUseIsReadBeforeTheSameQuestionIsAskedAgain() throws Exception {
        say(director, "talep Vinç arızalı");
        say(director, "Murat Yıldız");
        // One step further is not being stuck: the rules asked for the date themselves.
        assertThat(lastTo(director)).contains("için termin de yazın");
        verify(reader, never()).read(any());
        completesWhatWasHalfDoneWith("2 gün");
        long sentBefore = count("outbound_message");

        say(director, "termin 2 gün olsun");

        assertThat(lastTo(director)).startsWith("Şunu yapmamı mı istiyorsunuz?\n*talep ata ")
                .contains(" Murat Yıldız, 2 gün*");
        // The same question is not sent a second time next to the proposal.
        assertThat(count("outbound_message")).isEqualTo(sentBefore + 1);
        assertThat(count("task")).isEqualTo(tasksBefore);
        ArgumentCaptor<ReadingRequest> asked = ArgumentCaptor.forClass(ReadingRequest.class);
        verify(reader, times(1)).read(asked.capture());
        assertThat(asked.getValue().message()).isEqualTo("termin 2 gün olsun");
        assertThat(asked.getValue().situation())
                .containsPattern("Yarım kalan komut \\(hat devamını sordu, yazanın cevabı işlenemedi\\): "
                        + "talep ata [0-9]+ Murat Yıldız, …");

        say(director, "evet");

        assertThat(count("task")).isEqualTo(tasksBefore + 1);
        assertThat(lastTo(foreman)).startsWith("Yeni iş");
        verify(reader, times(1)).read(any());
    }

    @Test
    void aQuestionAboutSuchAnAnswerKeepsTheCommandOpen() throws Exception {
        say(director, "talep Vinç arızalı");
        say(director, "Murat Yıldız");
        reads(new Reading(Reading.Kind.ASK, null, "Hangi gün bitsin? Örneğin cuma ya da 15.01 yazabilirsiniz."));

        say(director, "haftaya bir ara");

        assertThat(lastTo(director)).isEqualTo("Hangi gün bitsin? Örneğin cuma ya da 15.01 yazabilirsiniz.");
        assertThat(count("task")).isEqualTo(tasksBefore);

        say(director, "cuma");

        assertThat(count("task")).isEqualTo(tasksBefore + 1);
        verify(reader, times(1)).read(any());
    }

    @Test
    void whenTheReaderHasNothingTheSameQuestionIsAskedOnceAndStaysOpen() throws Exception {
        say(director, "talep Vinç arızalı");
        say(director, "Murat Yıldız");
        when(reader.read(any())).thenReturn(Optional.empty());
        long sentBefore = count("outbound_message");

        say(director, "haftaya bir ara");

        assertThat(lastTo(director)).contains("için termin de yazın");
        assertThat(count("outbound_message")).isEqualTo(sentBefore + 1);
        assertThat(count("inbound_message WHERE status = 'HANDLED'")).isEqualTo(3);

        say(director, "yarın");

        assertThat(count("task")).isEqualTo(tasksBefore + 1);
    }

    @Test
    void anUnusableAnswerFromSomebodyNotNamedIsNeverRead() throws Exception {
        say(foreman, "talep");
        String asked = lastTo(foreman);

        say(foreman, "ab");

        assertThat(lastTo(foreman)).isEqualTo(asked);
        verify(reader, never()).read(any());

        // The same words from the person named are read.
        say(director, "talep");
        say(director, "ab");
        verify(reader, times(1)).read(any());
    }

    @Test
    void aYesTypedInAHurryRunsTheCommandAndIsNotRead() throws Exception {
        // From the line's first day: "Evett" was read again, came back as the same
        // command, and the writer was asked the same thing three times.
        reads(new Reading(Reading.Kind.COMMAND, "iş ver Murat Yıldız: Karot kesimi tedariği", null));
        say(director, "Karot kesimi tedariğini Murat'a ata");

        say(director, "Evett");

        assertThat(count("task")).isEqualTo(tasksBefore + 1);
        assertThat(lastTo(director)).doesNotContain("Şunu yapmamı mı istiyorsunuz?");
        verify(reader, times(1)).read(any());
    }

    @Test
    void wordsUnderAPictureAreReadAndThePictureGoesWhereTheWriterThenSays() throws Exception {
        say(director, "iş ver Murat Yıldız: Karot kesimi");
        long no = jdbc.sql("SELECT MAX(ref_no) FROM task WHERE org_id = :org").param("org", ORG)
                .query(Long.class).single();
        reads(new Reading(Reading.Kind.COMMAND, "foto ekle " + no, null));

        photo(director, no + " nolu işe ait foto, bunu koy ki ne yapacağını anlasın");

        ArgumentCaptor<ReadingRequest> asked = ArgumentCaptor.forClass(ReadingRequest.class);
        verify(reader, times(1)).read(asked.capture());
        assertThat(asked.getValue().situation()).contains("fotoğrafın açıklaması olarak geldi");
        assertThat(asked.getValue().message()).isEqualTo(no + " nolu işe ait foto, bunu koy ki ne yapacağını anlasın");
        assertThat(lastTo(director)).startsWith("Şunu yapmamı mı istiyorsunuz?\n*foto ekle " + no + "*");
        assertThat(count("task_guide_picture WHERE org_id = '" + ORG + "'")).isZero();

        say(director, "evet");

        assertThat(count("task_guide_picture WHERE org_id = '" + ORG + "'")).isEqualTo(1);
        assertThat(lastTo(director)).startsWith("*#" + no + "* işine 1 açıklama fotoğrafı eklendi.");
        verify(reader, times(1)).read(any());
    }

    @Test
    void whatIsOpenedFromTheWordsUnderAPictureCarriesThatPicture() throws Exception {
        reads(new Reading(Reading.Kind.COMMAND, "ncr Murat Yıldız: Kolon paspayı yetersiz", null));

        photo(director, "Murat bu kolonun paspayı yetersiz, ncr açalım");

        assertThat(lastTo(director)).startsWith("Şunu yapmamı mı istiyorsunuz?\n*ncr Murat Yıldız: Kolon paspayı "
                + "yetersiz*");
        assertThat(count("task")).isEqualTo(tasksBefore);

        say(director, "evet");

        assertThat(count("task")).isEqualTo(tasksBefore + 1);
        long no = jdbc.sql("SELECT MAX(ref_no) FROM task WHERE org_id = :org").param("org", ORG)
                .query(Long.class).single();
        assertThat(lastTo(director)).isEqualTo("NCR *#" + no + "* açıldı → Murat Yıldız\nKolon paspayı yetersiz\n"
                + "Fotoğraf işe eklendi.");
        assertThat(count("task_guide_picture WHERE org_id = '" + ORG + "'")).isEqualTo(1);
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM task_guide_picture g JOIN inbound_message m
                    ON m.provider_message_id = g.provider_message_id
                 WHERE g.org_id = :org AND m.has_media = TRUE AND m.body LIKE 'Murat bu kolonun%'
                """).param("org", ORG).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void anOfferThatCameFromPlainWordsCarriesNoPictureSentBeforeIt() throws Exception {
        // A loose picture, then words that have nothing to do with it.
        photo(director, null);
        reads(new Reading(Reading.Kind.COMMAND, "iş ver Murat Yıldız: Karot kesimi", null));
        say(director, "Murat karot kesimini yapsın");

        say(director, "evet");

        assertThat(count("task")).isEqualTo(tasksBefore + 1);
        assertThat(lastTo(director)).doesNotContain("Fotoğraf");
        assertThat(count("task_guide_picture WHERE org_id = '" + ORG + "'")).isZero();
    }

    @Test
    void aPictureWithoutWordsOrFromSomebodyElseIsNotRead() throws Exception {
        photo(director, null);
        assertThat(lastTo(director)).startsWith("Fotoğraf alındı.");

        photo(foreman, "şu köşedeki çatlağa bakın lütfen");
        assertThat(lastTo(foreman)).startsWith("Fotoğraf alındı.");

        verify(reader, never()).read(any());
    }

    @Test
    void thanksAndGreetingsAreAnsweredInKindForEverybodyAndNeverRead() throws Exception {
        say(director, "Teşekkür");
        assertThat(lastTo(director)).isEqualTo("Rica ederim, kolay gelsin.");

        say(foreman, "Günaydın");
        assertThat(lastTo(foreman)).isEqualTo("Merhaba, kolay gelsin. Neler yapabileceğinizi görmek için *menü* yazın.");

        verify(reader, never()).read(any());
        // Counted for this suite's own site: the suites share one database.
        assertThat(count("support_request WHERE org_id = '" + ORG + "'")).isZero();
    }

    @Test
    void aSentenceThatOnlyBeginsWithACommandWordIsReadBeforeItIsRefused() throws Exception {
        reads(new Reading(Reading.Kind.ASK, null, "Hangi işi kabul ettiğinizi yazar mısınız?"));

        say(director, "Kabul ettim ben onu zaten dün");

        assertThat(lastTo(director)).isEqualTo("Hangi işi kabul ettiğinizi yazar mısınız?");
        ArgumentCaptor<ReadingRequest> asked = ArgumentCaptor.forClass(ReadingRequest.class);
        verify(reader, times(1)).read(asked.capture());
        assertThat(asked.getValue().message()).isEqualTo("Kabul ettim ben onu zaten dün");
        assertThat(asked.getValue().situation()).contains("Hat bu yazıyı bir komut sandı");
    }

    @Test
    void whenTheReaderHasNothingForSuchASentenceTheRefusalStands() throws Exception {
        when(reader.read(any())).thenReturn(Optional.empty());

        say(director, "Kabul ettim ben onu zaten dün");

        assertThat(lastTo(director)).startsWith("Bu komuta uyan bekleyen işiniz yok.");
        verify(reader, times(1)).read(any());
    }

    @Test
    void aCommandThatFitsNothingIsNotReadWhenItIsJustTheCommand() throws Exception {
        say(director, "kabul");
        assertThat(lastTo(director)).startsWith("Bu komuta uyan bekleyen işiniz yok.");
        say(director, "kabul yarın");
        assertThat(lastTo(director)).startsWith("Bu komuta uyan bekleyen işiniz yok.");
        // Nor is the same sentence from somebody the configuration does not name.
        say(foreman, "Kabul ettim ben onu zaten dün");
        assertThat(lastTo(foreman)).startsWith("Bu komuta uyan bekleyen işiniz yok.");

        verify(reader, never()).read(any());
    }

    @Test
    void aCommandThatWorkedIsNeverHeldBackForAReader() throws Exception {
        say(director, "iş ver Halil Demir: Kalıp kontrolü");
        long open = count("task");

        say(director, "kabul yarın sabah erkenden");

        assertThat(count("task")).isEqualTo(open);
        assertThat(lastTo(director)).doesNotStartWith("Bu komuta uyan");
        verify(reader, never()).read(any());
    }

    @Test
    void aSentenceAboutPicturesIsReadInsteadOfShowingSomeTasksPictures() throws Exception {
        reads(new Reading(Reading.Kind.COMMAND, "talep İşe açıklama fotoğrafı eklenebilsin", null));

        say(director, "Fotoğraf eklemeyi özellik olarak ekle");

        assertThat(lastTo(director)).startsWith("Şunu yapmamı mı istiyorsunuz?\n*talep İşe açıklama fotoğrafı");
        // Somebody not named is told it was not understood, not that no task fits.
        say(foreman, "Fotoğraf eklemeyi özellik olarak ekle");
        assertThat(lastTo(foreman)).startsWith("Anlayamadım.");
        verify(reader, times(1)).read(any());
    }

    // ---------- helpers ----------

    private void completesWhatWasHalfDoneWith(String answer) {
        when(reader.read(any())).thenAnswer(call -> {
            ReadingRequest asked = call.getArgument(0);
            Matcher halfDone = Pattern.compile("işlenemedi\\): (.+) …").matcher(asked.situation());
            return halfDone.find()
                    ? Optional.of(new Reading(Reading.Kind.COMMAND, halfDone.group(1) + " " + answer, null))
                    : Optional.empty();
        });
    }

    private void photo(Person who, String caption) throws Exception {
        ObjectNode event = envelope(next(), who.phone() + "@c.us", caption);
        ObjectNode payload = (ObjectNode) event.get("payload");
        payload.put("hasMedia", true);
        payload.putObject("media").putNull("url").put("mimetype", "image/jpeg");
        deliver(event);
        processor.runOnce();
    }

    private void reads(Reading reading) {
        when(reader.read(any())).thenReturn(Optional.of(reading));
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

    private String next() {
        return "A" + sequence.incrementAndGet();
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
        payload.put("body", text);
        payload.put("hasMedia", false);
        event.put("engine", "GOWS");
        return event;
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
