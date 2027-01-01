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
     * A picture that arrived in a message, asked for on demand.
     *
     * @return empty when the provider has no picture to give for that message
     *         (gone, not a picture, too large); a provider that cannot be
     *         reached is an error, not an empty answer
     */
    Optional<ReceivedPicture> fetchPicture(PictureRef picture);

    /**
     * Sends a picture with a line of text under it.
     *
     * @return the provider's id for the sent message, when it reports one
     */
    Optional<String> sendPicture(String chatId, ReceivedPicture picture, String caption);

    /**
     * The phone number behind a chat address, digits only with country code.
     * Empty when the provider does not know it.
     */
    Optional<String> phoneOf(String chatId);
}
