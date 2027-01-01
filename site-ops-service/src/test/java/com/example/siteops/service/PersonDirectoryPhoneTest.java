package com.example.siteops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PersonDirectoryPhoneTest {

    @ParameterizedTest
    @CsvSource({
            "+90 532 123 45 67, 905321234567",
            "0532 123 45 67,    905321234567",
            "5321234567,        905321234567",
            "905321234567,      905321234567",
            "0090 532 1234567,  905321234567",
            "(0532) 123-45-67,  905321234567",
            "+49 151 23456789,  4915123456789",
    })
    void writtenFormsOfTheSameNumberNormalizeToOneValue(String typed, String expected) {
        assertThat(PersonDirectory.normalizePhone(typed)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "123", "abc", "+90 532", "1234567890123456"})
    void somethingThatIsNotAFullNumberIsRefused(String typed) {
        assertThatThrownBy(() -> PersonDirectory.normalizePhone(typed))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
