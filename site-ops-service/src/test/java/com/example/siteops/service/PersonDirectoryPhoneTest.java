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
            "+501 6223344,      5016223344",
            "00501 6223344,     5016223344",
            "(+501) 622-3344,   5016223344",
            "532 123 45 67,     905321234567",
    })
    void writtenFormsOfTheSameNumberNormalizeToOneValue(String typed, String expected) {
        assertThat(PersonDirectory.normalizePhone(typed)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\u00A0+501 6223344",      // no-break space in front hides the plus
            "(\u2003+501) 6223344",    // em space after the bracket
            "\uFF0B501 6223344",       // full-width plus
            "+501\u00A06223344",       // no-break space inside
            "501+6223344",             // plus in the middle
            "++501 6223344",
            "+0 532 123 45 67",        // no country code starts with zero
            "000 532 123 45 67",
            "00",
            "tel:+905321234567",
            "+44 (0) 20 7946 0958",    // which zero to drop depends on the country
            "0044 (0)20 7946 0958",
            "(0044) (0)20 7946 0958",  // the second bracket, not the first
            "(+44) (0) 20 7946 0958",
            "0 (532) (0) 123 45 67",
    })
    void anythingThatCouldHideHowTheNumberWasWrittenIsRefused(String raw) {
        assertThatThrownBy(() -> PersonDirectory.normalizePhone(raw))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @CsvSource({
            "+90 532 123 45 67,   905321234567",
            "0090 532 123 45 67,  905321234567",
            "90 532 123 45 67,    905321234567",
            "0 (532) 123-45-67,   905321234567",
            "0532.123.45.67,      905321234567",
            "(0532) 123 45 67,    905321234567",
            "(0090) 532 123 45 67, 905321234567",
    })
    void theSameTurkishNumberIsTheSameHoweverItIsWritten(String raw, String expected) {
        assertThat(PersonDirectory.normalizePhone(raw)).isEqualTo(expected);
    }

    @org.junit.jupiter.api.Test
    void aNumberWrittenAsInternationalIsNeverCompletedAsALocalOne() {
        // Same ten digits, two different people: one in country 501, one a
        // Turkish mobile typed without its zero.
        assertThat(PersonDirectory.normalizePhone("+501 6223344")).isEqualTo("5016223344");
        assertThat(PersonDirectory.normalizePhone("501 622 33 44")).isEqualTo("905016223344");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "123", "abc", "+90 532", "1234567890123456"})
    void somethingThatIsNotAFullNumberIsRefused(String typed) {
        assertThatThrownBy(() -> PersonDirectory.normalizePhone(typed))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
