package com.example.siteops.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DueDateParserTest {

    /** A Friday. */
    private static final LocalDate TODAY = LocalDate.of(2027, 1, 1);

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "bugün        | 2027-01-01",
            "Yarın        | 2027-01-02",
            "YARIN        | 2027-01-02",
            "pazartesi    | 2027-01-04",
            "Çarşamba     | 2027-01-06",
            "cuma         | 2027-01-08",
            "3 gün        | 2027-01-04",
            "3 gün sonra  | 2027-01-04",
            "2 hafta      | 2027-01-15",
            "15.01        | 2027-01-15",
            "15/1         | 2027-01-15",
            "01.01        | 2027-01-01",
            "15.01.2028   | 2028-01-15",
            "15.01.28     | 2028-01-15",
            "31.12        | 2027-12-31",
            "29.02.2028   | 2028-02-29",
            "15.01.2020   | 2020-01-15",
    })
    void datesAsTheyAreTypedOnSite(String typed, LocalDate expected) {
        assertThat(DueDateParser.parse(typed, TODAY)).contains(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "31.12 | 2027-12-31",
            "30.12 | 2028-12-30",
            "15.01 | 2028-01-15",
    })
    void aDayWithoutAYearIsTheNextTimeThatDayComes(String typed, LocalDate expected) {
        assertThat(DueDateParser.parse(typed, LocalDate.of(2027, 12, 31))).contains(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "12", "haftaya", "yakında", "31.02", "29.02.2027", "00.01", "15.13",
            "0 gün", "yarın sabah", "15.01.2027 öğlen", "cuma günü", "3 ay"})
    void anythingElseIsNotADate(String typed) {
        assertThat(DueDateParser.parse(typed, TODAY)).isEmpty();
    }
}
