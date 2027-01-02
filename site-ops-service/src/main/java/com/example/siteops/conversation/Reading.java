package com.example.siteops.conversation;

/**
 * What a reader made of words that are no command. It changes nothing by
 * itself: a command is run or offered under the writer's own rights, a
 * question is only sent back to the writer.
 *
 * @param command the command line the words amount to, when {@code kind} is COMMAND
 * @param text    what to ask or tell the writer, when {@code kind} is ASK
 */
public record Reading(Kind kind, String command, String text) {

    public enum Kind { COMMAND, ASK, NONE }
}
