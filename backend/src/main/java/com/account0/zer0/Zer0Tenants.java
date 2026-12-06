package com.account0.zer0;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Zer0 tenant → account0 tenant (C18). Tenant 1 (the pre-P14 data) belongs to ACCOUNT0_ZER0_DEFAULT_TENANT; any other
 * account0 tenant is created only by the first sign-in of an account0 admin of that Zer0 tenant. MCP calls never create
 * tenants.
 */
@Service
public class Zer0Tenants {
    private static final Logger log = LoggerFactory.getLogger(Zer0Tenants.class);
    private final JdbcTemplate jdbc;
    private final Zer0Properties props;

    public Zer0Tenants(JdbcTemplate jdbc, Zer0Properties props) { this.jdbc = jdbc; this.props = props; }

    /** Zer0 mode: tenant 1 gets zer0_slug = ACCOUNT0_ZER0_DEFAULT_TENANT unless that slug (or tenant 1) is already mapped. */
    @EventListener(ApplicationReadyEvent.class)
    @Order(0)
    public void claimDefault() {
        if (!props.enabled()) return;
        claimDefaultIfFree();
    }

    synchronized void claimDefaultIfFree() {
        Integer taken = jdbc.queryForObject("SELECT COUNT(*) FROM tenant WHERE zer0_slug=?", Integer.class, props.defaultTenant());
        if (taken != null && taken > 0) return;
        int n = jdbc.update("UPDATE tenant SET zer0_slug=? WHERE id=1 AND zer0_slug IS NULL", props.defaultTenant());
        if (n > 0) log.info("zer0.tenant claim tenant=1 slug={}", props.defaultTenant());
    }

    /** The account0 tenant id of a Zer0 tenant slug, or null. */
    public Long find(String slug) {
        if (slug == null) return null;
        if (slug.equals(props.defaultTenant())) claimDefaultIfFree();
        List<Long> r = jdbc.queryForList("SELECT id FROM tenant WHERE zer0_slug=?", Long.class, slug);
        return r.isEmpty() ? null : r.get(0);
    }

    public String slug(long tenantId) {
        List<String> r = jdbc.queryForList("SELECT zer0_slug FROM tenant WHERE id=?", String.class, tenantId);
        return r.isEmpty() ? null : r.get(0);
    }

    /** Web sign-in: maps the tenant, creating it when the person is an account0 admin there. Refuses with a plain reason otherwise. */
    @Transactional
    public long forSignIn(String slug, String role) {
        Long id = find(slug);
        if (id != null) return id;
        if (!"admin".equals(role)) throw new Zer0Exception.InvalidToken(notSetUp(slug));
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(c -> { PreparedStatement ps = c.prepareStatement("INSERT INTO tenant(name, zer0_slug) VALUES (?,?)", Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, slug); ps.setString(2, slug); return ps; }, kh);
        long tid = kh.getKey().longValue();
        jdbc.update("INSERT INTO company_profile(tenant_id) VALUES (?)", tid);
        jdbc.update("INSERT INTO setting(tenant_id, key, value) VALUES (?, 'llm.monthly_cap_usd', '20.00')", tid);
        log.info("zer0.tenant create tenant={} slug={}", tid, slug);
        return tid;
    }

    /** MCP: an existing account0 tenant only. */
    public long forMcp(String slug) {
        Long id = find(slug);
        if (id == null) throw new Zer0Exception.InvalidToken(notSetUp(slug));
        return id;
    }

    static String notSetUp(String slug) { return "account0 is not set up for " + slug + " yet"; }

    /** Upserts the person (keyed on tenant + sub, never email); returns app_user.id. */
    @Transactional
    public long upsertUser(long tenantId, Zer0Tokens.Identity id) {
        String now = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        jdbc.update("""
                INSERT INTO app_user(tenant_id, zer0_sub, email, name, role, last_login_at) VALUES (?,?,?,?,?,?)
                ON CONFLICT(tenant_id, zer0_sub) DO UPDATE SET email=excluded.email, name=excluded.name, role=excluded.role, last_login_at=excluded.last_login_at""",
                tenantId, id.sub(), id.email(), id.name(), id.role(), now);
        return jdbc.queryForObject("SELECT id FROM app_user WHERE tenant_id=? AND zer0_sub=?", Long.class, tenantId, id.sub());
    }
}
