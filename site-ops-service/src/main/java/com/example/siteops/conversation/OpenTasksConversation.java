package com.example.siteops.conversation;

import com.example.siteops.channel.InboundMessage;
import com.example.siteops.domain.Task;
import com.example.siteops.domain.TaskStatus;
import com.example.siteops.service.Person;
import com.example.siteops.service.TaskRepository;
import com.example.siteops.service.TaskService;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * The first thing a person can ask: "işlerim" — what is on me right now.
 * Anything else gets a short note saying what is understood today.
 */
@Component
public class OpenTasksConversation implements ConversationHandler {

    private static final Locale TURKISH = Locale.forLanguageTag("tr");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final int MAX_LINES = 20;
    private static final Set<String> ASKS_FOR_OPEN_TASKS =
            Set.of("islerim", "isler", "bekleyen islerim", "bekleyen isler", "acik islerim");
    private static final List<TaskStatus> OPEN_FOR_HOLDER =
            Arrays.stream(TaskStatus.values()).filter(TaskStatus::isOpenForHolder).toList();

    private final TaskRepository tasks;
    private final TaskService taskService;

    public OpenTasksConversation(TaskRepository tasks, TaskService taskService) {
        this.tasks = tasks;
        this.taskService = taskService;
    }

    @Override
    public List<String> handle(Person sender, InboundMessage message) {
        if (!ASKS_FOR_OPEN_TASKS.contains(fold(message.body()))) {
            return List.of("Şu an yalnızca *işlerim* yazarak üzerinizdeki işleri görebilirsiniz.");
        }
        List<Task> open = tasks.findHeldBy(sender.orgId(), sender.id(), OPEN_FOR_HOLDER);
        if (open.isEmpty()) {
            return List.of("Üzerinizde bekleyen iş yok.");
        }
        LocalDate today = taskService.today();
        StringBuilder text = new StringBuilder("Üzerinizdeki işler (").append(open.size()).append("):");
        open.stream().limit(MAX_LINES).forEach(task -> text.append('\n').append(line(task, today)));
        if (open.size() > MAX_LINES) {
            text.append("\n… ve ").append(open.size() - MAX_LINES).append(" iş daha");
        }
        return List.of(text.toString());
    }

    private static String line(Task task, LocalDate today) {
        return "#" + task.refNo() + " " + task.title() + " — " + standing(task, today);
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

    /**
     * Lower-cases the Turkish way and drops the letters people type either
     * way on a phone keyboard, so "İşlerim", "ISLERIM" and "islerim?" are the
     * same word.
     */
    static String fold(String raw) {
        if (raw == null) {
            return "";
        }
        String lower = raw.toLowerCase(TURKISH)
                .replace('ı', 'i').replace('ş', 's').replace('ğ', 'g')
                .replace('ü', 'u').replace('ö', 'o').replace('ç', 'c');
        return lower.replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").strip();
    }
}
