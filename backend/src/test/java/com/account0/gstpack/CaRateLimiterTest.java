package com.account0.gstpack;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** C20 rate limiter memory bound: spoofed X-Forwarded-For keys cannot grow the window map past MAX_KEYS + the overflow bucket. */
class CaRateLimiterTest {

    @Test void manyDistinctIpsInOneMinuteStayBounded() {
        CaRateLimiter rl = new CaRateLimiter();
        long minute = 29_000_000L;
        int allowed = 0;
        for (int i = 0; i < 20_000; i++) if (rl.allow("10." + (i >> 16) + "." + ((i >> 8) & 255) + "." + (i & 255), minute)) allowed++;
        assertThat(rl.trackedKeys()).isLessThanOrEqualTo(CaRateLimiter.MAX_KEYS + 1);
        // the first MAX_KEYS clients get their own window; the other 10,000 share one overflow bucket limited to LIMIT
        assertThat(allowed).isEqualTo(CaRateLimiter.MAX_KEYS + CaRateLimiter.LIMIT);
        assertThat(rl.allow("192.0.2.1", minute)).isFalse();   // new client, overflow bucket spent
        assertThat(rl.allow("10.0.0.5", minute)).isTrue();     // a tracked client keeps its own budget
    }

    @Test void nextMinuteSweepsStaleWindowsAndPerIpLimitStillHolds() {
        CaRateLimiter rl = new CaRateLimiter();
        for (int i = 0; i < 12_000; i++) rl.allow("ip-" + i, 100);
        assertThat(rl.allow("fresh", 101)).isTrue();
        assertThat(rl.trackedKeys()).isEqualTo(1);
        for (int i = 1; i < CaRateLimiter.LIMIT; i++) assertThat(rl.allow("fresh", 101)).isTrue();
        assertThat(rl.allow("fresh", 101)).isFalse();
        assertThat(rl.allow(null, 101)).isTrue();
    }
}
