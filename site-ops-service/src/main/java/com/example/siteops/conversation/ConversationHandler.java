package com.example.siteops.conversation;

import com.example.siteops.channel.InboundMessage;
import com.example.siteops.service.Person;
import java.util.List;

/**
 * Turns one message from a known person into what it changes and the messages
 * to send: the answer to the writer, and word to whoever else is affected.
 */
public interface ConversationHandler {

    List<Outgoing> handle(Person sender, InboundMessage message);
}
