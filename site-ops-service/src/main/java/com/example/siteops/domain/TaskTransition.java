package com.example.siteops.domain;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Result of applying a command: the task afterwards and the history row that
 * describes what happened.
 *
 * @param targetId the person the task moved to, when the command moved it
 */
public record TaskTransition(
        Task task,
        TaskEventType eventType,
        UUID actorId,
        TaskStatus fromStatus,
        ReasonCode reason,
        UUID targetId,
        LocalDate dueDate) {
}
