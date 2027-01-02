package com.example.siteops.conversation;

import com.example.siteops.channel.PictureRef;
import com.example.siteops.service.Person;
import java.util.UUID;

/**
 * One message to send as the result of handling an incoming one.
 *
 * @param to          who receives it; null means the person who wrote
 * @param taskId      the task it is about, so an answer to it needs no number
 * @param dedupeKey   when set, at most one message with this key is ever sent;
 *                    otherwise the message is tied to the incoming one it answers
 * @param picture     a received picture to show, with the text as the line under
 *                    it; null for plain text
 * @param replyPrefix the start of the command a reply to this message completes,
 *                    so the person answers with only what is missing; null when
 *                    the message asks for nothing
 * @param chat        the chat to write to when the receiver is nobody in the
 *                    directory: the number a request came from. Null otherwise;
 *                    when set, {@code to} is null and does not mean the writer
 */
public record Outgoing(Person to, String text, UUID taskId, String dedupeKey, PictureRef picture,
        String replyPrefix, String chat) {

    public Outgoing(Person to, String text, UUID taskId, String dedupeKey, PictureRef picture,
            String replyPrefix) {
        this(to, text, taskId, dedupeKey, picture, replyPrefix, null);
    }

    public Outgoing(Person to, String text, UUID taskId, String dedupeKey) {
        this(to, text, taskId, dedupeKey, null, null, null);
    }

    /** Word to a number outside the directory. */
    static Outgoing toChat(String chat, String text) {
        return new Outgoing(null, text, null, null, null, null, chat);
    }

    static Outgoing reply(String text) {
        return new Outgoing(null, text, null, null);
    }

    static Outgoing reply(String text, UUID taskId) {
        return new Outgoing(null, text, taskId, null);
    }

    static Outgoing to(Person person, String text, UUID taskId) {
        return new Outgoing(person, text, taskId, null);
    }

    static Outgoing picture(Person person, String caption, UUID taskId, PictureRef picture) {
        return new Outgoing(person, caption, taskId, null, picture, null);
    }

    /** Something offered or asked: a reply to it is read as the rest of {@code replyPrefix}. */
    static Outgoing ask(String text, String replyPrefix) {
        return new Outgoing(null, text, null, null, null, replyPrefix);
    }
}
