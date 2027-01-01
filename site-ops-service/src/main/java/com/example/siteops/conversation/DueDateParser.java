package com.example.siteops.conversation;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a date the way it is typed on site: "yarın", "cuma", "3 gün",
 * "15.01", "15.01.2027". Anything else is not a date — it is never guessed.
 */
final class DueDateParser {

    private static final Pattern NUMERIC =
            Pattern.compile("^([0-9]{1,2})[./-]([0-9]{1,2})(?:[./-]([0-9]{2}|[0-9]{4}))?$");
    private static final Pattern COUNT = Pattern.compile("^([0-9]{1,3}) (gun|hafta)(?: sonra)?$");

    private static final Map<String, DayOfWeek> WEEKDAYS = Map.of(
            "pazartesi", DayOfWeek.MONDAY, "sali", DayOfWeek.TUESDAY, "carsamba", DayOfWeek.WEDNESDAY,
            "persembe", DayOfWeek.THURSDAY, "cuma", DayOfWeek.FRIDAY, "cumartesi", DayOfWeek.SATURDAY,
            "pazar", DayOfWeek.SUNDAY);

    private DueDateParser() {
    }

    static Optional<LocalDate> parse(String text, LocalDate today) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        Matcher numeric = NUMERIC.matcher(text.strip());
        if (numeric.matches()) {
            return numeric(numeric, today);
        }
        String words = CommandParser.fold(text);
        switch (words) {
            case "bugun":
                return Optional.of(today);
            case "yarin":
                return Optional.of(today.plusDays(1));
            default:
                break;
        }
        DayOfWeek weekday = WEEKDAYS.get(words);
        if (weekday != null) {
            // The name of today's weekday means a week from now, not today.
            return Optional.of(today.with(TemporalAdjusters.next(weekday)));
        }
        Matcher count = COUNT.matcher(words);
        if (count.matches()) {
            int n = Integer.parseInt(count.group(1));
            if (n < 1) {
                return Optional.empty();
            }
            return Optional.of(count.group(2).equals("gun") ? today.plusDays(n) : today.plusWeeks(n));
        }
        return Optional.empty();
    }

    private static Optional<LocalDate> numeric(Matcher m, LocalDate today) {
        int day = Integer.parseInt(m.group(1));
        int month = Integer.parseInt(m.group(2));
        try {
            if (m.group(3) != null) {
                int year = Integer.parseInt(m.group(3));
                return Optional.of(LocalDate.of(year < 100 ? 2000 + year : year, month, day));
            }
            // Without a year it is the next time that day comes: "15.01"
            // written in December is next January.
            LocalDate thisYear = LocalDate.of(today.getYear(), month, day);
            return Optional.of(thisYear.isBefore(today) ? LocalDate.of(today.getYear() + 1, month, day) : thisYear);
        } catch (DateTimeException e) {
            return Optional.empty();
        }
    }
}
