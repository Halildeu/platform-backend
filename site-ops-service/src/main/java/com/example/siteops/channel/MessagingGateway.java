package com.example.siteops.channel;

import java.util.Optional;

/**
 * What the service needs from a messaging provider, and nothing else. The
 * WAHA adapter is the only implementation today; replacing the provider
 * means replacing that one class.
 */
public interface MessagingGateway {

    /**
     * Sends a text message.
     *
     * @param replyToMessageId provider id of the message this answers, or null
     * @return the provider's id for the sent message, when it reports one
     */
    Optional<String> sendText(String chatId, String text, String replyToMessageId);

    /**
     * The phone number behind a chat address, digits only with country code.
     * Empty when the provider does not know it.
     */
    Optional<String> phoneOf(String chatId);
}
