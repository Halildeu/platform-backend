package com.example.siteops.channel;

import java.util.UUID;

/**
 * A message waiting to be sent.
 *
 * @param picture a received picture to show with it, or null for plain text
 */
public record OutboundMessage(UUID id, String chatId, String body, String replyToProviderId, int attempts,
        PictureRef picture) {
}
