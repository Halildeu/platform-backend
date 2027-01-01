package com.example.siteops.domain;

import com.example.siteops.domain.TaskRuleViolation.Code;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/**
 * The rules of the task lifecycle, and nothing else: no storage, no messaging,
 * no clock. Given a task, a command and today's date it either returns the
 * transition or refuses with a {@link TaskRuleViolation}.
 *
 * <p>Who may do what is decided here from the task itself:
 * <ul>
 *   <li>the <b>holder</b> (assignee) accepts, declines, hands up, reports done;</li>
 *   <li>the <b>assigner</b> reviews, reassigns and cancels;</li>
 *   <li>the <b>closure approver</b>, when there is one, gives the last sign-off;</li>
 *   <li>a <b>superior holding an escalated task</b> takes it over, gives it to
 *       someone else, returns it with more time, or hands it further up.</li>
 * </ul>
 */
public final class TaskStateMachine {

    private static final Set<TaskStatus> ESCALATABLE =
            EnumSet.of(TaskStatus.ASSIGNED, TaskStatus.ACCEPTED, TaskStatus.RETURNED, TaskStatus.ESCALATED);
    private static final Set<TaskStatus> REPORTABLE =
            EnumSet.of(TaskStatus.ACCEPTED, TaskStatus.RETURNED);
    private static final Set<TaskStatus> REASSIGNABLE_BY_ASSIGNER =
            EnumSet.of(TaskStatus.ASSIGNED, TaskStatus.REJECTED, TaskStatus.ACCEPTED,
                    TaskStatus.RETURNED, TaskStatus.ESCALATED);

    public TaskTransition apply(Task task, TaskCommand command, LocalDate today) {
        if (task.status().isFinal()) {
            throw new TaskRuleViolation(Code.WRONG_STATUS, "task is " + task.status());
        }
        return switch (command) {
            case TaskCommand.Accept c -> accept(task, c, today);
            case TaskCommand.Reject c -> reject(task, c);
            case TaskCommand.Reassign c -> reassign(task, c);
            case TaskCommand.Escalate c -> escalate(task, c);
            case TaskCommand.TakeOver c -> takeOver(task, c, today);
            case TaskCommand.ExtendDue c -> extendDue(task, c, today);
            case TaskCommand.ReportDone c -> reportDone(task, c);
            case TaskCommand.ApproveReview c -> approveReview(task, c);
            case TaskCommand.ReturnForRework c -> returnForRework(task, c);
            case TaskCommand.ApproveClosure c -> approveClosure(task, c);
            case TaskCommand.RejectClosure c -> rejectClosure(task, c);
            case TaskCommand.Cancel c -> cancel(task, c);
        };
    }

    private TaskTransition accept(Task task, TaskCommand.Accept c, LocalDate today) {
        requireStatus(task, TaskStatus.ASSIGNED);
        requireHolder(task, c.actorId());
        requireDue(c.dueDate(), today);
        Task next = task.moved(TaskStatus.ACCEPTED, task.assigneeId(), null, c.dueDate());
        return transition(task, next, TaskEventType.ACCEPTED, c.actorId(), null, null, c.dueDate());
    }

    private TaskTransition reject(Task task, TaskCommand.Reject c) {
        requireStatus(task, TaskStatus.ASSIGNED);
        requireHolder(task, c.actorId());
        requireReason(c.reason(), ReasonCode.Use.CANNOT_DO);
        Task next = task.moved(TaskStatus.REJECTED, task.assigneeId(), null, task.dueDate());
        return transition(task, next, TaskEventType.REJECTED, c.actorId(), c.reason(), null, null);
    }

    private TaskTransition reassign(Task task, TaskCommand.Reassign c) {
        boolean byAssigner = c.actorId().equals(task.assignerId())
                && REASSIGNABLE_BY_ASSIGNER.contains(task.status());
        boolean bySuperior = task.status() == TaskStatus.ESCALATED
                && c.actorId().equals(task.assigneeId());
        if (!byAssigner && !bySuperior) {
            // The assigner is the right person at the wrong moment; anybody else,
            // the holder included, is simply not the one who decides this.
            throw new TaskRuleViolation(
                    c.actorId().equals(task.assignerId()) ? Code.WRONG_STATUS : Code.NOT_ALLOWED,
                    "reassign refused in " + task.status());
        }
        if (c.newAssigneeId() == null) {
            throw new TaskRuleViolation(Code.TARGET_REQUIRED, "new assignee missing");
        }
        if (c.newAssigneeId().equals(task.assigneeId())) {
            throw new TaskRuleViolation(Code.TARGET_SAME_PERSON, "already held by that person");
        }
        Task next = task.moved(TaskStatus.ASSIGNED, c.newAssigneeId(), null, null);
        return transition(task, next, TaskEventType.REASSIGNED, c.actorId(), null, c.newAssigneeId(), null);
    }

    private TaskTransition escalate(Task task, TaskCommand.Escalate c) {
        requireStatusIn(task, ESCALATABLE);
        requireHolder(task, c.actorId());
        requireReason(c.reason(), ReasonCode.Use.CANNOT_DO);
        if (c.managerId() == null) {
            throw new TaskRuleViolation(Code.NO_SUPERIOR, "nobody above the holder");
        }
        if (c.managerId().equals(c.actorId())) {
            throw new TaskRuleViolation(Code.TARGET_SAME_PERSON, "cannot hand a task up to oneself");
        }
        // Through a chain of hand-ups the origin stays the person who first could not do it:
        // that is who gets the task back if a superior grants more time.
        UUID origin = task.escalatedFromId() != null ? task.escalatedFromId() : c.actorId();
        Task next = task.moved(TaskStatus.ESCALATED, c.managerId(), origin, task.dueDate());
        return transition(task, next, TaskEventType.ESCALATED, c.actorId(), c.reason(), c.managerId(), null);
    }

    private TaskTransition takeOver(Task task, TaskCommand.TakeOver c, LocalDate today) {
        requireStatus(task, TaskStatus.ESCALATED);
        requireHolder(task, c.actorId());
        requireDue(c.dueDate(), today);
        Task next = task.moved(TaskStatus.ACCEPTED, task.assigneeId(), null, c.dueDate());
        return transition(task, next, TaskEventType.TAKEN_OVER, c.actorId(), null, null, c.dueDate());
    }

    private TaskTransition extendDue(Task task, TaskCommand.ExtendDue c, LocalDate today) {
        requireStatus(task, TaskStatus.ESCALATED);
        requireHolder(task, c.actorId());
        requireDue(c.dueDate(), today);
        // "More time" has to be more time: a task handed up with a date must
        // come back with a later one. A task handed up before anyone gave a
        // date has nothing to compare against.
        if (task.dueDate() != null && !c.dueDate().isAfter(task.dueDate())) {
            throw new TaskRuleViolation(Code.DUE_DATE_NOT_LATER,
                    "date " + c.dueDate() + " is not after the current " + task.dueDate());
        }
        UUID origin = task.escalatedFromId();
        if (origin == null) {
            // Unreachable through this class and refused by the schema; kept so a
            // hand-edited row fails loudly instead of losing the task.
            throw new TaskRuleViolation(Code.TARGET_REQUIRED, "escalated task has no origin");
        }
        Task next = task.moved(TaskStatus.ACCEPTED, origin, null, c.dueDate());
        return transition(task, next, TaskEventType.DUE_EXTENDED, c.actorId(), null, origin, c.dueDate());
    }

    private TaskTransition reportDone(Task task, TaskCommand.ReportDone c) {
        requireStatusIn(task, REPORTABLE);
        requireHolder(task, c.actorId());
        if (c.evidenceCount() < 1) {
            throw new TaskRuleViolation(Code.EVIDENCE_REQUIRED, "completion needs at least one photo or file");
        }
        Task next = task.moved(TaskStatus.DONE_REPORTED, task.assigneeId(), null, task.dueDate());
        return transition(task, next, TaskEventType.DONE_REPORTED, c.actorId(), null, null, null);
    }

    private TaskTransition approveReview(Task task, TaskCommand.ApproveReview c) {
        requireStatus(task, TaskStatus.DONE_REPORTED);
        requireAssigner(task, c.actorId());
        boolean needsSecondSignOff = task.closureApproverId() != null
                && !task.closureApproverId().equals(task.assignerId());
        TaskStatus to = needsSecondSignOff ? TaskStatus.CLOSURE_PENDING : TaskStatus.CLOSED;
        Task next = task.moved(to, task.assigneeId(), null, task.dueDate());
        return transition(task, next, TaskEventType.REVIEW_APPROVED, c.actorId(), null,
                needsSecondSignOff ? task.closureApproverId() : null, null);
    }

    private TaskTransition returnForRework(Task task, TaskCommand.ReturnForRework c) {
        requireStatus(task, TaskStatus.DONE_REPORTED);
        requireAssigner(task, c.actorId());
        requireReason(c.reason(), ReasonCode.Use.REWORK);
        Task next = task.moved(TaskStatus.RETURNED, task.assigneeId(), null, task.dueDate());
        return transition(task, next, TaskEventType.RETURNED_FOR_REWORK, c.actorId(), c.reason(),
                task.assigneeId(), null);
    }

    private TaskTransition approveClosure(Task task, TaskCommand.ApproveClosure c) {
        requireStatus(task, TaskStatus.CLOSURE_PENDING);
        requireClosureApprover(task, c.actorId());
        Task next = task.moved(TaskStatus.CLOSED, task.assigneeId(), null, task.dueDate());
        return transition(task, next, TaskEventType.CLOSURE_APPROVED, c.actorId(), null, null, null);
    }

    private TaskTransition rejectClosure(Task task, TaskCommand.RejectClosure c) {
        requireStatus(task, TaskStatus.CLOSURE_PENDING);
        requireClosureApprover(task, c.actorId());
        requireReason(c.reason(), ReasonCode.Use.REWORK);
        Task next = task.moved(TaskStatus.RETURNED, task.assigneeId(), null, task.dueDate());
        return transition(task, next, TaskEventType.CLOSURE_REJECTED, c.actorId(), c.reason(),
                task.assigneeId(), null);
    }

    private TaskTransition cancel(Task task, TaskCommand.Cancel c) {
        requireAssigner(task, c.actorId());
        requireReason(c.reason(), ReasonCode.Use.CANCEL);
        Task next = task.moved(TaskStatus.CANCELLED, task.assigneeId(), null, task.dueDate());
        return transition(task, next, TaskEventType.CANCELLED, c.actorId(), c.reason(), null, null);
    }

    private static TaskTransition transition(
            Task before, Task after, TaskEventType type, UUID actor,
            ReasonCode reason, UUID target, LocalDate due) {
        return new TaskTransition(after, type, actor, before.status(), reason, target, due);
    }

    private static void requireStatus(Task task, TaskStatus expected) {
        if (task.status() != expected) {
            throw new TaskRuleViolation(Code.WRONG_STATUS,
                    "expected " + expected + " but task is " + task.status());
        }
    }

    private static void requireStatusIn(Task task, Set<TaskStatus> allowed) {
        if (!allowed.contains(task.status())) {
            throw new TaskRuleViolation(Code.WRONG_STATUS,
                    "expected one of " + allowed + " but task is " + task.status());
        }
    }

    private static void requireHolder(Task task, UUID actor) {
        if (!task.assigneeId().equals(actor)) {
            throw new TaskRuleViolation(Code.NOT_ALLOWED, "only the holder may do this");
        }
    }

    private static void requireAssigner(Task task, UUID actor) {
        if (!task.assignerId().equals(actor)) {
            throw new TaskRuleViolation(Code.NOT_ALLOWED, "only the assigner may do this");
        }
    }

    private static void requireClosureApprover(Task task, UUID actor) {
        if (task.closureApproverId() == null || !task.closureApproverId().equals(actor)) {
            throw new TaskRuleViolation(Code.NOT_ALLOWED, "only the closure approver may do this");
        }
    }

    private static void requireDue(LocalDate due, LocalDate today) {
        if (due == null) {
            throw new TaskRuleViolation(Code.DUE_DATE_REQUIRED, "a date is required");
        }
        if (due.isBefore(today)) {
            throw new TaskRuleViolation(Code.DUE_DATE_IN_PAST, "date " + due + " is before " + today);
        }
    }

    private static void requireReason(ReasonCode reason, ReasonCode.Use use) {
        if (reason == null) {
            throw new TaskRuleViolation(Code.REASON_REQUIRED, "a reason is required");
        }
        if (reason.use() != use) {
            throw new TaskRuleViolation(Code.REASON_NOT_APPLICABLE,
                    reason + " does not apply here (needs a " + use + " reason)");
        }
    }
}
