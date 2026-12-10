package com.account0.common;

import com.account0.llm.LlmProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
public class SystemController {
    private final JdbcTemplate jdbc;
    private final LlmProperties llm;
    private final SettingsService settings;
    private final AuditService audit;

    private final String version;

    public SystemController(JdbcTemplate jdbc, LlmProperties llm, SettingsService settings, AuditService audit,
                            @org.springframework.beans.factory.annotation.Value("${account0.version:dev}") String version) {
        this.jdbc = jdbc; this.llm = llm; this.settings = settings; this.audit = audit;
        this.version = version == null || version.isBlank() ? "dev" : version.trim();
    }

    /**
     * smallTech agent standard § Health: public, cheap. {@code {"status":"ok","version":"<short sha>"}} plus a few
     * presence-only fields; 503 {@code {"status":"error"}} when the database does not answer. {@code version} =
     * {@code ACCOUNT0_VERSION} (set by deploy/deploy.sh), "dev" when unset.
     */
    @GetMapping("/health")
    public org.springframework.http.ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
            if (one == null || one != 1) throw new IllegalStateException("SELECT 1 answered " + one);
            String schema = jdbc.queryForObject("SELECT CAST(MAX(CAST(version AS INTEGER)) AS TEXT) FROM flyway_schema_history WHERE success", String.class);
            m.put("status", "ok");
            m.put("version", version);
            m.put("db", dbKind());
            m.put("schemaVersion", schema);
            m.put("llmKeyConfigured", llm.isConfigured());
            m.put("llmProvider", "router0");
            return org.springframework.http.ResponseEntity.ok(m);
        } catch (RuntimeException e) {
            m.put("status", "error");
            m.put("version", version);
            return org.springframework.http.ResponseEntity.status(503).body(m);
        }
    }

    private volatile String dbKind;

    /** "postgres" on PostgreSQL (from the JDBC metadata product name, lowercased); other engines report their own name. */
    private String dbKind() {
        if (dbKind == null) {
            String product = jdbc.execute((java.sql.Connection c) -> c.getMetaData().getDatabaseProductName());
            String p = product == null ? "unknown" : product.toLowerCase(java.util.Locale.ROOT);
            dbKind = p.startsWith("postgres") ? "postgres" : p;
        }
        return dbKind;
    }

    @GetMapping("/api/settings")
    public Map<String, String> settings() { return settings.all(); }

    @PutMapping("/api/settings/{key}")
    public Map<String, String> put(@PathVariable String key, @RequestBody Map<String, String> body) {
        if (!key.matches("[a-z0-9_.]+")) throw ApiException.bad("bad key");
        settings.set(key, body.get("value"));
        return settings.all();
    }

    @GetMapping("/api/audit")
    public List<Map<String, Object>> audit(@RequestParam(required = false) String entity, @RequestParam(required = false) String entityId,
                                           @RequestParam(defaultValue = "200") int limit) {
        return audit.list(entity, entityId, Math.min(limit, 1000));
    }
}
