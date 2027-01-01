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
    /** The most pictures one "foto" request is answered with. */
    private static final int MAX_PICTURES_ON_REQUEST = 10;
    private static final int MAX_TITLE = 300;
    private static final Pattern TRAILING_APPROVER =
            Pattern.compile("(?is)^(.*?)[\\s,;]+onay\\s*:\\s*(.+)$");
    private static final Pattern TRAILING_NUMBER = Pattern.compile("(?s)^(.*?)\\s*\\b([0-9]{1,2})$");
    private static final List<TaskStatus> OPEN_FOR_HOLDER =
            Arrays.stream(TaskStatus.values()).filter(TaskStatus::isOpenForHolder).toList();

    static final String NOT_UNDERSTOOD = "Anlayamadım. Komutları görmek için *yardım* yazın.";
    static final String VOICE_NOT_READ = "Sesli mesajları henüz okuyamıyorum; lütfen yazarak gönderin.";
    static final String NOTHING_OPEN = "Üzerinizde bekleyen iş yok.";
    static final String HELP = """
            Kullanabileceğiniz komutlar:
            *işlerim* — üzerinizdeki ve onayınızı bekleyen işler
            *iş ver Ad Soyad: iş tanımı* — birine iş verir
            *kabul 12 yarın* — işi kabul eder, termin verir (yarın, cuma, 3 gün, 15.01)
            *ret 12* — işi reddeder
            *devret 12* — işi üst amirinize devreder
            *destek 12 Ad Soyad* — işi, destek istediğiniz kişiye iletir (listede kayıtlı herkes olabilir)
            *yaptım 12* — fotoğrafla birlikte, işi tamamlandı bildirir
            *foto 12* — işin son bildirimindeki fotoğrafları gösterir
            *onay 12* — tamamlanan işi onaylar
            *iade 12* — tamamlanan işi düzeltme için geri gönderir
            Size devredilen iş için: *üstlen 12 cuma*, *aktar 12 Ad Soyad*, *süre 12 20.01*
            Verdiğiniz işi geri çekmek için: *iptal 12*
            Bir iş mesajını yanıtlayarak yazarsanız numara gerekmez.""";

    private final TaskRepository tasks;
    private final TaskService taskService;
    private final PersonDirectory people;
    private final InboundStore inbound;
    private final OutboundStore outbound;
    private final Clock clock;
    private final TransactionTemplate nested;
    private final boolean showPictures;
    private final int picturesPerNotice;

    public TaskConversation(TaskRepository tasks, TaskService taskService, PersonDirectory people,
            InboundStore inbound, OutboundStore outbound, Clock clock,
            PlatformTransactionManager transactionManager,
            @Value("${site-ops.pictures.show-enabled:false}") boolean showPictures,
            @Value("${site-ops.pictures.per-notice:4}") int picturesPerNotice) {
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

    @Override
    public List<Outgoing> handle(Person sender, InboundMessage message) {
        Parsed parsed = CommandParser.parse(message.body());
        return switch (parsed.verb()) {
            case LIST_MINE -> List.of(Outgoing.reply(summary(sender)));
            case HELP -> List.of(Outgoing.reply(HELP));
            case NONE -> {
                if (!message.hasMedia()) {
                    yield List.of(Outgoing.reply(NOT_UNDERSTOOD));
                }
                yield isVoice(message.mediaMime())
                        ? List.of(Outgoing.reply(VOICE_NOT_READ))
                        : photoWithoutCommand(sender, message);
            }
            case ASSIGN -> guarded(null, () -> assign(sender, parsed.rest()));
            default -> onTask(sender, message, parsed);
        };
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
                    task -> "#" + task.refNo() + " " + task.title() + " — " + standing(task, today)));
        }
        List<Task> review = tasks.findAwaitingReviewBy(org, person.id());
        if (!review.isEmpty()) {
            blocks.add(block("Kontrolünüzü bekleyenler", review,
                    task -> "#" + task.refNo() + " " + task.title() + " — " + name(org, task.assigneeId())
                            + " tamamladı: *onay " + task.refNo() + "* / *iade " + task.refNo() + "*"));
        }
        List<Task> closure = tasks.findAwaitingClosureBy(org, person.id());
        if (!closure.isEmpty()) {
            blocks.add(block("Kapanış onayınızı bekleyenler", closure,
                    task -> "#" + task.refNo() + " " + task.title() + " — *onay " + task.refNo()
                            + "* / *iade " + task.refNo() + "*"));
        }
        List<Task> declined = tasks.findDeclinedAssignedBy(org, person.id());
        if (!declined.isEmpty()) {
            blocks.add(block("Reddedilen işleriniz", declined,
                    task -> "#" + task.refNo() + " " + task.title() + " — " + name(org, task.assigneeId())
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

    // ---------- handing out ----------

    private List<Outgoing> assign(Person sender, String rest) {
        int colon = rest.indexOf(':');
        if (colon < 1 || colon == rest.length() - 1) {
            return say("Şöyle yazın: *iş ver Ad Soyad: iş tanımı*\n"
                    + "Kapanışı başka biri onaylayacaksa sona ekleyin: *, onay: Ad Soyad*");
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
            return say("İş tanımı boş olamaz. Örnek: *iş ver Ad Soyad: 3. kat kalıp sökümü*");
        }
        if (title.length() > MAX_TITLE) {
            return say("İş tanımı en fazla " + MAX_TITLE + " karakter olabilir; kısaltıp tekrar yazın.");
        }
        Who assignee = who(sender.orgId(), rest.substring(0, colon));
        if (assignee.person() == null) {
            return say(assignee.problem());
        }
        Person approver = null;
        if (approverName != null) {
            Who found = who(sender.orgId(), approverName);
            if (found.person() == null) {
                return say("Kapanış onayı için: " + found.problem());
            }
            approver = found.person();
        }
        Task task = taskService.assign(sender.orgId(), TaskKind.TASK, title, null,
                sender.id(), assignee.person().id(), approver == null ? null : approver.id());

        List<Outgoing> out = new ArrayList<>();
        String opened = "*#" + task.refNo() + "* açıldı → " + assignee.person().fullName() + "\n" + task.title();
        if (approver != null) {
            opened += "\nKapanış onayı: " + approver.fullName();
        }
        if (assignee.person().id().equals(sender.id())) {
            opened += "\nTermin için: *kabul " + task.refNo() + " yarın*";
        }
        out.add(Outgoing.reply(opened, task.id()));
        tell(out, sender, assignee.person().id(), newTask(task, sender.fullName()), task);
        return out;
    }

    private static String newTask(Task task, String from) {
        long no = task.refNo();
        return "Yeni iş *#" + no + "*: " + task.title()
                + "\nVeren: " + from
                + "\nKabul için termin yazın: *kabul " + no + " yarın* (ya da cuma, 3 gün, 15.01)"
                + "\nYapamıyorsanız: *ret " + no + "* · Üst amirinize: *devret " + no + "*";
    }

    // ---------- commands on one task ----------

    private List<Outgoing> onTask(Person sender, InboundMessage message, Parsed parsed) {
        Found found = find(sender, message, parsed);
        if (found.task() == null) {
            return say(found.problem());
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
                if (due.isEmpty()) {
                    return say(dateHint("kabul", no));
                }
                Task after = taskService.apply(org, task.id(), new TaskCommand.Accept(sender.id(), due.get()));
                out.add(Outgoing.reply("*#" + no + "* kabul edildi. Termin: " + DAY.format(after.dueDate()), task.id()));
                tell(out, sender, task.assignerId(), "*#" + no + "* kabul edildi — " + sender.fullName()
                        + "\n" + task.title() + "\nTermin: " + DAY.format(after.dueDate()), task);
            }
            case DECLINE -> {
                ReasonCode reason = reason(rest, ReasonCode.Use.CANNOT_DO);
                if (reason == null) {
                    return say(reasonList("ret", no, ReasonCode.Use.CANNOT_DO));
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
                        return say(reasonList(word(parsed.verb()), no, typedName, ReasonCode.Use.CANNOT_DO));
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
                    return say(reasonList("devret", no, typedName, ReasonCode.Use.CANNOT_DO));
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
                    return say("*#" + no + "* için fotoğraf gerekli. Fotoğrafı gönderirken açıklamasına *yaptım "
                            + no + "* yazın; ya da önce fotoğrafı, ardından *yaptım " + no + "* gönderin.");
                }
                taskService.reportDoneWithMessages(org, task.id(), sender.id(), photos);
                out.add(Outgoing.reply("*#" + no + "* tamamlandı olarak bildirildi (" + photos.size()
                        + " fotoğraf). Kontrol: " + name(org, task.assignerId()), task.id()));
                tell(out, sender, task.assignerId(), "*#" + no + "* tamamlandı bildirildi — " + sender.fullName()
                        + ", " + photos.size() + " fotoğraf\n" + task.title()
                        + "\nUygunsa: *onay " + no + "* · Değilse: *iade " + no + "*", task);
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
                List<PictureRef> pictures = inbound.findReportPictures(org, task.id());
                if (pictures.isEmpty()) {
                    return say("*#" + no + "* için gösterilecek fotoğraf yok.");
                }
                if (!showPictures) {
                    return say("*#" + no + "* için " + pictures.size()
                            + " fotoğraf kayıtlı. Fotoğraf gösterme henüz açık değil.");
                }
                int shown = Math.min(pictures.size(), MAX_PICTURES_ON_REQUEST);
                for (int i = 0; i < shown; i++) {
                    String caption = "*#" + no + "* fotoğraf " + (i + 1) + "/" + pictures.size()
                            + (i == shown - 1 && shown < pictures.size()
                                    ? " — en fazla " + MAX_PICTURES_ON_REQUEST + " fotoğraf gösterilir" : "");
                    out.add(Outgoing.picture(null, caption, task.id(), pictures.get(i)));
                }
            }
            case SEND_BACK -> {
                ReasonCode reason = reason(rest, ReasonCode.Use.REWORK);
                if (reason == null) {
                    return say(reasonList("iade", no, ReasonCode.Use.REWORK));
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
                    return say(dateHint("üstlen", no));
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
                    return say(dateHint("süre", no));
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
                    return say("Kime verileceğini yazın: *aktar " + no + " Ad Soyad*");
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
                    return say(reasonList("iptal", no, ReasonCode.Use.CANCEL));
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
                "Fotoğraf alındı. Hangi işe ait olduğunu yazın: *yaptım 12* (12 yerine iş numarası). "
                        + "Son " + PHOTO_BEFORE_REPORT.toMinutes() + " dakikada gönderdiğiniz fotoğraflar o işe eklenir.",
                null, "photo-hint:" + sender.id() + ":" + window));
    }

    /** A voice note is something said, not something shown: it is never evidence of finished work. */
    static boolean isVoice(String mimeType) {
        return mimeType != null && mimeType.toLowerCase(java.util.Locale.ROOT).startsWith("audio/");
    }

    private static MessageEvidence evidence(String providerMessageId, String mimeType) {
        return new MessageEvidence(InboundStore.CHANNEL, providerMessageId, mimeType);
    }

    // ---------- which task is meant ----------

    private record Found(Task task, String problem) {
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
            return new Found(null, "Bu komuta uyan bekleyen işiniz yok. *işlerim* yazarak listeyi görebilirsiniz.");
        }
        StringBuilder text = new StringBuilder("Hangi iş? Numarasını da yazın:");
        fits.stream().limit(MAX_LINES).forEach(task ->
                text.append("\n#").append(task.refNo()).append(' ').append(task.title()));
        return new Found(null, text.toString());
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

    private static String word(Verb verb) {
        return verb == Verb.ASK_SUPPORT ? "destek" : "devret";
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
}
