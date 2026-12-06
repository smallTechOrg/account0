package com.account0.common;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;

/**
 * P16: the application clock. now() is the system time shifted by ACCOUNT0_CLOCK_OFFSET_DAYS (test-only, default 0);
 * today()/currentMonth() are in ACCOUNT0_TIMEZONE (default Asia/Kolkata). A non-zero offset is refused at startup
 * when ACCOUNT0_PUBLIC_URL is https.
 */
@Component
public class AppClock {
    public static final String REFUSAL = "ACCOUNT0_CLOCK_OFFSET_DAYS is a test-only setting and is refused when ACCOUNT0_PUBLIC_URL is https";

    private final Clock base;
    private final int offsetDays;
    private final ZoneId zone;

    @Autowired
    public AppClock(@Value("${account0.clock-offset-days:0}") int offsetDays,
                    @Value("${account0.public-url:http://127.0.0.1:3710}") String publicUrl,
                    @Value("${account0.timezone:Asia/Kolkata}") String timezone) {
        this(Clock.systemUTC(), offsetDays, publicUrl, timezone);
    }

    /** For tests: a fixed/base clock. */
    public AppClock(Clock base, int offsetDays, String publicUrl, String timezone) {
        if (offsetDays != 0 && publicUrl != null && publicUrl.trim().toLowerCase(java.util.Locale.ROOT).startsWith("https")) {
            throw new IllegalStateException(REFUSAL);
        }
        this.base = base;
        this.offsetDays = offsetDays;
        this.zone = ZoneId.of(timezone == null || timezone.isBlank() ? "Asia/Kolkata" : timezone.trim());
    }

    public Instant now() { return base.instant().plus(Duration.ofDays(offsetDays)); }

    public LocalDate today() { return LocalDate.ofInstant(now(), zone); }

    public YearMonth currentMonth() { return YearMonth.from(today()); }

    public ZoneId zone() { return zone; }

    public int offsetDays() { return offsetDays; }
}
