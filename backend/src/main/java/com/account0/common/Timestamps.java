package com.account0.common;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Text timestamps as stored in every *_at column: UTC, whole seconds, e.g. {@code 2026-12-06T10:15:30Z}. */
public final class Timestamps {
    private Timestamps() {}

    public static String now() { return format(Instant.now()); }

    public static String format(Instant t) { return t.truncatedTo(ChronoUnit.SECONDS).toString(); }
}
