package com.example.siteops.channel;

/** Where a received picture lives at the provider: the chat and the message it came in. */
public record PictureRef(String chatId, String providerMessageId) {
}
