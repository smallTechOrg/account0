package com.account0.common;

import org.junit.jupiter.api.Test;

import java.time.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppClockTest {
    private static final Instant T = Instant.parse("2026-11-30T20:00:00Z"); // 2026-12-01 01:30 IST

    @Test void noOffsetIsSystemTime() {
        AppClock c = new AppClock(Clock.fixed(T, ZoneOffset.UTC), 0, "http://127.0.0.1:3710", "Asia/Kolkata");
        assertThat(c.now()).isEqualTo(T);
    }

    @Test void offsetShiftsNowByDays() {
        AppClock c = new AppClock(Clock.fixed(T, ZoneOffset.UTC), 3, "http://127.0.0.1:3710", "Asia/Kolkata");
        assertThat(c.now()).isEqualTo(T.plus(Duration.ofDays(3)));
        assertThat(c.today()).isEqualTo(LocalDate.of(2026, 12, 4));
        AppClock back = new AppClock(Clock.fixed(T, ZoneOffset.UTC), -40, "http://127.0.0.1:3710", "Asia/Kolkata");
        assertThat(back.currentMonth()).isEqualTo(YearMonth.of(2026, 10));
    }

    @Test void currentMonthUsesKolkataNotUtc() {
        AppClock c = new AppClock(Clock.fixed(T, ZoneOffset.UTC), 0, "http://127.0.0.1:3710", "Asia/Kolkata");
        assertThat(c.today()).isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(c.currentMonth()).isEqualTo(YearMonth.of(2026, 12));
        AppClock blankTz = new AppClock(Clock.fixed(T, ZoneOffset.UTC), 0, "http://127.0.0.1:3710", "");
        assertThat(blankTz.currentMonth()).isEqualTo(YearMonth.of(2026, 12));
    }

    @Test void nonZeroOffsetRefusedWithHttpsPublicUrl() {
        assertThatThrownBy(() -> new AppClock(5, "https://account0.example.com", "Asia/Kolkata"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("ACCOUNT0_CLOCK_OFFSET_DAYS is a test-only setting and is refused when ACCOUNT0_PUBLIC_URL is https");
    }

    @Test void zeroOffsetAllowedWithHttps() {
        AppClock c = new AppClock(0, "https://account0.example.com", "Asia/Kolkata");
        assertThat(Duration.between(c.now(), Instant.now()).abs()).isLessThan(Duration.ofMinutes(1));
    }
}
