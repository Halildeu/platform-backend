package com.example.siteops.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OpenTasksConversationFoldTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "işlerim          | islerim",
            "İşlerim          | islerim",
            "İŞLERİM          | islerim",
            "ISLERIM          | islerim",
            "islerim?         | islerim",
            "  Bekleyen   İşlerim! | bekleyen islerim",
            "AÇIK İŞLERİM     | acik islerim",
    })
    void waysOfTypingTheSameWordsBecomeOneValue(String typed, String expected) {
        assertThat(OpenTasksConversation.fold(typed)).isEqualTo(expected);
    }
}
