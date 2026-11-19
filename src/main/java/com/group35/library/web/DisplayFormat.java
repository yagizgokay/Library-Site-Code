package com.group35.library.web;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Dates as members read them ("12 Dec 2026", F2-14), in the library's time zone. Templates call it as
 * {@code ${@fmt.date(x)}}; tests use the static methods to build the expected text.
 */
@Component("fmt")
public class DisplayFormat {
    public static final ZoneId LIBRARY_ZONE = ZoneId.of("Europe/Istanbul");
    private static final DateTimeFormatter DAY =
            DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH).withZone(LIBRARY_ZONE);
    private static final DateTimeFormatter DAY_TIME =
            DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH).withZone(LIBRARY_ZONE);

    public static String day(Instant instant) {
        return instant == null ? "" : DAY.format(instant);
    }

    public static String dayTime(Instant instant) {
        return instant == null ? "" : DAY_TIME.format(instant);
    }

    /** Instance forms for Thymeleaf bean references. */
    public String date(Instant instant) {
        return day(instant);
    }

    public String dateTime(Instant instant) {
        return dayTime(instant);
    }
}
