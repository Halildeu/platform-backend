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

    /** How many pictures showing the work one task can carry. */
    public static final int MAX_GUIDE_PICTURES = 10;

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
        return assign(orgId, kind, title, description, assignerId, assigneeId, closureApproverId, null);
    }

    /**
     * As above, with the date the assigner wants it by. It is a proposal: the
     * task is still only handed out, and whoever receives it commits to a
     * date of their own choosing when they accept.
     */
    @Transactional
    public Task assign(
            UUID orgId, TaskKind kind, String title, String description,
            UUID assignerId, UUID assigneeId, UUID closureApproverId, LocalDate proposedDue) {
        if (proposedDue != null && proposedDue.isBefore(today())) {
            throw new IllegalArgumentException("proposed date is in the past");
        }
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
                TaskStatus.ASSIGNED, assignerId, assigneeId, closureApproverId, null, proposedDue, 0L);
        tasks.insert(task, description == null || description.isBlank() ? null : description.strip());
        tasks.insertEvent(
                new TaskTransition(task, TaskEventType.ASSIGNED, assignerId, null, null, assigneeId, proposedDue),
                null);
        return task;
    }

    /**
     * Hands out a task for the sake of another one. Anybody that one belongs
     * to may, while it is open. A task that was itself opened for another
     * cannot have tasks opened for it: the link is one step deep.
     */
    @Transactional
    public Task assignLinked(
            UUID orgId, UUID parentId, TaskKind kind, String title,
            UUID assignerId, UUID assigneeId, UUID closureApproverId) {
        Task parent = tasks.find(orgId, parentId).orElseThrow(() -> new TaskNotFoundException("task not found"));
        if (parent.status().isFinal()) {
            throw new TaskRuleViolation(TaskRuleViolation.Code.WRONG_STATUS, "task is closed");
        }
        boolean party = assignerId.equals(parent.assignerId()) || assignerId.equals(parent.assigneeId())
                || assignerId.equals(parent.closureApproverId()) || assignerId.equals(parent.escalatedFromId());
        if (!party) {
            throw new TaskRuleViolation(TaskRuleViolation.Code.NOT_ALLOWED, "not a party to the task");
        }
        if (tasks.findParent(orgId, parentId).isPresent()) {
            throw new IllegalArgumentException("a linked task cannot have linked tasks");
        }
        Task task = assign(orgId, kind, title, null, assignerId, assigneeId, closureApproverId);
        tasks.setParent(task, parent.id());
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
        return write(orgId, taskId, command, List.of(), List.of());
    }

    /**
     * Hands a task up to the holder's nearest active superior: what happens
     * when the holder names nobody. The superior comes from this
     * organisation's directory, so the task cannot leave the organisation.
     * To hand it to a named person instead, see {@link #handTo}.
     */
    @Transactional
    public Task escalate(UUID orgId, UUID taskId, UUID actorId, ReasonCode reason) {
        if (people.find(orgId, actorId).isEmpty()) {
            throw new TaskRuleViolation(TaskRuleViolation.Code.NOT_ALLOWED, "unknown person");
        }
        UUID superiorId = people.findActiveSuperior(orgId, actorId).map(Person::id).orElse(null);
        return write(orgId, taskId, new TaskCommand.Escalate(actorId, reason, superiorId), List.of(), List.of());
    }

    /**
     * Hands a task to the person the holder asks for support from — a
     * superior or anybody else. The one condition is that they are an active
     * person in this organisation's directory, so the task still cannot leave
     * the organisation. They then hold it the way a superior would: take it
     * over, give more time, pass it on.
     */
    @Transactional
    public Task handTo(UUID orgId, UUID taskId, UUID actorId, ReasonCode reason, UUID targetId) {
        if (people.find(orgId, actorId).isEmpty()) {
            throw new TaskRuleViolation(TaskRuleViolation.Code.NOT_ALLOWED, "unknown person");
        }
        requireActivePerson(orgId, targetId, "person asked for support");
        return write(orgId, taskId, new TaskCommand.Escalate(actorId, reason, targetId), List.of(), List.of());
    }

    /** Reports a task finished, storing the attached evidence with the report. */
    @Transactional
    public Task reportDone(UUID orgId, UUID taskId, UUID actorId, List<EvidenceRef> evidence) {
        return write(orgId, taskId, new TaskCommand.ReportDone(actorId, evidence.size()), evidence, List.of());
    }

    /**
     * Reports a task finished with photos or files that stay in the chat they
     * were sent in. A message that already backs another report is refused:
     * one photo proves one piece of work.
     */
    @Transactional
    public Task reportDoneWithMessages(UUID orgId, UUID taskId, UUID actorId, List<MessageEvidence> evidence) {
        return write(orgId, taskId, new TaskCommand.ReportDone(actorId, evidence.size()), List.of(), evidence);
    }

    /**
     * Adds one more photo or file to the report a person has just filed, while
     * that report is still waiting for review.
     *
     * @param filedSince only a report filed at or after this moment is added to
     * @return false when there is no such report to add to, or the message is already used
     */
    @Transactional
    public boolean addToOpenReport(
            UUID orgId, UUID taskId, UUID actorId, MessageEvidence evidence, java.time.Instant filedSince) {
        Task task = tasks.find(orgId, taskId).orElseThrow(() -> new TaskNotFoundException("task not found"));
        if (task.status() != TaskStatus.DONE_REPORTED || !task.assigneeId().equals(actorId)) {
            return false;
        }
        return tasks.findLatestDoneReport(orgId, taskId, actorId)
                .filter(report -> !report.at().isBefore(filedSince))
                .map(report -> tasks.insertMessageEvidence(task, report.eventId(), evidence))
                .orElse(false);
    }

    /**
     * Puts pictures on a task that show what is to be done. Anybody the task
     * belongs to may, for as long as it is open; it changes nothing about
     * where the task stands.
     *
     * @return how many were put on it: a picture already in use and those past
     *         {@link #MAX_GUIDE_PICTURES} are left out
     */
    @Transactional
    public int addGuidePictures(UUID orgId, UUID taskId, UUID actorId, List<MessageEvidence> pictures, String note) {
        Task task = tasks.find(orgId, taskId).orElseThrow(() -> new TaskNotFoundException("task not found"));
        if (task.status().isFinal()) {
            throw new TaskRuleViolation(TaskRuleViolation.Code.WRONG_STATUS, "task is closed");
        }
        boolean party = actorId.equals(task.assignerId()) || actorId.equals(task.assigneeId())
                || actorId.equals(task.closureApproverId()) || actorId.equals(task.escalatedFromId());
        if (!party) {
            throw new TaskRuleViolation(TaskRuleViolation.Code.NOT_ALLOWED, "not a party to the task");
        }
        int room = MAX_GUIDE_PICTURES - tasks.countGuidePictures(orgId, taskId);
        int added = 0;
        for (MessageEvidence picture : pictures) {
            if (added < room && tasks.insertGuidePicture(task, actorId, picture, note)) {
                added++;
            }
        }
        return added;
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(siteZone));
    }

    private Task write(UUID orgId, UUID taskId, TaskCommand command, List<EvidenceRef> evidence,
            List<MessageEvidence> messageEvidence) {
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
        for (MessageEvidence ref : messageEvidence) {
            if (!tasks.insertMessageEvidence(before, eventId, ref)) {
                throw new TaskConflictException("that photo or file already backs another report");
            }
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
