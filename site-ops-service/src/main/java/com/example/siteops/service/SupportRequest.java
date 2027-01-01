package com.example.siteops.service;

import java.util.UUID;

/**
 * Something reported or asked for on the number, waiting for an admin to hand
 * it to somebody.
 *
 * @param requesterPersonId null when it came from a number outside the directory
 * @param requesterLabel    who asked, as shown to whoever handles it
 * @param taskId            the task it became, once handed to somebody
 */
public record SupportRequest(UUID id, UUID orgId, long refNo, UUID requesterPersonId, String requesterChatId,
        String requesterLabel, String body, Status status, UUID taskId) {

    public enum Status { OPEN, ASSIGNED, DISMISSED }
}
