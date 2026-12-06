package com.account0.zer0;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * account0's own web sessions (cookie {@value #COOKIE}): 32 random bytes base64url in the cookie, only its SHA-256 (hex)
 * in {@code web_session.id_hash}. 8 h idle, 12 h absolute.
 */
@Service
public class WebSessions {
    public static final String COOKIE = "account0_session";
    public static final Duration IDLE = Duration.ofHours(8), ABSOLUTE = Duration.ofHours(12);
    static final Duration TOUCH_EVERY = Duration.ofSeconds(60);
    private static final SecureRandom RNG = new SecureRandom();

    private final JdbcTemplate jdbc;
    public WebSessions(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** A signed-in request: who, which tenant, which role. {@code hash} identifies the web_session row. */
    public record Session(String hash, long tenantId, String tenantSlug, long userId, String sub, String email, String name, String role) {}

    public static final String REQUEST_ATTR = "account0.session";

    /** Creates a session and returns the cookie value. */
    public String create(long tenantId, long userId, String role) {
        byte[] b = new byte[32]; RNG.nextBytes(b);
        String value = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("INSERT INTO web_session(id_hash, tenant_id, user_id, role, created_at, last_seen_at, expires_at) VALUES (?,?,?,?,?,?,?)",
                hash(value), tenantId, userId, role, now.toString(), now.toString(), now.plus(ABSOLUTE).toString());
        return value;
    }

    /** The live session for a cookie value (touching last_seen_at), or null. Expired rows are deleted. */
    public Session find(String cookieValue) {
        if (cookieValue == null || cookieValue.isBlank() || cookieValue.length() > 200) return null;
        String h = hash(cookieValue);
        List<Map<String, Object>> r = jdbc.queryForList("""
                SELECT s.id_hash, s.tenant_id, s.user_id, s.role, s.last_seen_at, s.expires_at, u.zer0_sub, u.email, u.name, t.zer0_slug
                FROM web_session s JOIN app_user u ON u.id=s.user_id JOIN tenant t ON t.id=s.tenant_id WHERE s.id_hash=?""", h);
        if (r.isEmpty()) return null;
        Map<String, Object> s = r.get(0);
        Instant now = Instant.now();
        Instant last = Instant.parse(s.get("last_seen_at").toString()), exp = Instant.parse(s.get("expires_at").toString());
        if (!now.isBefore(exp) || !now.isBefore(last.plus(IDLE))) { delete(h); return null; }
        if (now.isAfter(last.plus(TOUCH_EVERY)))
            jdbc.update("UPDATE web_session SET last_seen_at=? WHERE id_hash=?", now.truncatedTo(ChronoUnit.SECONDS).toString(), h);
        return new Session(h, ((Number) s.get("tenant_id")).longValue(), (String) s.get("zer0_slug"), ((Number) s.get("user_id")).longValue(),
                (String) s.get("zer0_sub"), (String) s.get("email"), (String) s.get("name"), (String) s.get("role"));
    }

    public void delete(String hash) { jdbc.update("DELETE FROM web_session WHERE id_hash=?", hash); }

    public static String hash(String v) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(v.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Set-Cookie header value for the session cookie (HttpOnly, SameSite=Lax, Secure only on https). maxAge 0 clears it. */
    public static String cookie(String name, String value, String path, long maxAgeSeconds, boolean secure) {
        return name + "=" + value + "; Path=" + path + "; Max-Age=" + maxAgeSeconds + "; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : "");
    }

    public static String cookieValue(jakarta.servlet.http.HttpServletRequest req, String name) {
        if (req.getCookies() == null) return null;
        for (jakarta.servlet.http.Cookie c : req.getCookies()) if (name.equals(c.getName())) return c.getValue();
        return null;
    }
}
