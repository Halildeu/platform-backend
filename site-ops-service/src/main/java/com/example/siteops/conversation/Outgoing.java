package com.example.siteops.conversation;

import com.example.siteops.service.Person;
import java.util.UUID;

/**
 * One message to send as the result of handling an incoming one.
 *
 * @param to        who receives it; null means the person who wrote
 * @param taskId    the task it is about, so an answer to it needs no number
 * @param dedupeKey when set, at most one message with this key is ever sent;
 *                  otherwise the message is tied to the incoming one it answers
 */
public record Outgoing(Person to, String text, UUID taskId, String dedupeKey) {

    static Outgoing reply(String text) {
        return new Outgoing(null, text, null, null);
    }

    static Outgoing reply(String text, UUID taskId) {
        return new Outgoing(null, text, taskId, null);
    }

    static Outgoing to(Person person, String text, UUID taskId) {
        return new Outgoing(person, text, taskId, null);
    }
}
