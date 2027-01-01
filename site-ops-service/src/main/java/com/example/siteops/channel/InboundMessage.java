package com.example.siteops.channel;

import java.util.UUID;

/** A received message waiting to be handled. */
public record InboundMessage(
        UUID id,
        String providerMessageId,
        String chatId,
        String body,
        String mediaUrl,
        String mediaMime,
        String replyToProviderId,
        boolean hasMedia,
        int attempts) {
}
