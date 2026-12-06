package com.account0.gstpack;

import com.account0.common.ApiException;
import com.account0.common.AppClock;
import com.account0.common.AuditService;
import com.account0.common.Tenant;
import com.account0.common.Timestamps;
import com.account0.zer0.WebSessions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * C20 read-only CA share links: creation (token shown once, only its SHA-256 stored), listing with the access log,
 * revocation, token resolution for the public {@code /api/ca/**} API and its access log. Tokens are never logged or audited.
 */
@Service
public class ShareLinkService {
    public static final int DEFAULT_DAYS = 30, MAX_DAYS = 90, MAX_LABEL = 200, MAX_UA = 300, MAX_ACCESSES = 50;
    private static final java.security.SecureRandom RNG = new java.security.SecureRandom();

    private final JdbcTemplate jdbc;
    private final AppClock clock;
    private final AuditService audit;
    private final String publicUrl;

    public ShareLinkService(JdbcTemplate jdbc, AppClock clock, AuditService audit,
                            @Value("${account0.public-url:http://127.0.0.1:3710}") String publicUrl) {
        this.jdbc = jdbc; this.clock = clock; this.audit = audit;
        String u = publicUrl == null ? "" : publicUrl.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        this.publicUrl = u;
    }

    /** A resolved link row (any tenant). */
    public record Link(long id, long tenantId, String period, String label, String expiresAt, String revokedAt) {}

    public static String hash(String token) { return WebSessions.hash(token); }

    /** expiresInDays: absent → 30; an integer 1..90; anything else → 400. */
    static int days(Object v) {
        if (v == null) return DEFAULT_DAYS;
        long d;
        if (v instanceof Integer || v instanceof Long || v instanceof Short) d = ((Number) v).longValue();
        else if (v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue()) && !Double.isInfinite(n.doubleValue())) d = (long) n.doubleValue();
        else throw ApiException.bad("expiresInDays must be an integer from 1 to 90");
        if (d < 1 || d > MAX_DAYS) throw ApiException.bad("expiresInDays must be an integer from 1 to 90");
        return (int) d;
    }

    public Map<String, Object> create(String period, Object labelIn, Object expiresInDays, String actor) {
        PackIngestService.checkPeriod(period);
        int days = days(expiresInDays);
        if (labelIn != null && !(labelIn instanceof String)) throw ApiException.bad("label must be a string");
        String label = labelIn == null ? null : ((String) labelIn).trim();
        if (label != null && label.isEmpty()) label = null;
        if (label != null && label.length() > MAX_LABEL) throw ApiException.bad("label must be at most " + MAX_LABEL + " characters");

        byte[] b = new byte[32]; RNG.nextBytes(b);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        Instant now = clock.now();
        String createdAt = Timestamps.format(now), expiresAt = Timestamps.format(now.plus(Duration.ofDays(days)));
        String lbl = label;
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("INSERT INTO ca_share_link(tenant_id, period, token_hash, label, created_by, created_at, expires_at) VALUES (?,?,?,?,?,?,?)",
                    new String[]{"id"});
            ps.setLong(1, Tenant.current()); ps.setString(2, period); ps.setString(3, hash(token)); ps.setString(4, lbl); ps.setString(5, actor);
            ps.setString(6, createdAt); ps.setString(7, expiresAt); return ps; }, kh);
        long id = kh.getKey().longValue();
        audit.record(actor, "ca_share_link", id, "ca_link_create", null, null, period,
                "label=" + (lbl == null ? "" : lbl) + "; expires " + expiresAt);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id); m.put("label", lbl); m.put("url", publicUrl + "/ca/" + token); m.put("expiresAt", expiresAt); m.put("status", "ACTIVE");
        return m;
    }

    public List<Map<String, Object>> list(String period) {
        PackIngestService.checkPeriod(period);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ca_share_link WHERE tenant_id=? AND period=? ORDER BY id DESC", Tenant.current(), period);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) out.add(toJson(r));
        return out;
    }

    public Map<String, Object> revoke(long id, String actor) {
        List<Map<String, Object>> r = jdbc.queryForList("SELECT * FROM ca_share_link WHERE tenant_id=? AND id=?", Tenant.current(), id);
        if (r.isEmpty()) throw ApiException.notFound("share link " + id);
        if (r.get(0).get("revoked_at") == null) {
            String at = Timestamps.format(clock.now());
            jdbc.update("UPDATE ca_share_link SET revoked_at=? WHERE tenant_id=? AND id=? AND revoked_at IS NULL", at, Tenant.current(), id);
            audit.record(actor, "ca_share_link", id, "ca_link_revoke", "revoked_at", null, at, null);
        }
        return toJson(jdbc.queryForMap("SELECT * FROM ca_share_link WHERE tenant_id=? AND id=?", Tenant.current(), id));
    }

    String status(Object expiresAt, Object revokedAt) {
        if (revokedAt != null) return "REVOKED";
        return clock.now().isBefore(Instant.parse(expiresAt.toString())) ? "ACTIVE" : "EXPIRED";
    }

    private Map<String, Object> toJson(Map<String, Object> r) {
        long id = ((Number) r.get("id")).longValue();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id); m.put("label", r.get("label")); m.put("createdBy", r.get("created_by")); m.put("createdAt", r.get("created_at"));
        m.put("expiresAt", r.get("expires_at")); m.put("revokedAt", r.get("revoked_at"));
        m.put("status", status(r.get("expires_at"), r.get("revoked_at")));
        m.put("accessCount", jdbc.queryForObject("SELECT COUNT(*) FROM ca_share_access WHERE link_id=?", Long.class, id));
        List<Map<String, Object>> acc = new ArrayList<>();
        for (Map<String, Object> a : jdbc.queryForList("SELECT at, ip, user_agent, action FROM ca_share_access WHERE link_id=? ORDER BY id DESC LIMIT " + MAX_ACCESSES, id)) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("at", a.get("at")); x.put("ip", a.get("ip")); x.put("userAgent", a.get("user_agent")); x.put("action", a.get("action"));
            acc.add(x);
        }
        m.put("accesses", acc);
        return m;
    }

    // ---------------------------------------------------------------- public side

    /** The link row for a token (any tenant), or null when unknown. */
    public Link find(String token) {
        if (token == null || token.isEmpty() || token.length() > 128) return null;
        List<Map<String, Object>> r = jdbc.queryForList("SELECT id, tenant_id, period, label, expires_at, revoked_at FROM ca_share_link WHERE token_hash=?", hash(token));
        if (r.isEmpty()) return null;
        Map<String, Object> x = r.get(0);
        return new Link(((Number) x.get("id")).longValue(), ((Number) x.get("tenant_id")).longValue(), (String) x.get("period"), (String) x.get("label"),
                (String) x.get("expires_at"), (String) x.get("revoked_at"));
    }

    /** True when the link can be used now (not revoked, now &lt; expires_at). */
    public boolean usable(Link l) { return "ACTIVE".equals(status(l.expiresAt(), l.revokedAt())); }

    public void logAccess(long linkId, String ip, String userAgent, String action) {
        String ua = userAgent == null ? null : (userAgent.length() > MAX_UA ? userAgent.substring(0, MAX_UA) : userAgent);
        jdbc.update("INSERT INTO ca_share_access(link_id, at, ip, user_agent, action) VALUES (?,?,?,?,?)",
                linkId, Timestamps.format(clock.now()), ip, ua, action);
    }
}
