package com.example.siteops.conversation;

import com.example.siteops.channel.InboundMessage;
import com.example.siteops.service.Person;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Turns one message into what it changes and the messages to send: the answer
 * to the writer, and word to whoever else is affected.
 */
public interface ConversationHandler {

    /** A message from somebody in the directory. */
    List<Outgoing> handle(Person sender, InboundMessage message);

    /** Whether anything is done with what numbers outside the directory write. */
    default boolean acceptsStrangers() {
        return false;
    }

    /**
     * A message from a number outside the directory. Nothing in the result is
     * ever addressed to that number: only people in the directory are written to.
     *
     * @param phone the writer's number when the provider could tell it
     */
    default List<Outgoing> handleStranger(UUID orgId, InboundMessage message, Optional<String> phone) {
        return List.of();
    }
}
