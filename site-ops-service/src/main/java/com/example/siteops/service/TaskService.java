package com.example.siteops.service;

import com.example.siteops.domain.ReasonCode;
import com.example.siteops.domain.Task;
import com.example.siteops.domain.TaskCommand;
import com.example.siteops.domain.TaskEventType;
import com.example.siteops.domain.TaskKind;
import com.example.siteops.domain.TaskRuleViolation;
import com.example.siteops.domain.TaskStateMachine;
import com.example.siteops.domain.TaskStatus;
import com.example.siteops.domain.TaskTransition;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies the lifecycle rules to stored tasks. Each call is one transaction:
 * the new state and its history row are written together or not at all.
 */
@Service
public class TaskService {

    private final TaskRepository tasks;
    private final PersonDirectory people;
    private final Clock clock;
    private final ZoneId siteZone;
    private final TaskStateMachine rules = new TaskStateMachine();

    public TaskService(
            TaskRepository tasks,
            PersonDirectory people,
            Clock clock,
            // "Today" for due dates is the site's day, not the server's.
            @Value("${site-ops.zone:Europe/Istanbul}") String siteZone) {
        this.tasks = tasks;
        this.people = people;
        this.clock = clock;
        this.siteZone = ZoneId.of(siteZone);
    }

    @Transactional
    public Task assign(
            UUID orgId, TaskKind kind, String title, String description,
            UUID assignerId, UUID assigneeId, UUID closureApproverId) {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("title is required");
        }
        requireActivePerson(orgId, assignerId, "assigner");
        requireActivePerson(orgId, assigneeId, "assignee");
        if (closureApproverId != null) {
            requireActivePerson(orgId, closureApproverId, "closure approver");
        }
        Task task = new Task(
                UUID.randomUUID(), orgId, tasks.nextRefNo(orgId), kind, title.strip(),
                TaskStatus.ASSIGNED, assignerId, assigneeId, closureApproverId, null, null, 0L);
        tasks.insert(task, description == null || description.isBlank() ? null : description.strip());
        tasks.insertEvent(
                new TaskTransition(task, TaskEventType.ASSIGNED, assignerId, null, null, assigneeId, null),
                null);
        return task;
    }

    /**
     * Applies a command as given. Handing a task up and reporting it done have
     * their own methods because part of those commands must come from storage,
     * not from the caller: who the superior is, and how much evidence exists.
     */
    @Transactional
    public Task apply(UUID orgId, UUID taskId, TaskCommand command) {
        if (command instanceof TaskCommand.Escalate || command instanceof TaskCommand.ReportDone) {
            throw new IllegalArgumentException("use the dedicated method for " + command.getClass().getSimpleName());
        }
        return write(orgId, taskId, command, List.of());
    }

    /**
     * Hands a task up to the holder's nearest active superior. The superior
     * comes from this organisation's directory, so the person cannot pick who
     * receives it and the task cannot leave the organisation.
     */
    @Transactional
    public Task escalate(UUID orgId, UUID taskId, UUID actorId, ReasonCode reason) {
        if (people.find(orgId, actorId).isEmpty()) {
            throw new TaskRuleViolation(TaskRuleViolation.Code.NOT_ALLOWED, "unknown person");
        }
        UUID superiorId = people.findActiveSuperior(orgId, actorId).map(Person::id).orElse(null);
        return write(orgId, taskId, new TaskCommand.Escalate(actorId, reason, superiorId), List.of());
    }

    /** Reports a task finished, storing the attached evidence with the report. */
    @Transactional
    public Task reportDone(UUID orgId, UUID taskId, UUID actorId, List<EvidenceRef> evidence) {
        return write(orgId, taskId, new TaskCommand.ReportDone(actorId, evidence.size()), evidence);
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(siteZone));
    }

    private Task write(UUID orgId, UUID taskId, TaskCommand command, List<EvidenceRef> evidence) {
        Task before = tasks.find(orgId, taskId)
                .orElseThrow(() -> new TaskNotFoundException("task not found"));
        if (command instanceof TaskCommand.Reassign reassign && reassign.newAssigneeId() != null) {
            requireActivePerson(orgId, reassign.newAssigneeId(), "new assignee");
        }
        TaskTransition transition = rules.apply(before, command, today());
        if (!tasks.update(before, transition.task())) {
            throw new TaskConflictException("task changed while it was being updated");
        }
        UUID eventId = tasks.insertEvent(transition, null);
        for (EvidenceRef ref : evidence) {
            tasks.insertEvidence(before, eventId, ref);
        }
        return tasks.find(orgId, taskId).orElseThrow();
    }

    private void requireActivePerson(UUID orgId, UUID personId, String role) {
        if (personId == null) {
            throw new IllegalArgumentException(role + " is required");
        }
        Person person = people.find(orgId, personId)
                .orElseThrow(() -> new IllegalArgumentException(role + " is not in the directory"));
        if (!person.active()) {
            throw new IllegalArgumentException(role + " is not active");
        }
    }
}
