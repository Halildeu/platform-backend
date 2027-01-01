package com.example.siteops.domain;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Everything a person can do to a task. The actor is always explicit: the rules
 * decide from the task who is allowed, never from the channel the request came in on.
 */
public sealed interface TaskCommand {

    UUID actorId();

    /** Holder commits and names the date. */
    record Accept(UUID actorId, LocalDate dueDate) implements TaskCommand {}

    /** Holder declines before starting. */
    record Reject(UUID actorId, ReasonCode reason) implements TaskCommand {}

    /** Assigner (or the superior holding an escalated task) gives it to someone else. */
    record Reassign(UUID actorId, UUID newAssigneeId) implements TaskCommand {}

    /**
     * Holder cannot do it and hands it on: to their superior, or to the person
     * they ask for support. {@code managerId} is that receiver, resolved by the
     * caller from the directory; the rules only check it is a different person.
     */
    record Escalate(UUID actorId, ReasonCode reason, UUID managerId) implements TaskCommand {}

    /** Superior holding an escalated task does it themselves. */
    record TakeOver(UUID actorId, LocalDate dueDate) implements TaskCommand {}

    /** Superior gives the task back to the person who handed it up, with more time. */
    record ExtendDue(UUID actorId, LocalDate dueDate) implements TaskCommand {}

    /** Holder reports the work finished. {@code evidenceCount} is what they attached. */
    record ReportDone(UUID actorId, int evidenceCount) implements TaskCommand {}

    /** Reviewer is satisfied. */
    record ApproveReview(UUID actorId) implements TaskCommand {}

    /** Reviewer sends it back. */
    record ReturnForRework(UUID actorId, ReasonCode reason) implements TaskCommand {}

    record ApproveClosure(UUID actorId) implements TaskCommand {}

    record RejectClosure(UUID actorId, ReasonCode reason) implements TaskCommand {}

    /** Assigner withdraws the task. */
    record Cancel(UUID actorId, ReasonCode reason) implements TaskCommand {}
}
