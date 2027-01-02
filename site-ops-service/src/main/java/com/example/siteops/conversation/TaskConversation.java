package com.example.siteops.conversation;

import com.example.siteops.channel.InboundMessage;
import com.example.siteops.channel.InboundStore;
import com.example.siteops.channel.OutboundStore;
import com.example.siteops.channel.PictureRef;
import com.example.siteops.conversation.CommandParser.Parsed;
import com.example.siteops.conversation.CommandParser.Verb;
import com.example.siteops.domain.ReasonCode;
import com.example.siteops.domain.Task;
import com.example.siteops.domain.TaskCommand;
import com.example.siteops.domain.TaskKind;
import com.example.siteops.domain.TaskRuleViolation;
import com.example.siteops.domain.TaskStatus;
import com.example.siteops.service.MessageEvidence;
import com.example.siteops.service.Person;
import java.time.OffsetDateTime;
import com.example.siteops.service.SupportRequest;
import com.example.siteops.service.RequestStore;
import com.example.siteops.service.PersonDirectory;
import com.example.siteops.service.TaskConflictException;
import com.example.siteops.service.TaskNotFoundException;
import com.example.siteops.service.TaskRepository;
import com.example.siteops.service.TaskService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The whole life of a task in chat: hand it out, accept with a date, decline,
 * hand up, report done with a photo, approve, send back, close.
 *
 * <p>Who may do what is not decided here. Every command goes to
 * {@link TaskService}, which applies the lifecycle rules; this class reads
 * what was typed, finds the task meant, and words the answers. Two things it
 * does guard itself: it never shows a task's title to somebody who is not a
 * party to it, and it never changes anything for a message it only half
 * understood.
 */
@Component
public class TaskConversation implements ConversationHandler {

    /** Photos sent this long before "yaptım" are taken as belonging to it. */
    static final Duration PHOTO_BEFORE_REPORT = Duration.ofMinutes(30);
    /** Photos sent this long after "yaptım" still join that report. */
    static final Duration PHOTO_AFTER_REPORT = Duration.ofMinutes(10);

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final int MAX_LINES = 20;
    private static final int MAX_PREFIX = 200;
    private static final int MAX_NAME = 100;
    /** The most pictures one "foto" request is answered with. */
    private static final int MAX_PICTURES_ON_REQUEST = 10;
    /** How many people one command can hand the same job to. */
    private static final int MAX_ASSIGNEES = 10;
    /** The words that can go with a picture that shows the work. */
    private static final int MAX_GUIDE_NOTE = 180;
    private static final int MAX_TITLE = 300;
    private static final Pattern TRAILING_APPROVER =
            Pattern.compile("(?is)^(.*?)[\\s,;]+onay\\s*:\\s*(.+)$");
    private static final Pattern TRAILING_NUMBER = Pattern.compile("(?s)^(.*?)\\s*\\b([0-9]{1,2})$");
    private static final List<TaskStatus> NOT_FINAL = Arrays.stream(TaskStatus.values())
            .filter(status -> !status.isFinal()).toList();
    private static final List<TaskStatus> OPEN_FOR_HOLDER =
            Arrays.stream(TaskStatus.values()).filter(TaskStatus::isOpenForHolder).toList();

    static final String NOT_UNDERSTOOD = "Anlayamadım. Neler yapabileceğinizi görmek için *menü* yazın.";
    static final String THANKED = "Rica ederim, kolay gelsin.";
    static final String GREETED = "Merhaba, kolay gelsin. Neler yapabileceğinizi görmek için *menü* yazın.";
    static final String NOTHING_FITS =
            "Bu komuta uyan bekleyen işiniz yok. *işlerim* yazarak listeyi görebilirsiniz.";
    /** Fewer words than this after a command word are taken as the command they look like. */
    private static final int SENTENCE_WORDS = 2;
    static final String NOTHING_DONE = "Tamam, bir işlem yapmadım.";
    static final String REQUESTS_ADMIN_ONLY = "Talepleri yalnız yönetici görür ve atar.";
    private static final String NEW_REQUEST_HINT = "Talebinizi yazın; yöneticiye iletirim. "
            + "Örnek: *talep 2. kat asansörü çalışmıyor*\n"
            + "Bu mesajı yanıtlayarak yalnız talebi de yazabilirsiniz.";
    private static final int MAX_REQUEST = 1000;
    /** A request offered back to its writer must fit, with its marker, in what a message remembers. */
    private static final int MAX_OFFERED = 160;
    private static final int MIN_OFFERED = 12;
    /** How many undecided requests one number outside the directory may have at a time. */
    /** Commands that only look something up: a reader's reading of these runs without asking. */
    private static final Set<Verb> LOOKS_UP = Set.of(Verb.LIST_MINE, Verb.HELP, Verb.MENU, Verb.LIST_PEOPLE,
            Verb.LIST_REQUESTS, Verb.PICTURES, Verb.LIST_GIVEN, Verb.LIST_NCR, Verb.LIST_OBSERVATIONS);
    private static final int MAX_READ = 600;
    private static final int MAX_READ_ANSWER = 700;
    /** A proposed command has to fit, with the yes-only mark, where offers are kept. */
    private static final int MAX_PROPOSED = 190;
    private static final Duration READ_BACK = Duration.ofMinutes(30);
    private static final int READ_BACK_LINES = 8;
    private static final String ADMIN_HELP = """

            Yalnız yönetici:
            *talepler* — karar bekleyen talepler
            *talep ata 5 Ad Soyad, yarın* — talebi o kişiye, o terminle iş olarak verir
            *talep kapat 5* — talebi iş açmadan kapatır
            *kişi ekle Ad Soyad, 0532 123 45 67* — listeye kişi ekler""";
    /** How long a question stays open to an answer typed without quoting it. */
    private static final Duration ANSWER_WITHIN = Duration.ofMinutes(10);
    private static final int MAX_OPEN_PER_STRANGER = 3;
    /** Messages a stranger sends within this long are one request, not several. */
    private static final Duration SAME_REQUEST = Duration.ofMinutes(30);
    static final String ADMIN_ONLY = "Listeye kişi eklemeyi yalnız yönetici yapabilir.";
    private static final String ADD_PERSON_HINT = "Şöyle yazın: *kişi ekle Ad Soyad, 0532 123 45 67*\n"
            + "Amiri varsa sona ekleyin: *, amir: Ad Soyad*";
    /** Name, then a phone number, then optionally who they report to. */
    private static final Pattern NEW_PERSON = Pattern.compile(
            "(?is)^(.+?)[\\s,;:]+(\\+?[0-9][0-9 ()./-]{8,}?)\\s*(?:[,;]?\\s*amir[a-zıi]*\\s*:?\\s*(.+))?$");
    static final String VOICE_NOT_READ = "Sesli mesajları henüz okuyamıyorum; lütfen yazarak gönderin.";
    static final String NOTHING_OPEN = "Üzerinizde bekleyen iş yok.";
    static final String MENU_INTRO = "Ne yapmak istersiniz? Aşağıdaki mesajlardan birini *yanıtlayın* "
            + "(mesajı sağa kaydırın); komut yazmanız gerekmez.\n"
            + "Yazarak kullanmak isterseniz: *komutlar*";
    static final String HELP = """
            Kullanabileceğiniz komutlar:
            *işlerim* — üzerinizdeki ve onayınızı bekleyen işler
            *iş ver Ad Soyad: iş tanımı* — birine iş verir; bir fotoğrafın açıklamasına yazarsanız fotoğraf işe eklenir
            *iş ver Ad Soyad, Ad Soyad: iş tanımı* — aynı işi birden çok kişiye verir; her birinin işi ayrı numarayla izlenir
            *bağlı iş 12 Ad Soyad: iş tanımı* — 12 numaralı iş için gereken başka bir işi açar (satın alma, ön hazırlık)
            *verdiklerim* — verdiğiniz ve henüz kapanmamış işler
            *ncr Ad Soyad: uygunsuzluk tanımı* — uygunsuzluk (NCR) açar, düzeltmesi için o kişiye verir; fotoğrafın açıklamasına yazılabilir
            *gözlem Ad Soyad: gözlem tanımı* — saha gözlemi (observation) açar, giderilmesi için o kişiye verir
            *ncrlar*, *gözlemler* — açık NCR'lar ve gözlemler; iş gibi kabul edilir, fotoğrafla *yaptım* denir, *onay* ile kapanır
            *kabul 12 yarın* — işi kabul eder, termin verir (yarın, cuma, 3 gün, 15.01)
            *ret 12* — işi reddeder
            *devret 12* — işi üst amirinize devreder
            *destek 12 Ad Soyad* — işi, destek istediğiniz kişiye iletir (listede kayıtlı herkes olabilir)
            *yaptım 12* — fotoğrafla birlikte, işi tamamlandı bildirir
            *foto ekle 12* — fotoğrafla birlikte, işi anlatan (yapılacak yeri, sorunu gösteren) fotoğrafı işe ekler
            *foto 12* — işin açıklama fotoğraflarını ve son bildirimindeki fotoğrafları gösterir
            *onay 12* — tamamlanan işi onaylar
            *iade 12* — tamamlanan işi düzeltme için geri gönderir
            Size devredilen iş için: *üstlen 12 cuma*, *aktar 12 Ad Soyad*, *süre 12 20.01*
            Verdiğiniz işi geri çekmek için: *iptal 12*
            *kişiler* — listede kayıtlı kişiler
            *talep 2. kat asansörü çalışmıyor* — bir sorunu ya da isteği yöneticiye iletir
            Bir iş mesajını yanıtlayarak yazarsanız numara gerekmez.
            Komut yazmadan, mesaj yanıtlayarak kullanmak için: *menü*""";

    /** What a reader is told about words that came under a picture. */
    static final String UNDER_PICTURE = "\nBu yazı bir fotoğrafın açıklaması olarak geldi; fotoğrafın kendisi "
            + "size gösterilmez. Yazan o fotoğrafı bir işe koymak istiyor olabilir: fotoğraf işin bittiğini "
            + "gösteriyorsa *yaptım 12*, yapılacak işi anlatıyor ya da yol gösteriyorsa *foto ekle 12* "
            + "(12 yerine iş numarası).";

    private final TaskRepository tasks;
    private final TaskService taskService;
    private final PersonDirectory people;
    private final InboundStore inbound;
    private final OutboundStore outbound;
    private final Clock clock;
    private final TransactionTemplate nested;
    private final boolean showPictures;
    private final int picturesPerNotice;
    private final RequestStore requests;
    private final boolean acceptUnregistered;
    /** Whether a number outside the directory hears back about the request it left. */
    private final boolean answerUnregistered;
    /** The people whose unrecognised words go to a reader; nobody unless named. */
    private final Set<UUID> readFor;

    public TaskConversation(TaskRepository tasks, TaskService taskService, PersonDirectory people,
            InboundStore inbound, OutboundStore outbound, Clock clock,
            PlatformTransactionManager transactionManager,
            @Value("${site-ops.pictures.show-enabled:false}") boolean showPictures,
            @Value("${site-ops.pictures.per-notice:4}") int picturesPerNotice,
            RequestStore requests,
            @Value("${site-ops.requests.accept-unregistered:false}") boolean acceptUnregistered,
            @Value("${site-ops.requests.answer-unregistered:false}") boolean answerUnregistered,
            @Value("${site-ops.assist.enabled:false}") boolean assistEnabled,
            @Value("${site-ops.assist.persons:}") String assistPersons) {
        this.readFor = assistEnabled ? personIds(assistPersons) : Set.of();
        this.requests = requests;
        this.acceptUnregistered = acceptUnregistered;
        this.answerUnregistered = acceptUnregistered && answerUnregistered;
        this.showPictures = showPictures;
        this.picturesPerNotice = Math.max(1, picturesPerNotice);
        this.tasks = tasks;
        this.taskService = taskService;
        this.people = people;
        this.inbound = inbound;
        this.outbound = outbound;
        this.clock = clock;
        // A refused command must undo only itself: the message is still
        // answered and marked handled in the surrounding transaction.
        this.nested = new TransactionTemplate(transactionManager);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    private static Set<UUID> personIds(String list) {
        if (list == null || list.isBlank()) {
            return Set.of();
        }
        return java.util.Arrays.stream(list.split(",")).map(String::strip).filter(id -> !id.isEmpty())
                .map(UUID::fromString).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    // ---------- words that are no command, read by a reader ----------

    /**
     * Only words the line itself can make nothing of go to a reader: text
     * from somebody named in the configuration, that is no command and is
     * not the answer to something just asked. A "no, rather …" under an
     * offer is read too, so the offer can be put right in plain words.
     */
    @Override
    public Optional<ReadingRequest> wantsReading(Person sender, InboundMessage message) {
        // The words under a picture are read too; the picture itself never leaves.
        boolean underPicture = message.hasMedia() && isPicture(message.mediaMime());
        if (!readFor.contains(sender.id()) || (message.hasMedia() && !underPicture)) {
            return Optional.empty();
        }
        String body = message.body() == null ? "" : message.body().strip();
        if (body.length() < 2 || body.length() > MAX_READ || CommandParser.parse(body).verb() != Verb.NONE
                || (!underPicture && CommandParser.courtesy(body).isPresent())) {
            return Optional.empty();
        }
        boolean quoted = message.replyToProviderId() != null && !message.replyToProviderId().isBlank();
        Optional<String> offered = quoted
                ? outbound.findReplyPrefix(sender.orgId(), sender.id(), message.replyToProviderId())
                : outbound.findOpenQuestion(sender.orgId(), sender.id(), ANSWER_WITHIN);
        if (offered.isPresent() && !(offered.get().endsWith(CommandParser.YES_ONLY)
                && !CommandParser.agrees(body) && !CommandParser.declines(body))) {
            // An answer to something asked: the rules take it first (see stalledOn).
            return Optional.empty();
        }
        return Optional.of(readingRequest(sender, message, body, underPicture ? UNDER_PICTURE : null));
    }

    /**
     * An answer the rules could not use: all they came up with is the same
     * question again, or "did not understand". Before that is sent, the words
     * are read, with the command they were meant to complete.
     */
    @Override
    public Optional<ReadingRequest> stalledOn(Person sender, InboundMessage message, List<Outgoing> results) {
        if (!readFor.contains(sender.id()) || message.hasMedia() || results.size() != 1) {
            return Optional.empty();
        }
        String body = message.body() == null ? "" : message.body().strip();
        if (body.length() < 2 || body.length() > MAX_READ) {
            return Optional.empty();
        }
        Parsed typed = CommandParser.parse(body);
        if (typed.verb() != Verb.NONE) {
            // A sentence that merely begins with a command word ("Kabul ettim ben
            // onu dün") was taken for that command and fitted nothing.
            boolean sentence = typed.refNo() == null && typed.rest().split("\\s+").length >= SENTENCE_WORDS;
            return sentence && results.equals(say(NOTHING_FITS))
                    ? Optional.of(readingRequest(sender, message, body,
                            "\nHat bu yazıyı bir komut sandı ama uyan iş bulamadı; büyük olasılıkla komut değil, "
                                    + "düz bir cümle."))
                    : Optional.empty();
        }
        if (CommandParser.declines(body)) {
            return Optional.empty();
        }
        Optional<String> offered = offeredTo(sender, message).filter(prefix -> !prefix.endsWith(CommandParser.YES_ONLY));
        if (offered.isEmpty()) {
            return Optional.empty();
        }
        Outgoing only = results.get(0);
        boolean askedAgain = only.to() == null && only.chat() == null
                && offered.get().equals(only.replyPrefix());
        if (!askedAgain && !results.equals(notUnderstood(message.body()))) {
            return Optional.empty();
        }
        String halfDone = offered.get();
        return Optional.of(readingRequest(sender, message, body,
                "\nYarım kalan komut (hat devamını sordu, yazanın cevabı işlenemedi): "
                        + (halfDone.contains("{}") ? halfDone.replace("{}", "…") : halfDone + " …")));
    }

    /** What the writer's words would complete: what they quoted, or what they were just asked. */
    private Optional<String> offeredTo(Person sender, InboundMessage message) {
        boolean quoted = message.replyToProviderId() != null && !message.replyToProviderId().isBlank();
        return quoted ? outbound.findReplyPrefix(sender.orgId(), sender.id(), message.replyToProviderId())
                : outbound.findOpenQuestion(sender.orgId(), sender.id(), ANSWER_WITHIN);
    }

    /** {@code note} is what the line itself made of the message before giving up on it, if anything. */
    private ReadingRequest readingRequest(Person sender, InboundMessage message, String body, String note) {
        UUID org = sender.orgId();
        boolean admin = people.isAdmin(org, sender.id());
        String situation = summary(sender);
        if (note != null) {
            situation += note;
        }
        String commands = HELP;
        if (admin) {
            List<SupportRequest> open = requests.findOpen(org);
            situation += open.isEmpty() ? "\nBekleyen talep yok." : "\n" + requestList("Bekleyen talepler:", open);
            commands += ADMIN_HELP;
        }
        Instant since = clock.instant().minus(READ_BACK);
        List<InboundStore.Said> said = new ArrayList<>(inbound.recentFrom(org, sender.id(), since, message.id(),
                READ_BACK_LINES));
        said.addAll(outbound.recentTo(org, sender.id(), since, READ_BACK_LINES));
        said.sort(java.util.Comparator.comparing(InboundStore.Said::at));
        List<String> recent = said.stream().skip(Math.max(0, said.size() - READ_BACK_LINES))
                .map(line -> (line.byPerson() ? "Kişi: " : "Hat: ") + shorten(line.body(), 300)).toList();
        return new ReadingRequest(sender.fullName(), admin, taskService.today(), situation,
                people.listActive(org).stream().map(Person::fullName).toList(), commands, recent, body);
    }

    /**
     * What a reader made of the words never runs by its own weight. Looking
     * something up runs at once, exactly as if the writer had typed it; any
     * command that changes something is put to the writer first and runs on
     * their yes, under their own rights. A question goes back as it is.
     */
    @Override
    public List<Outgoing> handleRead(Person sender, InboundMessage message, Reading reading) {
        if (reading.kind() == Reading.Kind.ASK) {
            String text = reading.text() == null ? "" : reading.text().replaceAll("\\p{Cntrl}+", " ").strip();
            if (text.isEmpty()) {
                return handle(sender, message);
            }
            // A question about an answer that could not be used keeps the
            // command open: the next plain words complete it, as before.
            Optional<String> halfDone = offeredTo(sender, message)
                    .filter(prefix -> !prefix.endsWith(CommandParser.YES_ONLY));
            return halfDone.map(prefix -> ask(shorten(text, MAX_READ_ANSWER), prefix))
                    .orElseGet(() -> say(shorten(text, MAX_READ_ANSWER)));
        }
        if (reading.kind() != Reading.Kind.COMMAND || reading.command() == null) {
            return handle(sender, message);
        }
        String command = reading.command().replaceAll("\\s+", " ").strip();
        if (command.isEmpty() || command.length() > MAX_PROPOSED || command.contains("{") || command.contains("}")) {
            return handle(sender, message);
        }
        Verb verb = CommandParser.parse(command).verb();
        if (verb == Verb.NONE) {
            return handle(sender, message);
        }
        if (LOOKS_UP.contains(verb)) {
            return handle(sender, new InboundMessage(message.id(), message.providerMessageId(), message.chatId(),
                    command, null, null, message.replyToProviderId(), false, message.attempts()));
        }
        return ask("Şunu yapmamı mı istiyorsunuz?\n*" + command.replace("*", "") + "*\n"
                + "Doğruysa *evet* yazın; değilse ne istediğinizi yazın.", command + " " + CommandParser.YES_ONLY);
    }

    private static String shorten(String text, int max) {
        String line = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return line.length() > max ? line.substring(0, max) + "…" : line;
    }

    @Override
    public List<Outgoing> handle(Person sender, InboundMessage message) {
        Parsed typed = CommandParser.parse(message.body());
        if (typed.verb() == Verb.NONE && !message.hasMedia()) {
            // Thanks and greetings are answered in kind, never with "did not understand".
            Optional<CommandParser.Courtesy> courtesy = CommandParser.courtesy(message.body());
            if (courtesy.isPresent()) {
                return say(courtesy.get() == CommandParser.Courtesy.THANKS ? THANKED : GREETED);
            }
        }
        // What was typed stands on its own when it is a command. Otherwise an
        // answer given by replying to a message that offered or asked for
        // something is read as the rest of what that message started.
        // People also just type the answer to what they were asked a moment
        // ago, without quoting it; a voice note is never such an answer.
        boolean quoted = message.replyToProviderId() != null && !message.replyToProviderId().isBlank();
        Optional<String> offered = typed.verb() != Verb.NONE ? Optional.empty()
                : quoted ? outbound.findReplyPrefix(sender.orgId(), sender.id(), message.replyToProviderId())
                : message.hasMedia() && isVoice(message.mediaMime()) ? Optional.empty()
                : outbound.findOpenQuestion(sender.orgId(), sender.id(), ANSWER_WITHIN);
        if (offered.isPresent() && CommandParser.declines(message.body())) {
            // "No" under an offer is never the offer itself.
            return say(NOTHING_DONE);
        }
        Parsed parsed = offered.map(prefix -> CommandParser.parseUnder(prefix, message.body())).orElse(typed);
        InboundMessage opening = withOfferedPicture(sender, message, offered, parsed.verb());
        return switch (parsed.verb()) {
            case LIST_MINE -> List.of(Outgoing.reply(summary(sender) + waitingRequests(sender)));
            case HELP -> List.of(Outgoing.reply(HELP));
            case MENU -> menu(sender);
            case LIST_PEOPLE -> List.of(Outgoing.reply(directory(sender)));
            case LIST_GIVEN -> List.of(Outgoing.reply(given(sender)));
            case LIST_NCR -> List.of(Outgoing.reply(openOfKind(sender, TaskKind.NCR)));
            case LIST_OBSERVATIONS -> List.of(Outgoing.reply(openOfKind(sender, TaskKind.OBSERVATION)));
            case OPEN_NCR -> guarded(null, () -> assign(sender, opening, parsed.rest(), null, TaskKind.NCR));
            case OPEN_OBSERVATION ->
                    guarded(null, () -> assign(sender, opening, parsed.rest(), null, TaskKind.OBSERVATION));
            case ADD_PERSON -> guarded(null, () -> addPerson(sender, parsed.rest()));
            case NEW_REQUEST -> guarded(null, () -> newRequest(sender, message, parsed.rest()));
            case LIST_REQUESTS -> listRequests(sender);
            case ASSIGN_REQUEST -> decided(() -> assignRequest(sender, parsed));
            case DISMISS_REQUEST -> decided(() -> dismissRequest(sender, parsed));
            case NONE -> {
                if (!message.hasMedia()) {
                    yield notUnderstood(message.body());
                }
                yield isVoice(message.mediaMime())
                        ? List.of(Outgoing.reply(VOICE_NOT_READ))
                        : photoWithoutCommand(sender, message);
            }
            case ASSIGN -> guarded(null, () -> assign(sender, opening, parsed.rest()));
            case LINKED -> onTask(sender, opening, parsed);
            default -> onTask(sender, message, parsed);
        };
    }

    private static final Set<Verb> OPENS = Set.of(Verb.ASSIGN, Verb.LINKED, Verb.OPEN_NCR, Verb.OPEN_OBSERVATION);

    /**
     * A command that opens something, offered after reading the words under a
     * picture and now agreed to: the picture those words stood under comes
     * along, as if the command itself had been written there. The yes carries
     * no picture of its own; anything else is left exactly as it came.
     */
    private InboundMessage withOfferedPicture(Person sender, InboundMessage message, Optional<String> offered,
            Verb verb) {
        if (message.hasMedia() || !OPENS.contains(verb) || offered.isEmpty()
                || !offered.get().endsWith(CommandParser.YES_ONLY)) {
            return message;
        }
        return outbound.findMessageBehindOffer(sender.orgId(), sender.id(), offered.get())
                .flatMap(read -> inbound.findPictureOf(sender.orgId(), sender.id(), read))
                .map(picture -> new InboundMessage(message.id(), picture.providerMessageId(), message.chatId(),
                        message.body(), null, picture.mimeType(), message.replyToProviderId(), true,
                        message.attempts()))
                .orElse(message);
    }

    // ---------- what is waiting on a person ----------

    /** Everything waiting on this person, as one message. Also the morning summary. */
    public String summary(Person person) {
        UUID org = person.orgId();
        LocalDate today = taskService.today();
        List<String> blocks = new ArrayList<>();
        List<Task> held = tasks.findHeldBy(org, person.id(), OPEN_FOR_HOLDER);
        if (!held.isEmpty()) {
            blocks.add(block("Üzerinizdeki işler", held,
                    task -> "#" + task.refNo() + " " + listed(task) + " — " + standing(task, today)
                            + links(org, task)));
        }
        List<Task> review = tasks.findAwaitingReviewBy(org, person.id());
        if (!review.isEmpty()) {
            blocks.add(block("Kontrolünüzü bekleyenler", review,
                    task -> "#" + task.refNo() + " " + listed(task) + " — " + name(org, task.assigneeId())
                            + " tamamladı: *onay " + task.refNo() + "* / *iade " + task.refNo() + "*"));
        }
        List<Task> closure = tasks.findAwaitingClosureBy(org, person.id());
        if (!closure.isEmpty()) {
            blocks.add(block("Kapanış onayınızı bekleyenler", closure,
                    task -> "#" + task.refNo() + " " + listed(task) + " — *onay " + task.refNo()
                            + "* / *iade " + task.refNo() + "*"));
        }
        List<Task> declined = tasks.findDeclinedAssignedBy(org, person.id());
        if (!declined.isEmpty()) {
            blocks.add(block("Reddedilen işleriniz", declined,
                    task -> "#" + task.refNo() + " " + listed(task) + " — " + name(org, task.assigneeId())
                            + " reddetti: *aktar " + task.refNo() + " Ad Soyad* / *iptal " + task.refNo() + "*"));
        }
        return blocks.isEmpty() ? NOTHING_OPEN : String.join("\n\n", blocks);
    }

    private static String block(String heading, List<Task> list, java.util.function.Function<Task, String> line) {
        StringBuilder text = new StringBuilder(heading).append(" (").append(list.size()).append("):");
        list.stream().limit(MAX_LINES).forEach(task -> text.append('\n').append(line.apply(task)));
        if (list.size() > MAX_LINES) {
            text.append("\n… ve ").append(list.size() - MAX_LINES).append(" iş daha");
        }
        return text.toString();
    }

    /** What a task is tied to: the job it was opened for, or what is still open for it. */
    private String links(UUID org, Task task) {
        Optional<Task> parent = tasks.findParent(org, task.id());
        if (parent.isPresent()) {
            return " (bağlı: #" + parent.get().refNo() + ")";
        }
        List<Task> open = tasks.findLinked(org, task.id()).stream().filter(linked -> !linked.status().isFinal())
                .toList();
        return open.isEmpty() ? "" : " (bağlı açık iş: " + refs(open) + ")";
    }

    private static String refs(List<Task> list) {
        return list.stream().map(task -> "#" + task.refNo()).collect(java.util.stream.Collectors.joining(", "));
    }

    /** The open tasks a person handed out, and where each one stands. */
    private String given(Person person) {
        UUID org = person.orgId();
        LocalDate today = taskService.today();
        List<Task> list = tasks.findGivenBy(org, person.id(), NOT_FINAL);
        if (list.isEmpty()) {
            return "Verdiğiniz açık iş yok.";
        }
        return block("Verdiğiniz açık işler", list, task -> "#" + task.refNo() + " " + listed(task) + " — "
                + name(org, task.assigneeId()) + " · " + progress(task, today) + links(org, task));
    }

    /** Where a task stands, said about whoever holds it. */
    private static String progress(Task task, LocalDate today) {
        return switch (task.status()) {
            case ASSIGNED -> "kabul bekleniyor";
            case REJECTED -> "reddetti";
            case ESCALATED -> "üst amirine devredildi";
            case DONE_REPORTED -> "tamamladı, kontrol bekliyor";
            case CLOSURE_PENDING -> "kapanış onayı bekliyor";
            case RETURNED -> "düzeltmede" + due(task, today);
            default -> "termin" + due(task, today);
        };
    }

    /**
     * The nonconformances or observations that are not over yet. An admin
     * sees all of them; anybody else those they opened, hold or sign off.
     */
    private String openOfKind(Person person, TaskKind kind) {
        UUID org = person.orgId();
        LocalDate today = taskService.today();
        boolean admin = people.isAdmin(org, person.id());
        List<Task> list = tasks.findOpenOfKind(org, kind).stream()
                .filter(task -> admin || isParty(person, task)).toList();
        String heading = kind == TaskKind.NCR ? "Açık NCR'lar" : "Açık gözlemler";
        if (list.isEmpty()) {
            return kind == TaskKind.NCR ? "Açık NCR yok." : "Açık gözlem yok.";
        }
        return block(heading, list, task -> "#" + task.refNo() + " " + task.title() + " — "
                + name(org, task.assigneeId()) + " · " + progress(task, today)
                + " (açan: " + name(org, task.assignerId()) + ")");
    }

    private static String standing(Task task, LocalDate today) {
        return switch (task.status()) {
            case ASSIGNED -> "kabulünüzü bekliyor";
            case ESCALATED -> "size devredildi, kararınızı bekliyor";
            case RETURNED -> "düzeltme istendi" + due(task, today);
            default -> "termin" + due(task, today);
        };
    }

    private static String due(Task task, LocalDate today) {
        if (task.dueDate() == null) {
            return "";
        }
        String text = " " + DAY.format(task.dueDate());
        return task.dueDate().isBefore(today) ? text + " (GECİKTİ)" : text;
    }

    // ---------- what can be done now, one message each ----------

    /**
     * The things this person can do right now, each as its own message. A
     * reply to one of them is that action, so nobody has to remember a
     * command word; only what fits the person's situation is offered.
     */
    private List<Outgoing> menu(Person person) {
        UUID org = person.orgId();
        UUID me = person.id();
        List<Outgoing> out = new ArrayList<>();
        out.add(Outgoing.reply(MENU_INTRO));
        out.add(Outgoing.ask("*İşlerim* — bu mesajı yanıtlayın, üzerinizdeki işleri göstereyim.", "işlerim"));
        out.add(Outgoing.ask("*İş ver* — bu mesajı yanıtlayıp yazın: *Ad Soyad: iş tanımı*", "iş ver"));
        if (!tasks.findHeldBy(org, me, List.of(TaskStatus.ASSIGNED)).isEmpty()) {
            out.add(Outgoing.ask("*Kabul et* — yanıtlayıp termini yazın: *yarın*, *cuma*, *3 gün* ya da *15.01*",
                    "kabul"));
            out.add(Outgoing.ask("*Reddet* — yanıtlayın, nedenini sorarım.", "ret"));
        }
        if (!tasks.findHeldBy(org, me, List.of(TaskStatus.ACCEPTED, TaskStatus.RETURNED)).isEmpty()) {
            out.add(Outgoing.ask("*Yaptım* — işin fotoğrafını bu mesaja yanıt olarak gönderin.", "yaptım"));
        }
        if (!tasks.findHeldBy(org, me, OPEN_FOR_HOLDER).isEmpty()) {
            out.add(Outgoing.ask("*Destek iste* — yanıtlayıp kimden istediğinizi yazın: *Ad Soyad*", "destek"));
            out.add(Outgoing.ask("*Üst amire devret* — yanıtlayın, nedenini sorarım.", "devret"));
        }
        if (!tasks.findAwaitingReviewBy(org, me).isEmpty() || !tasks.findAwaitingClosureBy(org, me).isEmpty()) {
            out.add(Outgoing.ask("*Onayla* — tamamlanan işi onaylamak için yanıtlayın.", "onay"));
            out.add(Outgoing.ask("*Geri gönder* — düzeltme istemek için yanıtlayın, nedenini sorarım.", "iade"));
            if (showPictures) {
                out.add(Outgoing.ask("*Fotoğrafları gör* — yanıtlayın, işin fotoğraflarını göndereyim.", "foto"));
            }
        }
        boolean handedUp = !tasks.findHeldBy(org, me, List.of(TaskStatus.ESCALATED)).isEmpty();
        boolean declined = !tasks.findDeclinedAssignedBy(org, me).isEmpty();
        if (handedUp) {
            out.add(Outgoing.ask("*Üstlen* — size iletilen işi kendiniz yapacaksanız yanıtlayıp termin yazın.",
                    "üstlen"));
            out.add(Outgoing.ask("*Ek süre ver* — yanıtlayıp yeni tarihi yazın; iş sahibine geri döner.", "süre"));
        }
        if (handedUp || declined) {
            out.add(Outgoing.ask("*Başkasına aktar* — yanıtlayıp yazın: *Ad Soyad*", "aktar"));
        }
        if (declined) {
            out.add(Outgoing.ask("*İptal et* — reddedilen işi geri çekmek için yanıtlayın.", "iptal"));
        }
        out.add(Outgoing.ask("*Talep bildir* — bir sorunu ya da isteği yöneticiye iletmek için yanıtlayıp yazın.",
                "talep"));
        out.add(Outgoing.ask("*Kişiler* — yanıtlayın, listede kayıtlı kişileri göstereyim.", "kişiler"));
        if (people.isAdmin(org, me)) {
            long waiting = requests.countOpen(org);
            if (waiting > 0) {
                out.add(Outgoing.ask("*Talepler* (yönetici) — " + waiting + " talep bekliyor; yanıtlayın, göstereyim.",
                        "talepler"));
            }
            out.add(Outgoing.ask("*Kişi ekle* (yönetici) — yanıtlayıp yazın: *Ad Soyad, 0532 123 45 67*"
                    + "\nAmiri varsa sona ekleyin: *, amir: Ad Soyad*", "kişi ekle"));
        }
        return out;
    }

    // ---------- the directory ----------

    /** Who is in the directory and who they report to. Phone numbers are not shown to anybody. */
    private String directory(Person asking) {
        List<Person> all = people.listActive(asking.orgId());
        StringBuilder text = new StringBuilder("Kayıtlı kişiler (" + all.size() + "):");
        all.stream().limit(MAX_LINES).forEach(person -> {
            text.append('\n').append(person.fullName());
            if (person.managerId() != null) {
                text.append(" — amiri: ").append(name(asking.orgId(), person.managerId()));
            }
        });
        if (all.size() > MAX_LINES) {
            text.append("\n… ve ").append(all.size() - MAX_LINES).append(" kişi daha");
        }
        return text.toString();
    }

    private List<Outgoing> addPerson(Person sender, String rest) {
        UUID org = sender.orgId();
        if (!people.isAdmin(org, sender.id())) {
            return say(ADMIN_ONLY);
        }
        Matcher typed = NEW_PERSON.matcher(rest == null ? "" : rest.strip());
        if (!typed.matches()) {
            return ask(ADD_PERSON_HINT, "kişi ekle");
        }
        String fullName = typed.group(1).replaceAll("[\\s,;:]+$", "").replaceAll("\\s+", " ").strip();
        if (fullName.length() < 3 || fullName.length() > MAX_NAME || !fullName.matches(".*\\p{L}.*")) {
            return ask("Ad ve soyadı yazın. " + ADD_PERSON_HINT, "kişi ekle");
        }
        String phone;
        try {
            phone = PersonDirectory.normalizePhone(typed.group(2).strip());
        } catch (IllegalArgumentException e) {
            return ask("Telefon numarası anlaşılamadı. Örnek: *0532 123 45 67* ya da *+90 532 123 45 67*",
                    "kişi ekle");
        }
        Optional<Person> sameNumber = people.findByInternationalPhone(org, phone);
        if (sameNumber.isPresent()) {
            return say("Bu numara zaten kayıtlı: " + sameNumber.get().fullName()
                    + (sameNumber.get().active() ? "" : " (ayrılmış olarak işaretli)"));
        }
        String folded = CommandParser.fold(fullName);
        if (people.listActive(org).stream().anyMatch(other -> CommandParser.fold(other.fullName()).equals(folded))) {
            return say("\"" + fullName + "\" adıyla kayıtlı biri var. İkisini ayırt edebilmek için adı farklı yazın.");
        }
        Person manager = null;
        if (typed.group(3) != null) {
            Who found = who(org, typed.group(3));
            if (found.person() == null) {
                return say("Amir için: " + found.problem());
            }
            manager = found.person();
        }
        Person added = people.add(org, fullName, phone, manager == null ? null : manager.id());
        return say("*" + added.fullName() + "* listeye eklendi."
                + (manager == null ? " Amiri tanımlanmadı." : " Amiri: " + manager.fullName() + ".")
                + "\nKendisine şimdi mesaj gitmez; bu hatta yazdığında ya da kendisine iş verildiğinde tanınır.");
    }

    // ---------- requests: the number as a help desk ----------

    @Override
    public boolean acceptsStrangers() {
        return acceptUnregistered;
    }

    /**
     * Words that are no command. When they read like something to pass on,
     * the writer is offered exactly that and only has to say yes.
     */
    private List<Outgoing> notUnderstood(String body) {
        String words = body == null ? "" : body.replaceAll("[{}]", " ").replaceAll("\\s+", " ").strip();
        if (words.length() < MIN_OFFERED || words.length() > MAX_OFFERED) {
            return say(NOT_UNDERSTOOD);
        }
        return ask(NOT_UNDERSTOOD + "\nBunu *talep* olarak yöneticiye iletmemi isterseniz bu mesajı yanıtlayıp "
                + "*evet* yazın.", "talep " + words + " " + CommandParser.YES_ONLY);
    }

    private List<Outgoing> newRequest(Person sender, InboundMessage message, String rest) {
        String words = rest == null ? "" : rest.replaceAll("[ \\t]+", " ").strip();
        if (words.length() < 3) {
            return ask(NEW_REQUEST_HINT, "talep");
        }
        if (words.length() > MAX_REQUEST) {
            return ask("Talep en fazla " + MAX_REQUEST + " karakter olabilir; kısaltıp tekrar yazın.", "talep");
        }
        SupportRequest request = requests.open(sender.orgId(), sender.id(), message.chatId(), sender.fullName(), words);
        List<Outgoing> out = new ArrayList<>();
        boolean decides = people.isAdmin(sender.orgId(), sender.id());
        out.add(decides
                ? Outgoing.ask("Talep *T" + request.refNo() + "* kaydedildi.\n" + assignHint(request.refNo()),
                        "talep ata " + request.refNo())
                : Outgoing.reply(opened(request.refNo())));
        announce(out, request, sender);
        return out;
    }

    @Override
    public List<Outgoing> handleStranger(UUID orgId, InboundMessage message, Optional<String> phone) {
        if (!acceptUnregistered) {
            return List.of();
        }
        String words = message.body() == null ? "" : message.body().replaceAll("[ \\t]+", " ").strip();
        if (words.length() < 3) {
            // Nothing to pass on: a greeting, a sticker, a voice note, a file.
            return List.of();
        }
        if (words.length() > MAX_REQUEST) {
            words = words.substring(0, MAX_REQUEST) + "…";
        }
        // Several messages in a row are one request; the admins are told once.
        Optional<SupportRequest> recent = requests.findOpenFromSince(orgId, message.chatId(),
                OffsetDateTime.now(clock).minus(SAME_REQUEST));
        if (recent.isPresent()) {
            String joined = recent.get().body() + "\n" + words;
            requests.rewrite(orgId, recent.get().id(),
                    joined.length() > 2 * MAX_REQUEST ? joined.substring(0, 2 * MAX_REQUEST) + "…" : joined);
            return List.of();
        }
        if (requests.countOpenFrom(orgId, message.chatId()) >= MAX_OPEN_PER_STRANGER) {
            return List.of();
        }
        String label = "Kayıtsız numara" + phone.filter(number -> number.matches("[0-9]{8,15}"))
                .map(number -> " +" + number).orElse("");
        SupportRequest request = requests.open(orgId, null, message.chatId(), label, words);
        List<Outgoing> out = new ArrayList<>();
        announce(out, request, null);
        tellOutsider(out, request, opened(request.refNo()));
        return out;
    }

    private static String opened(long no) {
        return "Destek talebiniz açılmıştır. Talep numaranız: *T" + no + "*\n"
                + "İşleme alındığında ve çözüldüğünde size bilgi verilecektir.";
    }

    /**
     * Word to the number a request came from, when that number is nobody in
     * the directory: the request's own number and how far it has got, and
     * nothing else — no name, no task, nothing of what goes on inside. A
     * request is opened, handed on and ended once each, so each is said once.
     */
    private void tellOutsider(List<Outgoing> out, SupportRequest request, String text) {
        if (answerUnregistered && request.requesterPersonId() == null) {
            out.add(Outgoing.toChat(request.requesterChatId(), text));
        }
    }

    /** Two admins decided on the same request at once; the later one is undone. */
    private static final class RequestTaken extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private List<Outgoing> decided(java.util.function.Supplier<List<Outgoing>> command) {
        try {
            return guarded(null, command);
        } catch (RequestTaken e) {
            return say("Bu talep az önce başka bir yönetici tarafından ele alındı. Bekleyenler için: *talepler*");
        }
    }

    /** Tells every admin but the writer that a request is waiting, with how to hand it on. */
    private void announce(List<Outgoing> out, SupportRequest request, Person writer) {
        for (Person admin : people.listAdmins(request.orgId())) {
            if (writer != null && admin.id().equals(writer.id())) {
                continue;
            }
            out.add(new Outgoing(admin, "Yeni talep *T" + request.refNo() + "* — " + request.requesterLabel()
                    + "\n" + request.body() + "\n\n" + assignHint(request.refNo()), null, null, null,
                    "talep ata " + request.refNo()));
        }
    }

    private static String assignHint(long no) {
        return "Birine vermek için bu mesajı yanıtlayın: *Ad Soyad, yarın* (ya da cuma, 3 gün, 15.01)"
                + "\nİş gerektirmiyorsa: *talep kapat " + no + "*";
    }

    private String waitingRequests(Person person) {
        if (!people.isAdmin(person.orgId(), person.id())) {
            return "";
        }
        long waiting = requests.countOpen(person.orgId());
        return waiting == 0 ? "" : "\n\nBekleyen talep: " + waiting + " — görmek için *talepler*";
    }

    private List<Outgoing> listRequests(Person sender) {
        if (!people.isAdmin(sender.orgId(), sender.id())) {
            return say(REQUESTS_ADMIN_ONLY);
        }
        List<SupportRequest> open = requests.findOpen(sender.orgId());
        if (open.isEmpty()) {
            return say("Bekleyen talep yok.");
        }
        return ask(requestList("Bekleyen talepler (" + open.size() + "):", open)
                + "\n\nBirine vermek için bu mesajı yanıtlayın: *5 Ad Soyad, yarın*"
                + "\nİş gerektirmiyorsa: *talep kapat 5*", "talep ata");
    }

    private static String requestList(String heading, List<SupportRequest> open) {
        StringBuilder text = new StringBuilder(heading);
        open.stream().limit(MAX_LINES).forEach(request -> {
            String words = request.body().replaceAll("\\s+", " ").strip();
            text.append("\n*T").append(request.refNo()).append("* — ").append(request.requesterLabel())
                    .append(": ").append(words.length() > 80 ? words.substring(0, 80) + "…" : words);
        });
        if (open.size() > MAX_LINES) {
            text.append("\n… ve ").append(open.size() - MAX_LINES).append(" talep daha");
        }
        return text.toString();
    }

    /** The open request a command is about: the one numbered, or the only one waiting. */
    private SupportRequest openRequest(UUID org, Long refNo, List<Outgoing> problem, String word, String rest) {
        if (refNo != null) {
            Optional<SupportRequest> found = requests.findByRefNo(org, refNo)
                    .filter(request -> request.status() == SupportRequest.Status.OPEN);
            if (found.isEmpty()) {
                problem.addAll(say("*T" + refNo + "* bulunamadı ya da artık beklemiyor. Bekleyenler için: *talepler*"));
            }
            return found.orElse(null);
        }
        List<SupportRequest> open = requests.findOpen(org);
        if (open.size() == 1) {
            return open.get(0);
        }
        if (open.isEmpty()) {
            problem.addAll(say("Bekleyen talep yok."));
            return null;
        }
        String kept = rest == null || rest.isBlank() || rest.contains("{}") ? word : word + " {} " + rest.strip();
        problem.addAll(ask(requestList("Hangi talep? Bu mesajı yanıtlayıp numarasını yazın:", open),
                kept.length() > MAX_PREFIX ? word : kept));
        return null;
    }

    private List<Outgoing> assignRequest(Person sender, Parsed parsed) {
        UUID org = sender.orgId();
        if (!people.isAdmin(org, sender.id())) {
            return say(REQUESTS_ADMIN_ONLY);
        }
        List<Outgoing> problem = new ArrayList<>();
        SupportRequest request = openRequest(org, parsed.refNo(), problem, "talep ata", parsed.rest());
        if (request == null) {
            return problem;
        }
        long no = request.refNo();
        String rest = parsed.rest() == null ? "" : parsed.rest().replaceAll("\\s+", " ").strip();
        // "Ad Soyad, yarın" — or without the comma, where the date is whatever
        // the last words read as.
        String typedName = rest;
        String typedDate = "";
        int comma = rest.lastIndexOf(',');
        if (comma >= 0) {
            typedName = rest.substring(0, comma).strip();
            typedDate = rest.substring(comma + 1).replaceFirst("(?i)^\\s*termin\\s*:?\\s*", "").strip();
        } else {
            String[] words = rest.isEmpty() ? new String[0] : rest.split(" ");
            for (int take = Math.min(3, words.length - 1); take >= 1; take--) {
                String tail = String.join(" ", List.of(words).subList(words.length - take, words.length));
                if (DueDateParser.parse(tail, taskService.today()).isPresent()) {
                    typedName = String.join(" ", List.of(words).subList(0, words.length - take));
                    typedDate = tail;
                    break;
                }
            }
        }
        if (typedName.isEmpty()) {
            return ask("*T" + no + "* kime verilecek? Bu mesajı yanıtlayıp yazın: *Ad Soyad, yarın*", "talep ata " + no);
        }
        Who assignee = who(org, typedName);
        if (assignee.person() == null) {
            return ask(assignee.problem() + "\nBu mesajı yanıtlayıp tekrar yazın: *Ad Soyad, yarın*", "talep ata " + no);
        }
        Optional<LocalDate> due = DueDateParser.parse(typedDate, taskService.today());
        if (due.isEmpty() || due.get().isBefore(taskService.today())) {
            return ask("*T" + no + "* için termin de yazın; bu mesajı yanıtlayın: *yarın*, *cuma*, *3 gün* ya da *15.01*",
                    "talep ata " + no + " " + assignee.person().fullName() + ",");
        }
        String words = request.body().replaceAll("\\s+", " ").strip();
        String title = words.length() > MAX_TITLE ? words.substring(0, MAX_TITLE - 1) + "…" : words;
        Task task = taskService.assign(org, TaskKind.TASK, title,
                "Talep T" + no + " — " + request.requesterLabel() + "\n" + request.body(),
                sender.id(), assignee.person().id(), null, due.get());
        if (!requests.markAssigned(org, request.id(), task.id(), sender.id())) {
            // Decided by somebody else a moment ago: the task made here is undone with this command.
            throw new RequestTaken();
        }
        String date = DAY.format(due.get());
        List<Outgoing> out = new ArrayList<>();
        boolean self = assignee.person().id().equals(sender.id());
        out.add(Outgoing.reply("*T" + no + "* → " + assignee.person().fullName() + ", iş *#" + task.refNo()
                + "*. Termin: " + date + (self ? "\nKabul için: *kabul " + task.refNo() + "*" : ""), task.id()));
        if (!self && assignee.person().active()) {
            out.add(new Outgoing(assignee.person(), "Yeni iş *#" + task.refNo() + "*: " + task.title()
                    + "\nVeren: " + sender.fullName()
                    + "\nTalep eden: " + request.requesterLabel()
                    + "\nTermin: " + date
                    + "\nKabul için bu mesajı yanıtlayıp *kabul* yazın; başka tarih önerecekseniz tarihi yazın"
                    + "\nYapamıyorsanız: *ret " + task.refNo() + "* · Üst amirinize: *devret " + task.refNo() + "*",
                    task.id(), null, null, "kabul " + task.refNo()));
        }
        if (request.requesterPersonId() != null && !request.requesterPersonId().equals(assignee.person().id())) {
            tellPerson(out, sender, request.requesterPersonId(), "Talebiniz *T" + no + "* "
                    + assignee.person().fullName() + " adlı kişiye verildi. Hedef tarih: " + date);
        }
        tellOutsider(out, request,
                "Talebiniz *T" + no + "* işleme alındı. Çözüldüğünde size bilgi verilecektir.");
        return out;
    }

    private List<Outgoing> dismissRequest(Person sender, Parsed parsed) {
        UUID org = sender.orgId();
        if (!people.isAdmin(org, sender.id())) {
            return say(REQUESTS_ADMIN_ONLY);
        }
        List<Outgoing> problem = new ArrayList<>();
        SupportRequest request = openRequest(org, parsed.refNo(), problem, "talep kapat", "");
        if (request == null) {
            return problem;
        }
        if (!requests.markDismissed(org, request.id(), sender.id())) {
            throw new RequestTaken();
        }
        List<Outgoing> out = new ArrayList<>();
        out.add(Outgoing.reply("*T" + request.refNo() + "* kapatıldı; iş açılmadı."));
        if (request.requesterPersonId() != null) {
            tellPerson(out, sender, request.requesterPersonId(), "Talebiniz *T" + request.refNo()
                    + "* yönetici tarafından kapatıldı; iş açılmadı — " + sender.fullName());
        }
        tellOutsider(out, request, "Talebiniz *T" + request.refNo() + "* değerlendirildi ve kapatıldı.");
        return out;
    }

    /** Word to somebody that is not about a task they can act on. */
    private void tellPerson(List<Outgoing> out, Person sender, UUID personId, String text) {
        if (personId == null || personId.equals(sender.id())) {
            return;
        }
        people.find(sender.orgId(), personId).filter(Person::active)
                .ifPresent(person -> out.add(Outgoing.to(person, text, null)));
    }

    // ---------- handing out ----------

    private List<Outgoing> assign(Person sender, InboundMessage message, String rest) {
        return assign(sender, message, rest, null, TaskKind.TASK);
    }

    private List<Outgoing> assign(Person sender, InboundMessage message, String rest, Task parent) {
        return assign(sender, message, rest, parent, TaskKind.TASK);
    }

    /**
     * Hands a task out: to one person, or the same job to several, each with a
     * task of their own. {@code parent} is the task it is opened for, if any.
     * A nonconformance or an observation is handed out the same way and
     * runs the same course; only what it is called differs.
     */
    private List<Outgoing> assign(Person sender, InboundMessage message, String rest, Task parent, TaskKind kind) {
        UUID org = sender.orgId();
        int colon = rest.indexOf(':');
        if (colon < 1 || colon == rest.length() - 1) {
            if (kind != TaskKind.TASK) {
                String word = kind == TaskKind.NCR ? "ncr" : "gözlem";
                return ask("Şöyle yazın: *" + word + " Ad Soyad: " + (kind == TaskKind.NCR ? "uygunsuzluk" : "gözlem")
                        + " tanımı*\nFotoğrafı varsa fotoğrafın açıklamasına yazın; fotoğraf kayda eklenir.\n"
                        + "Bu mesajı yanıtlayarak yalnız *Ad Soyad: tanım* da yazabilirsiniz.", word);
            }
            return parent != null
                    ? ask("Şöyle yazın: *bağlı iş " + parent.refNo() + " Ad Soyad: iş tanımı*\n"
                            + "Bu mesajı yanıtlayarak yalnız *Ad Soyad: iş tanımı* da yazabilirsiniz.",
                            "bağlı iş " + parent.refNo())
                    : ask("Şöyle yazın: *iş ver Ad Soyad: iş tanımı*\n"
                            + "Kapanışı başka biri onaylayacaksa sona ekleyin: *, onay: Ad Soyad*\n"
                            + "Bu mesajı yanıtlayarak yalnız *Ad Soyad: iş tanımı* da yazabilirsiniz.", "iş ver");
        }
        String title = rest.substring(colon + 1);
        String approverName = null;
        Matcher trailing = TRAILING_APPROVER.matcher(title);
        if (trailing.matches()) {
            title = trailing.group(1);
            approverName = trailing.group(2);
        }
        title = title.replaceAll("\\s+", " ").strip();
        if (title.isEmpty()) {
            return say(kind == TaskKind.TASK ? "İş tanımı boş olamaz. Örnek: *iş ver Ad Soyad: 3. kat kalıp sökümü*"
                    : "Tanım boş olamaz.");
        }
        if (title.length() > MAX_TITLE) {
            return say((kind == TaskKind.TASK ? "İş tanımı" : "Tanım") + " en fazla " + MAX_TITLE
                    + " karakter olabilir; kısaltıp tekrar yazın.");
        }
        // Several names, with commas or "ve" between them: the same job for each.
        String[] typedNames = Arrays.stream(rest.substring(0, colon).split("\\s*,\\s*|\\s+ve\\s+"))
                .filter(name -> !name.isBlank()).toArray(String[]::new);
        List<Person> assignees = new ArrayList<>();
        for (String typed : typedNames) {
            Who found = who(org, typed);
            if (found.person() == null) {
                // Nothing is opened unless everybody named is known.
                return say(typedNames.length > 1 ? "*" + typed.strip() + "*: " + found.problem() : found.problem());
            }
            if (assignees.stream().noneMatch(person -> person.id().equals(found.person().id()))) {
                assignees.add(found.person());
            }
        }
        if (assignees.isEmpty()) {
            return say("Kişinin adını yazın.");
        }
        if (assignees.size() > MAX_ASSIGNEES) {
            return say("Bir iş en fazla " + MAX_ASSIGNEES + " kişiye birden verilebilir.");
        }
        Person approver = null;
        if (approverName != null) {
            Who found = who(org, approverName);
            if (found.person() == null) {
                return say("Kapanış onayı için: " + found.problem());
            }
            approver = found.person();
        }
        UUID approverId = approver == null ? null : approver.id();
        boolean many = assignees.size() > 1;
        boolean pictured = false;
        List<Task> opened = new ArrayList<>();
        List<Outgoing> notices = new ArrayList<>();
        for (Person assignee : assignees) {
            Task task = parent == null
                    ? taskService.assign(org, kind, title, null, sender.id(), assignee.id(), approverId)
                    : taskService.assignLinked(org, parent.id(), kind, title, sender.id(), assignee.id(),
                            approverId);
            opened.add(task);
            // Written under a picture: the picture shows the work and goes on the task.
            boolean shown = message.hasMedia() && isPicture(message.mediaMime())
                    && taskService.addGuidePictures(org, task.id(), sender.id(),
                            List.of(evidence(message.providerMessageId(), message.mediaMime())), null) == 1;
            pictured |= shown;
            if (assignee.id().equals(sender.id())) {
                continue;
            }
            // Answering the notice with only a date accepts the task.
            notices.add(new Outgoing(assignee, newTask(task, sender.fullName())
                    + (parent == null ? "" : "\nBağlı olduğu iş: *#" + parent.refNo() + "* " + parent.title())
                    + (shown && !showPictures ? "\nİşe 1 açıklama fotoğrafı eklendi." : ""), task.id(),
                    null, null, "kabul " + task.refNo()));
            if (shown && showPictures) {
                notices.add(Outgoing.picture(assignee, "*#" + task.refNo() + "* açıklama fotoğrafı — "
                        + sender.fullName(), task.id(),
                        new PictureRef(message.chatId(), message.providerMessageId())));
            }
        }

        Task first = opened.get(0);
        StringBuilder text = new StringBuilder();
        if (many) {
            text.append(opened.size()).append(' ').append(kindName(kind)).append(" açıldı: ").append(first.title());
            for (int i = 0; i < opened.size(); i++) {
                text.append("\n*#").append(opened.get(i).refNo()).append("* → ").append(assignees.get(i).fullName());
            }
        } else {
            text.append(kind == TaskKind.TASK ? "" : kindTitle(kind) + " ")
                    .append("*#").append(first.refNo()).append("* açıldı → ").append(assignees.get(0).fullName())
                    .append('\n').append(first.title());
        }
        if (parent != null) {
            text.append("\n*#").append(parent.refNo()).append("* işine bağlı: ").append(parent.title());
        }
        if (approver != null) {
            text.append("\nKapanış onayı: ").append(approver.fullName());
        }
        for (int i = 0; i < opened.size(); i++) {
            if (assignees.get(i).id().equals(sender.id())) {
                text.append("\nTermin için: *kabul ").append(opened.get(i).refNo()).append(" yarın*");
            }
        }
        if (pictured) {
            text.append(many ? "\nFotoğraf işlere eklendi." : "\nFotoğraf işe eklendi.");
        }
        List<Outgoing> out = new ArrayList<>();
        out.add(Outgoing.reply(text.toString(), many ? null : first.id()));
        out.addAll(notices);
        if (parent != null) {
            // Whoever else the job belongs to hears what was opened for it.
            StringBuilder linked = new StringBuilder("*#" + parent.refNo() + "* işine bağlı iş açıldı — "
                    + sender.fullName() + "\n" + parent.title());
            for (int i = 0; i < opened.size(); i++) {
                linked.append("\n*#").append(opened.get(i).refNo()).append("* → ")
                        .append(assignees.get(i).fullName()).append(": ").append(first.title());
            }
            tellOnce(out, sender, parent.assigneeId(), linked.toString(), parent);
            tellOnce(out, sender, parent.assignerId(), linked.toString(), parent);
        }
        return out;
    }

    /** What a record is called inside a sentence. */
    private static String kindName(TaskKind kind) {
        return switch (kind) {
            case NCR -> "NCR";
            case OBSERVATION -> "gözlem";
            default -> "iş";
        };
    }

    /** What a record is called at the start of a line. */
    private static String kindTitle(TaskKind kind) {
        return kind == TaskKind.OBSERVATION ? "Gözlem" : kindName(kind);
    }

    /** The title as it stands in a list: what is no ordinary task says what it is. */
    private static String listed(Task task) {
        return (task.kind() == TaskKind.TASK ? "" : "[" + kindTitle(task.kind()) + "] ") + task.title();
    }

    private static String newTask(Task task, String from) {
        long no = task.refNo();
        return "Yeni " + kindName(task.kind()) + " *#" + no + "*: " + task.title()
                + "\nVeren: " + from
                + "\nKabul için bu mesajı yanıtlayıp termin yazın: *yarın*, *cuma*, *3 gün* ya da *15.01*"
                + "\nYapamıyorsanız: *ret " + no + "* · Üst amirinize: *devret " + no + "*";
    }

    // ---------- commands on one task ----------

    private List<Outgoing> onTask(Person sender, InboundMessage message, Parsed parsed) {
        Found found = find(sender, message, parsed);
        if (found.task() == null) {
            // "Which one?" is answered with the number alone; what was already typed is kept.
            return found.choose() ? ask(found.problem(), choosePrefix(parsed)) : say(found.problem());
        }
        return guarded(found.task(), () -> run(sender, message, parsed, found.task()));
    }

    /**
     * Runs a command so that a refusal undoes whatever the command had
     * started and turns into an answer, instead of failing the message.
     */
    private List<Outgoing> guarded(Task task, java.util.function.Supplier<List<Outgoing>> command) {
        String tag = task == null ? "" : "*#" + task.refNo() + "* ";
        try {
            return nested.execute(status -> command.get());
        } catch (TaskRuleViolation e) {
            return say(tag + Texts.refusal(e.code()));
        } catch (TaskConflictException e) {
            return say(tag + "İş az önce değişti ya da fotoğraf başka bir işte kullanılmış. "
                    + "*işlerim* ile son durumu görüp tekrar deneyin.");
        } catch (TaskNotFoundException e) {
            return say("İş bulunamadı.");
        } catch (IllegalArgumentException e) {
            // The service's last checks: somebody named a moment ago has just left, and the like.
            return say(tag + "Bu işlem şu an yapılamadı. *işlerim* ile son durumu görüp tekrar deneyin.");
        }
    }

    private List<Outgoing> run(Person sender, InboundMessage message, Parsed parsed, Task task) {
        UUID org = sender.orgId();
        long no = task.refNo();
        String rest = parsed.rest();
        List<Outgoing> out = new ArrayList<>();
        switch (parsed.verb()) {
            case ACCEPT -> {
                Optional<LocalDate> due = DueDateParser.parse(rest, taskService.today());
                if (due.isEmpty() && task.dueDate() != null && !task.dueDate().isBefore(taskService.today())
                        && (rest.isBlank() || CommandParser.agrees(rest))) {
                    // Handed out with a date: a plain yes takes that date.
                    due = Optional.of(task.dueDate());
                }
                if (due.isEmpty()) {
                    return ask(dateHint("kabul", no), "kabul " + no);
                }
                Task after = taskService.apply(org, task.id(), new TaskCommand.Accept(sender.id(), due.get()));
                out.add(Outgoing.reply("*#" + no + "* kabul edildi. Termin: " + DAY.format(after.dueDate()), task.id()));
                tell(out, sender, task.assignerId(), "*#" + no + "* kabul edildi — " + sender.fullName()
                        + "\n" + task.title() + "\nTermin: " + DAY.format(after.dueDate()), task);
            }
            case DECLINE -> {
                ReasonCode reason = reason(rest, ReasonCode.Use.CANNOT_DO);
                if (reason == null) {
                    return ask(reasonList("ret", no, ReasonCode.Use.CANNOT_DO), "ret " + no);
                }
                taskService.apply(org, task.id(), new TaskCommand.Reject(sender.id(), reason));
                out.add(Outgoing.reply("*#" + no + "* reddedildi (" + Texts.reason(reason) + "). İşi verene bildirildi.",
                        task.id()));
                tell(out, sender, task.assignerId(), "*#" + no + "* reddedildi — " + sender.fullName()
                        + ": " + Texts.reason(reason) + "\n" + task.title()
                        + "\nBaşkasına vermek için: *aktar " + no + " Ad Soyad* · Geri çekmek için: *iptal " + no + "*",
                        task);
            }
            case HAND_UP, ASK_SUPPORT -> {
                // "devret 12", "devret 12 2", "destek 12 Ad Soyad", "devret 12 Ad Soyad 2":
                // a trailing number picks the reason, anything before it names the person.
                String typedName = rest;
                ReasonCode reason = null;
                Matcher trailing = TRAILING_NUMBER.matcher(rest);
                if (trailing.matches()) {
                    typedName = trailing.group(1);
                    reason = reason(trailing.group(2), ReasonCode.Use.CANNOT_DO);
                    if (reason == null) {
                        // A number that picks no reason is not quietly dropped.
                        return ask(reasonList(word(parsed.verb()), no, typedName, ReasonCode.Use.CANNOT_DO),
                                (word(parsed.verb()) + " " + no + " " + typedName.strip()).strip());
                    }
                }
                typedName = typedName.strip();
                Person named = null;
                if (!typedName.isEmpty()) {
                    Who found = who(org, typedName);
                    if (found.person() == null) {
                        return say(found.problem());
                    }
                    named = found.person();
                }
                if (reason == null && parsed.verb() == Verb.ASK_SUPPORT) {
                    reason = ReasonCode.NEEDS_SUPPORT;
                }
                if (reason == null) {
                    return ask(reasonList("devret", no, typedName, ReasonCode.Use.CANNOT_DO),
                            ("devret " + no + " " + typedName).strip());
                }
                Task after = named == null
                        ? taskService.escalate(org, task.id(), sender.id(), reason)
                        : taskService.handTo(org, task.id(), sender.id(), reason, named.id());
                String receiver = name(org, after.assigneeId());
                out.add(Outgoing.reply("*#" + no + "* " + receiver + " adlı "
                        + (named == null ? "üst amirinize devredildi" : "kişiye iletildi")
                        + " (" + Texts.reason(reason) + ").", task.id()));
                tell(out, sender, after.assigneeId(), "*#" + no + "* size "
                        + (named == null ? "devredildi" : "iletildi") + " — " + sender.fullName()
                        + ": " + Texts.reason(reason) + "\n" + task.title()
                        + (task.dueDate() == null ? "" : "\nMevcut termin: " + DAY.format(task.dueDate()))
                        + "\nKendiniz yapacaksanız: *üstlen " + no + " cuma*"
                        + "\nBaşkasına: *aktar " + no + " Ad Soyad*"
                        + "\nEk süre verip geri göndermek için: *süre " + no + " 20.01*"
                        + "\nSiz de üstünüze: *devret " + no + "*", task);
                if (!task.assignerId().equals(after.assigneeId())) {
                    tell(out, sender, task.assignerId(), "*#" + no + "* "
                            + (named == null ? "üst amire devredildi" : "başkasına iletildi") + ": "
                            + sender.fullName() + " → " + receiver + " (" + Texts.reason(reason) + ")\n"
                            + task.title(), task);
                }
            }
            case DONE -> {
                List<MessageEvidence> photos = new ArrayList<>();
                if (message.hasMedia() && !isVoice(message.mediaMime())) {
                    photos.add(evidence(message.providerMessageId(), message.mediaMime()));
                }
                inbound.findUnusedMedia(org, sender.id(), clock.instant().minus(PHOTO_BEFORE_REPORT))
                        .forEach(media -> photos.add(evidence(media.providerMessageId(), media.mimeType())));
                if (photos.isEmpty()) {
                    return ask("*#" + no + "* için fotoğraf gerekli. Fotoğrafı bu mesaja yanıt olarak gönderin; "
                            + "ya da gönderirken açıklamasına *yaptım " + no + "* yazın.", "yaptım " + no);
                }
                taskService.reportDoneWithMessages(org, task.id(), sender.id(), photos);
                // Finished while something opened for it is not: said, not forbidden.
                List<Task> stillOpen = tasks.findLinked(org, task.id()).stream()
                        .filter(linked -> !linked.status().isFinal()).toList();
                String unfinished = stillOpen.isEmpty() ? ""
                        : "\nDikkat: bu işe bağlı " + stillOpen.size() + " iş hâlâ açık: " + refs(stillOpen);
                out.add(Outgoing.reply("*#" + no + "* tamamlandı olarak bildirildi (" + photos.size()
                        + " fotoğraf). Kontrol: " + name(org, task.assignerId()) + unfinished, task.id()));
                tell(out, sender, task.assignerId(), "*#" + no + "* tamamlandı bildirildi — " + sender.fullName()
                        + ", " + photos.size() + " fotoğraf\n" + task.title()
                        + "\nUygunsa: *onay " + no + "* · Değilse: *iade " + no + "*" + unfinished, task);
                show(out, sender, task.assignerId(), task);
            }
            case APPROVE -> {
                boolean closing = task.status() == TaskStatus.CLOSURE_PENDING;
                Task after = taskService.apply(org, task.id(), closing
                        ? new TaskCommand.ApproveClosure(sender.id())
                        : new TaskCommand.ApproveReview(sender.id()));
                if (after.status() == TaskStatus.CLOSED) {
                    out.add(Outgoing.reply("*#" + no + "* kapandı.", task.id()));
                    String closed = "*#" + no + "* onaylandı ve kapandı — " + sender.fullName() + "\n" + task.title();
                    tell(out, sender, task.assigneeId(), closed, task);
                    if (closing) {
                        tell(out, sender, task.assignerId(), closed, task);
                    }
                    requests.findByTask(org, task.id()).ifPresent(request -> tellOutsider(out, request,
                            "Talebiniz *T" + request.refNo() + "* çözüldü. İyi günler dileriz."));
                    requests.findByTask(org, task.id())
                            .filter(request -> request.requesterPersonId() != null)
                            .filter(request -> !request.requesterPersonId().equals(task.assigneeId())
                                    && !request.requesterPersonId().equals(task.assignerId()))
                            .ifPresent(request -> tellPerson(out, sender, request.requesterPersonId(),
                                    "Talebiniz *T" + request.refNo() + "* tamamlandı.\n" + task.title()));
                    tasks.findParent(org, task.id()).ifPresent(parent -> {
                        long open = tasks.findLinked(org, parent.id()).stream()
                                .filter(linked -> !linked.status().isFinal()).count();
                        String linked = "*#" + no + "* kapandı — *#" + parent.refNo() + "* işine bağlıydı.\n"
                                + task.title() + "\n"
                                + (open == 0 ? "Bu işe bağlı açık iş kalmadı." : "Bu işe bağlı " + open + " iş hâlâ açık.");
                        tellOnce(out, sender, parent.assigneeId(), linked, parent);
                        tellOnce(out, sender, parent.assignerId(), linked, parent);
                    });
                    tellAdmins(out, sender, task, "*#" + no + "* kapandı — " + task.title()
                            + "\nYapan: " + name(org, task.assigneeId())
                            + " · Onaylayan: " + sender.fullName()
                            + " · " + tasks.countEvidence(org, task.id()) + " fotoğraf");
                } else {
                    String approver = name(org, task.closureApproverId());
                    out.add(Outgoing.reply("*#" + no + "* kontrol onayı verildi. Kapanış onayı için "
                            + approver + " adlı kişiye gönderildi.", task.id()));
                    tell(out, sender, task.closureApproverId(), "*#" + no + "* kapanış onayınızı bekliyor\n"
                            + task.title() + "\nYapan: " + name(org, task.assigneeId())
                            + " · Kontrol eden: " + sender.fullName()
                            + " · " + tasks.countEvidence(org, task.id()) + " fotoğraf"
                            + "\nUygunsa: *onay " + no + "* · Değilse: *iade " + no + "*", task);
                    show(out, sender, task.closureApproverId(), task);
                    tell(out, sender, task.assigneeId(), "*#" + no + "* kontrolden geçti; kapanış onayı bekleniyor ("
                            + approver + ").\n" + task.title(), task);
                }
            }
            case PICTURES -> {
                // Reading is not a lifecycle step, so the rules do not cover it: only the
                // people on the task see what was photographed for it.
                if (!isParty(sender, task)) {
                    return say("*#" + no + "* " + Texts.refusal(TaskRuleViolation.Code.NOT_ALLOWED));
                }
                // What shows the work comes first, then what was reported as done.
                List<InboundStore.GuidePicture> guides = inbound.findGuidePictures(org, task.id());
                List<PictureRef> pictures = inbound.findReportPictures(org, task.id());
                int all = guides.size() + pictures.size();
                if (all == 0) {
                    return say("*#" + no + "* için gösterilecek fotoğraf yok.");
                }
                if (!showPictures) {
                    return say("*#" + no + "* için " + all + " fotoğraf kayıtlı. Fotoğraf gösterme henüz açık değil.");
                }
                int shown = Math.min(all, MAX_PICTURES_ON_REQUEST);
                for (int i = 0; i < shown; i++) {
                    boolean guide = i < guides.size();
                    String caption = guide
                            ? guideCaption(no, i + 1, guides.size(), null, guides.get(i).note())
                            : "*#" + no + "* fotoğraf " + (i + 1 - guides.size()) + "/" + pictures.size();
                    if (i == shown - 1 && shown < all) {
                        caption += "\nEn fazla " + MAX_PICTURES_ON_REQUEST + " fotoğraf gösterilir.";
                    }
                    out.add(Outgoing.picture(null, caption, task.id(),
                            guide ? guides.get(i).picture() : pictures.get(i - guides.size())));
                }
            }
            case LINKED -> {
                if (!isParty(sender, task)) {
                    return say("*#" + no + "* " + Texts.refusal(TaskRuleViolation.Code.NOT_ALLOWED));
                }
                if (task.status().isFinal()) {
                    return say("*#" + no + "* " + Texts.refusal(TaskRuleViolation.Code.WRONG_STATUS));
                }
                Optional<Task> above = tasks.findParent(org, task.id());
                if (above.isPresent()) {
                    return say("*#" + no + "* zaten *#" + above.get().refNo() + "* işine bağlı; bağlı işe bağlı iş "
                            + "açılamaz. Asıl işe bağlamak için: *bağlı iş " + above.get().refNo()
                            + " Ad Soyad: iş tanımı*");
                }
                return assign(sender, message, rest == null ? "" : rest, task);
            }
            case ATTACH -> {
                List<MessageEvidence> pictures = new ArrayList<>();
                if (message.hasMedia() && !isVoice(message.mediaMime())) {
                    if (!isPicture(message.mediaMime())) {
                        return say("*#" + no + "* işine yalnız fotoğraf eklenebilir.");
                    }
                    pictures.add(evidence(message.providerMessageId(), message.mediaMime()));
                }
                inbound.findUnusedMedia(org, sender.id(), clock.instant().minus(PHOTO_BEFORE_REPORT)).stream()
                        .filter(media -> isPicture(media.mimeType()))
                        .forEach(media -> pictures.add(evidence(media.providerMessageId(), media.mimeType())));
                if (pictures.isEmpty()) {
                    return ask("*#" + no + "* için fotoğraf gerekli. Fotoğrafı bu mesaja yanıt olarak gönderin; "
                            + "ya da gönderirken açıklamasına *foto ekle " + no + "* yazın.", "foto ekle " + no);
                }
                String note = rest == null || rest.isBlank() ? null : shorten(rest, MAX_GUIDE_NOTE);
                int before = tasks.countGuidePictures(org, task.id());
                int added = taskService.addGuidePictures(org, task.id(), sender.id(), pictures, note);
                if (added == 0) {
                    return say(before >= TaskService.MAX_GUIDE_PICTURES
                            ? "*#" + no + "* işinde en fazla " + TaskService.MAX_GUIDE_PICTURES
                                    + " açıklama fotoğrafı olabilir."
                            : "*#" + no + "* — bu fotoğraf zaten bir işe bağlı.");
                }
                // Whoever is on the other side of the task sees it: the holder, or the one who gave it.
                UUID otherSide = sender.id().equals(task.assigneeId()) ? task.assignerId() : task.assigneeId();
                Optional<Person> other = otherSide == null || otherSide.equals(sender.id()) ? Optional.empty()
                        : people.find(org, otherSide).filter(Person::active);
                out.add(Outgoing.reply("*#" + no + "* işine " + added + " açıklama fotoğrafı eklendi."
                        + other.map(person -> " " + person.fullName() + " adlı kişiye "
                                + (showPictures ? "gönderildi." : "bildirildi.")).orElse(""), task.id()));
                if (other.isPresent() && showPictures) {
                    List<InboundStore.GuidePicture> guides = inbound.findGuidePictures(org, task.id());
                    List<InboundStore.GuidePicture> fresh = guides.subList(Math.max(0, guides.size() - added),
                            guides.size());
                    for (int i = 0; i < fresh.size(); i++) {
                        out.add(Outgoing.picture(other.get(), guideCaption(no, i + 1, fresh.size(),
                                sender.fullName() + (i == 0 ? "\n" + task.title() : ""), fresh.get(i).note()),
                                task.id(), fresh.get(i).picture()));
                    }
                } else {
                    other.ifPresent(person -> out.add(Outgoing.to(person, "*#" + no + "* işine " + added
                            + " açıklama fotoğrafı eklendi — " + sender.fullName() + "\n" + task.title()
                            + (note == null ? "" : "\n" + note), task.id())));
                }
            }
            case SEND_BACK -> {
                ReasonCode reason = reason(rest, ReasonCode.Use.REWORK);
                if (reason == null) {
                    return ask(reasonList("iade", no, ReasonCode.Use.REWORK), "iade " + no);
                }
                boolean closing = task.status() == TaskStatus.CLOSURE_PENDING;
                taskService.apply(org, task.id(), closing
                        ? new TaskCommand.RejectClosure(sender.id(), reason)
                        : new TaskCommand.ReturnForRework(sender.id(), reason));
                out.add(Outgoing.reply("*#" + no + "* düzeltme için geri gönderildi (" + Texts.reason(reason) + ").",
                        task.id()));
                tell(out, sender, task.assigneeId(), "*#" + no + "* geri gönderildi — " + sender.fullName()
                        + ": " + Texts.reason(reason) + "\n" + task.title()
                        + "\nDüzeltince fotoğrafla birlikte: *yaptım " + no + "*", task);
                if (closing) {
                    tell(out, sender, task.assignerId(), "*#" + no + "* kapanış onayında geri gönderildi — "
                            + sender.fullName() + ": " + Texts.reason(reason) + "\n" + task.title(), task);
                }
            }
            case TAKE_OVER -> {
                Optional<LocalDate> due = DueDateParser.parse(rest, taskService.today());
                if (due.isEmpty()) {
                    return ask(dateHint("üstlen", no), "üstlen " + no);
                }
                Task after = taskService.apply(org, task.id(), new TaskCommand.TakeOver(sender.id(), due.get()));
                String date = DAY.format(after.dueDate());
                out.add(Outgoing.reply("*#" + no + "* artık sizde. Termin: " + date, task.id()));
                String word = "*#" + no + "* işini " + sender.fullName() + " üstlendi. Termin: " + date
                        + "\n" + task.title();
                tell(out, sender, task.escalatedFromId(), word, task);
                if (!task.assignerId().equals(task.escalatedFromId())) {
                    tell(out, sender, task.assignerId(), word, task);
                }
            }
            case GIVE_TIME -> {
                Optional<LocalDate> due = DueDateParser.parse(rest, taskService.today());
                if (due.isEmpty()) {
                    return ask(dateHint("süre", no), "süre " + no);
                }
                Task after = taskService.apply(org, task.id(), new TaskCommand.ExtendDue(sender.id(), due.get()));
                String date = DAY.format(after.dueDate());
                out.add(Outgoing.reply("*#" + no + "* ek süreyle " + name(org, after.assigneeId())
                        + " adlı kişiye geri verildi. Yeni termin: " + date, task.id()));
                tell(out, sender, after.assigneeId(), "*#" + no + "* için ek süre verildi — " + sender.fullName()
                        + "\n" + task.title() + "\nİş sizde. Yeni termin: " + date, task);
                if (!task.assignerId().equals(after.assigneeId())) {
                    tell(out, sender, task.assignerId(), "*#" + no + "* için ek süre verildi — "
                            + sender.fullName() + ". Yeni termin: " + date + "\n" + task.title(), task);
                }
            }
            case REASSIGN -> {
                if (rest.isBlank()) {
                    return ask("Kime verileceğini yazın: *aktar " + no + " Ad Soyad*", "aktar " + no);
                }
                Who next = who(org, rest);
                if (next.person() == null) {
                    return say(next.problem());
                }
                taskService.apply(org, task.id(), new TaskCommand.Reassign(sender.id(), next.person().id()));
                out.add(Outgoing.reply("*#" + no + "* " + next.person().fullName() + " adlı kişiye verildi.",
                        task.id()));
                tell(out, sender, next.person().id(), newTask(task, sender.fullName()), task);
                if (!task.assigneeId().equals(next.person().id())) {
                    tell(out, sender, task.assigneeId(), "*#" + no + "* başkasına verildi ("
                            + next.person().fullName() + "); sizden alındı.\n" + task.title(), task);
                }
                if (task.escalatedFromId() != null && !task.escalatedFromId().equals(task.assigneeId())) {
                    tell(out, sender, task.escalatedFromId(), "*#" + no + "* başkasına verildi ("
                            + next.person().fullName() + ").\n" + task.title(), task);
                }
            }
            case CANCEL -> {
                ReasonCode reason = reason(rest, ReasonCode.Use.CANCEL);
                if (reason == null) {
                    return ask(reasonList("iptal", no, ReasonCode.Use.CANCEL), "iptal " + no);
                }
                taskService.apply(org, task.id(), new TaskCommand.Cancel(sender.id(), reason));
                out.add(Outgoing.reply("*#" + no + "* iptal edildi (" + Texts.reason(reason) + ").", task.id()));
                tell(out, sender, task.assigneeId(), "*#" + no + "* iptal edildi — " + sender.fullName()
                        + ": " + Texts.reason(reason) + "\n" + task.title(), task);
            }
            default -> throw new IllegalStateException("not a task command: " + parsed.verb());
        }
        return out;
    }

    // ---------- a photo that came without words ----------

    private List<Outgoing> photoWithoutCommand(Person sender, InboundMessage message) {
        UUID org = sender.orgId();
        Instant since = clock.instant().minus(PHOTO_AFTER_REPORT);
        List<Task> justReported = tasks.findHeldBy(org, sender.id(), List.of(TaskStatus.DONE_REPORTED)).stream()
                .filter(task -> tasks.findLatestDoneReport(org, task.id(), sender.id())
                        .filter(report -> !report.at().isBefore(since)).isPresent())
                .toList();
        if (justReported.size() == 1) {
            // The rest of an album: it joins the report quietly, one answer per photo would be noise.
            boolean added = taskService.addToOpenReport(org, justReported.get(0).id(), sender.id(),
                    evidence(message.providerMessageId(), message.mediaMime()), since);
            if (added) {
                // Nothing is said to the sender; whoever checks the work sees the extra picture.
                Task task = justReported.get(0);
                List<Outgoing> out = new ArrayList<>();
                if (showPictures) {
                    people.find(org, task.assignerId()).filter(Person::active)
                            .filter(reviewer -> !reviewer.id().equals(sender.id()))
                            .ifPresent(reviewer -> out.add(Outgoing.picture(reviewer,
                                    "*#" + task.refNo() + "* ek fotoğraf — " + sender.fullName(), task.id(),
                                    new PictureRef(message.chatId(), message.providerMessageId()))));
                }
                return out;
            }
        }
        long window = clock.instant().getEpochSecond() / PHOTO_AFTER_REPORT.toSeconds();
        return List.of(new Outgoing(null,
"Fotoğraf alındı. Hangi işe ait olduğunu yazın: iş bittiyse *yaptım 12*, yapılacak işi "
                        + "anlatıyorsa *foto ekle 12* (12 yerine iş numarası). "
                        + "Son " + PHOTO_BEFORE_REPORT.toMinutes() + " dakikada gönderdiğiniz fotoğraflar o işe eklenir.",
                null, "photo-hint:" + sender.id() + ":" + window));
    }

    /** The line under a picture that shows the work. */
    private static String guideCaption(long no, int index, int of, String from, String note) {
        return "*#" + no + "* açıklama fotoğrafı" + (of > 1 ? " " + index + "/" + of : "")
                + (from == null ? "" : " — " + from) + (note == null || note.isBlank() ? "" : "\n" + note);
    }

    /** Something to look at: a photo, or a picture the gateway gave no type for. */
    static boolean isPicture(String mimeType) {
        return mimeType == null || mimeType.toLowerCase(java.util.Locale.ROOT).startsWith("image/");
    }

    /** A voice note is something said, not something shown: it is never evidence of finished work. */
    static boolean isVoice(String mimeType) {
        return mimeType != null && mimeType.toLowerCase(java.util.Locale.ROOT).startsWith("audio/");
    }

    private static MessageEvidence evidence(String providerMessageId, String mimeType) {
        return new MessageEvidence(InboundStore.CHANNEL, providerMessageId, mimeType);
    }

    // ---------- which task is meant ----------

    private record Found(Task task, String problem, boolean choose) {

        Found(Task task, String problem) {
            this(task, problem, false);
        }
    }

    /** The number typed, else the task of the message being answered, else the only one the command fits. */
    private Found find(Person sender, InboundMessage message, Parsed parsed) {
        UUID org = sender.orgId();
        if (parsed.refNo() != null) {
            return tasks.findByRefNo(org, parsed.refNo())
                    .map(task -> new Found(task, null))
                    .orElseGet(() -> new Found(null, "*#" + parsed.refNo() + "* numaralı iş bulunamadı."));
        }
        Optional<Task> answered = outbound.findTaskOfSentMessage(org, sender.id(), message.replyToProviderId())
                .flatMap(taskId -> tasks.find(org, taskId));
        if (answered.isPresent()) {
            return new Found(answered.get(), null);
        }
        List<Task> fits = candidates(sender, parsed.verb());
        if (fits.size() == 1) {
            return new Found(fits.get(0), null);
        }
        if (fits.isEmpty()) {
            return new Found(null, NOTHING_FITS);
        }
        StringBuilder text = new StringBuilder("Hangi iş? Bu mesajı yanıtlayıp numarasını yazın:");
        fits.stream().limit(MAX_LINES).forEach(task ->
                text.append("\n#").append(task.refNo()).append(' ').append(task.title()));
        return new Found(null, text.toString(), true);
    }

    /** The tasks a command could be about for this person; all of them are theirs to see. */
    private List<Task> candidates(Person sender, Verb verb) {
        UUID org = sender.orgId();
        UUID me = sender.id();
        return switch (verb) {
            case ACCEPT, DECLINE -> tasks.findHeldBy(org, me, List.of(TaskStatus.ASSIGNED));
            case HAND_UP, ASK_SUPPORT -> tasks.findHeldBy(org, me, OPEN_FOR_HOLDER);
            case DONE -> tasks.findHeldBy(org, me, List.of(TaskStatus.ACCEPTED, TaskStatus.RETURNED));
            case APPROVE, SEND_BACK, PICTURES -> {
                List<Task> all = new ArrayList<>(tasks.findAwaitingReviewBy(org, me));
                all.addAll(tasks.findAwaitingClosureBy(org, me));
                yield all;
            }
            case TAKE_OVER, GIVE_TIME -> tasks.findHeldBy(org, me, List.of(TaskStatus.ESCALATED));
            case ATTACH, LINKED -> {
                // Open work this person gave or holds.
                java.util.Map<UUID, Task> open = new java.util.LinkedHashMap<>();
                tasks.findGivenBy(org, me, OPEN_FOR_HOLDER).forEach(task -> open.put(task.id(), task));
                tasks.findHeldBy(org, me, OPEN_FOR_HOLDER).forEach(task -> open.putIfAbsent(task.id(), task));
                yield open.values().stream().sorted(java.util.Comparator.comparingLong(Task::refNo)).toList();
            }
            case REASSIGN -> {
                List<Task> all = new ArrayList<>(tasks.findHeldBy(org, me, List.of(TaskStatus.ESCALATED)));
                all.addAll(tasks.findDeclinedAssignedBy(org, me));
                yield all;
            }
            case CANCEL -> tasks.findDeclinedAssignedBy(org, me);
            default -> List.of();
        };
    }

    // ---------- who is meant ----------

    private record Who(Person person, String problem) {
    }

    /** A person by name: the full name, or enough of it to mean exactly one active person. */
    private Who who(UUID org, String typed) {
        String wanted = CommandParser.fold(typed);
        if (wanted.isEmpty()) {
            return new Who(null, "Kişinin adını yazın.");
        }
        List<Person> active = people.listActive(org);
        List<Person> exact = active.stream()
                .filter(person -> CommandParser.fold(person.fullName()).equals(wanted)).toList();
        if (exact.size() == 1) {
            return new Who(exact.get(0), null);
        }
        String[] parts = wanted.split(" ");
        List<Person> matching = active.stream().filter(person -> {
            String[] names = CommandParser.fold(person.fullName()).split(" ");
            return Arrays.stream(parts).allMatch(part -> Arrays.stream(names).anyMatch(n -> n.startsWith(part)));
        }).toList();
        if (matching.size() == 1) {
            return new Who(matching.get(0), null);
        }
        String shown = typed.replaceAll("\\s+", " ").strip();
        if (matching.isEmpty()) {
            return new Who(null, "\"" + shown + "\" adında kayıtlı kişi bulunamadı.");
        }
        return new Who(null, "\"" + shown + "\" birden fazla kişiye uyuyor: "
                + String.join(", ", matching.stream().limit(MAX_LINES).map(Person::fullName).toList())
                + ". Ad ve soyadı birlikte yazın.");
    }

    private String name(UUID org, UUID personId) {
        if (personId == null) {
            return "—";
        }
        return people.find(org, personId).map(Person::fullName).orElse("—");
    }

    // ---------- wording helpers ----------

    /** Word to somebody other than the writer; people who have left are not written to. */
    private void tell(List<Outgoing> out, Person sender, UUID personId, String text, Task task) {
        if (personId == null || personId.equals(sender.id())) {
            return;
        }
        people.find(sender.orgId(), personId).filter(Person::active)
                .ifPresent(person -> out.add(Outgoing.to(person, text, task.id())));
    }

    /** Word to somebody who has not been told anything in this answer yet. */
    private void tellOnce(List<Outgoing> out, Person sender, UUID personId, String text, Task task) {
        boolean told = personId == null
                || out.stream().anyMatch(sent -> sent.to() != null && sent.to().id().equals(personId));
        if (!told) {
            tell(out, sender, personId, text, task);
        }
    }

    /**
     * Word to every admin who has not heard it in this answer already: the desk sees how
     * each task ends, also the ones it neither handed out nor approved.
     */
    private void tellAdmins(List<Outgoing> out, Person sender, Task task, String text) {
        for (Person admin : people.listAdmins(sender.orgId())) {
            boolean told = admin.id().equals(sender.id()) || out.stream()
                    .anyMatch(sent -> sent.to() != null && sent.to().id().equals(admin.id()));
            if (!told) {
                out.add(Outgoing.to(admin, text, task.id()));
            }
        }
    }

    /**
     * Shows the pictures of the latest report to somebody who has to decide
     * on it. They follow the words as separate messages, so a picture that
     * cannot be shown never holds back the request itself.
     */
    private void show(List<Outgoing> out, Person sender, UUID personId, Task task) {
        if (!showPictures || personId == null || personId.equals(sender.id())) {
            return;
        }
        Optional<Person> person = people.find(sender.orgId(), personId).filter(Person::active);
        if (person.isEmpty()) {
            return;
        }
        List<PictureRef> pictures = inbound.findReportPictures(sender.orgId(), task.id());
        int shown = Math.min(pictures.size(), picturesPerNotice);
        for (int i = 0; i < shown; i++) {
            String caption = "*#" + task.refNo() + "* fotoğraf " + (i + 1) + "/" + pictures.size()
                    + (i == shown - 1 && shown < pictures.size()
                            ? " — kalanlar için: *foto " + task.refNo() + "*" : "");
            out.add(Outgoing.picture(person.get(), caption, task.id(), pictures.get(i)));
        }
    }

    /** The people a task belongs to: who gave it, who holds it, who handed it up, who signs it off. */
    private static boolean isParty(Person person, Task task) {
        UUID id = person.id();
        return id.equals(task.assignerId()) || id.equals(task.assigneeId())
                || id.equals(task.closureApproverId()) || id.equals(task.escalatedFromId());
    }

    private static ReasonCode reason(String typed, ReasonCode.Use use) {
        String text = typed == null ? "" : typed.strip();
        if (!text.matches("[0-9]{1,2}")) {
            return null;
        }
        List<ReasonCode> list = Texts.reasons(use);
        int index = Integer.parseInt(text);
        return index >= 1 && index <= list.size() ? list.get(index - 1) : null;
    }

    /** The word a command is written with; what a reply to one of our questions is completed from. */
    private static String word(Verb verb) {
        return switch (verb) {
            case ACCEPT -> "kabul";
            case DECLINE -> "ret";
            case ASK_SUPPORT -> "destek";
            case DONE -> "yaptım";
            case APPROVE -> "onay";
            case SEND_BACK -> "iade";
            case TAKE_OVER -> "üstlen";
            case GIVE_TIME -> "süre";
            case REASSIGN -> "aktar";
            case CANCEL -> "iptal";
            case PICTURES -> "foto";
            case ATTACH -> "foto ekle";
            case LINKED -> "bağlı iş";
            default -> "devret";
        };
    }

    /** The command with a gap where the task number goes, keeping what was typed after it. */
    private static String choosePrefix(Parsed parsed) {
        String rest = parsed.rest() == null ? "" : parsed.rest().strip();
        String prefix = rest.isEmpty() || rest.contains("{}") ? word(parsed.verb())
                : word(parsed.verb()) + " {} " + rest;
        return prefix.length() > MAX_PREFIX ? word(parsed.verb()) : prefix;
    }

    private static String reasonList(String word, long no, ReasonCode.Use use) {
        return reasonList(word, no, "", use);
    }

    /** @param name the person already typed, repeated in the example so it is not lost when they answer */
    private static String reasonList(String word, long no, String name, ReasonCode.Use use) {
        List<ReasonCode> list = Texts.reasons(use);
        String who = name == null || name.isBlank() ? "" : " " + name.replaceAll("\\s+", " ").strip();
        StringBuilder text = new StringBuilder("*#").append(no).append("* için neden seçin; numarasıyla yazın, ör. *")
                .append(word).append(' ').append(no).append(who).append(" 1*:");
        for (int i = 0; i < list.size(); i++) {
            text.append('\n').append(i + 1).append(" — ").append(Texts.reason(list.get(i)));
        }
        return text.toString();
    }

    private static String dateHint(String word, long no) {
        return "*#" + no + "* için tarih yazın: *" + word + " " + no + " yarın*, *" + word + " " + no
                + " cuma*, *" + word + " " + no + " 3 gün* ya da *" + word + " " + no + " 15.01*";
    }

    private static List<Outgoing> say(String text) {
        return List.of(Outgoing.reply(text));
    }

    /** An answer that asks for what is missing; replying to it with just that completes the command. */
    private static List<Outgoing> ask(String text, String replyPrefix) {
        return List.of(Outgoing.ask(text, replyPrefix));
    }
}
