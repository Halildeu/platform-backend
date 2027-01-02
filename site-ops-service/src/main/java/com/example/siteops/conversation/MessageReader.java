package com.example.siteops.conversation;

import java.util.Optional;

/** Makes sense of words that are no command. May take seconds and may fail. */
public interface MessageReader {

    /** @return empty when nothing came back; the line then answers as it would without a reader */
    Optional<Reading> read(ReadingRequest request);
}
