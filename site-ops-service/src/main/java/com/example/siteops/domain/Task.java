package com.example.siteops.domain;

import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * A task as the rules see it. Immutable; every change goes through
 * {@link TaskStateMachine} and yields a new instance.
 *
 * @param assignerId        who assigned it; also reviews the completion report
 * @param assigneeId        who holds it now
 * @param closureApproverId optional second sign-off after review
 * @param escalatedFromId   while a superior holds an escalated task, the person
 *                          who first handed it up
 */
public record Task(
        UUID id,
        UUID orgId,
        long refNo,
        TaskKind kind,
        String title,
        TaskStatus status,
        UUID assignerId,
        UUID assigneeId,
        UUID closureApproverId,
        UUID escalatedFromId,
        LocalDate dueDate,
        long version) {

    public Task {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(orgId, "orgId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(assignerId, "assignerId");
        Objects.requireNonNull(assigneeId, "assigneeId");
    }

    Task moved(TaskStatus newStatus, UUID newAssignee, UUID newEscalatedFrom, LocalDate newDue) {
        return new Task(id, orgId, refNo, kind, title, newStatus, assignerId, newAssignee,
                closureApproverId, newEscalatedFrom, newDue, version);
    }
}
