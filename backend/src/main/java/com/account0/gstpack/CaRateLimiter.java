package com.account0.gstpack;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * C20 public CA API guard on {@code /api/ca/**}: sets Cache-Control: no-store, Referrer-Policy: no-referrer and
 * X-Robots-Tag: noindex on every response (errors included) and limits each client IP (first X-Forwarded-For hop,
 * else the connection address) to {@value #LIMIT} requests per minute (fixed window, in memory) → 429.
 * Runs before {@code zer0.SessionFilter}.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 40)
public class CaRateLimiter extends OncePerRequestFilter {
    public static final int LIMIT = 60;
    /** Distinct client keys tracked per minute; past this, new clients share one {@link #OVERFLOW} bucket (also limited). */
    static final int MAX_KEYS = 10_000;
    static final String OVERFLOW = "\u0000overflow";

    private record Window(long minute, int count) {}
    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong lastSweptMinute = new AtomicLong(Long.MIN_VALUE);

    public static boolean isCaPath(String path) { return path.equals("/api/ca") || path.startsWith("/api/ca/"); }

    /** First comma-separated X-Forwarded-For entry (trimmed) when present, else the connection address. */
    public static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null) {
            String first = xff.split(",", 2)[0].trim();
            if (!first.isEmpty()) return first.length() > 100 ? first.substring(0, 100) : first;
        }
        return req.getRemoteAddr();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        return !isCaPath(req.getRequestURI().substring(req.getContextPath().length()));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        res.setHeader("Cache-Control", "no-store");
        res.setHeader("Referrer-Policy", "no-referrer");
        res.setHeader("X-Robots-Tag", "noindex");
        if (!allow(clientIp(req), System.currentTimeMillis() / 60_000L)) {
            res.setStatus(429);
            res.setContentType("application/json");
            res.setCharacterEncoding("UTF-8");
            res.getOutputStream().write("{\"error\":\"Too many requests\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        chain.doFilter(req, res);
    }

    /** Counts one request for this IP in this minute; false once the minute's budget is spent. */
    boolean allow(String ip, long minute) {
        // drop stale-minute windows at most once per minute (the first request of a new minute does it)
        long swept = lastSweptMinute.get();
        if (swept != minute && lastSweptMinute.compareAndSet(swept, minute)) windows.entrySet().removeIf(e -> e.getValue().minute() != minute);
        String key = ip == null ? "?" : ip;
        // a full map never grows: unseen clients (e.g. spoofed X-Forwarded-For values) share one limited overflow bucket
        if (windows.size() >= MAX_KEYS && !windows.containsKey(key)) key = OVERFLOW;
        Window w = windows.compute(key, (k, old) -> old == null || old.minute() != minute ? new Window(minute, 1) : new Window(minute, old.count() + 1));
        return w.count() <= LIMIT;
    }

    /** Number of tracked client keys (tests). */
    int trackedKeys() { return windows.size(); }
}
