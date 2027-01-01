package com.example.siteops.channel;

import java.util.UUID;

/** A message waiting to be sent. */
public record OutboundMessage(UUID id, String chatId, String body, String replyToProviderId, int attempts) {
}
