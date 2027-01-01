package com.example.siteops.conversation;

import com.example.siteops.channel.InboundMessage;
import com.example.siteops.service.Person;
import java.util.List;

/** Turns one message from a known person into the replies to send back. */
public interface ConversationHandler {

    List<String> handle(Person sender, InboundMessage message);
}
