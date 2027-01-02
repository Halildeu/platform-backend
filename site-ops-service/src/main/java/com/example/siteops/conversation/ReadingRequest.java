package com.example.siteops.conversation;

import java.time.LocalDate;
import java.util.List;

/**
 * Everything a reader is given about one message: only what the writer could
 * see by asking the line themselves.
 *
 * @param situation what is waiting on the writer, as the line would list it
 * @param people    names in the directory
 * @param commands  the commands the writer can use, as the line explains them
 * @param recent    the last words exchanged with the writer, oldest first
 * @param message   the words to read
 */
public record ReadingRequest(String writer, boolean admin, LocalDate today, String situation,
        List<String> people, String commands, List<String> recent, String message) {
}
