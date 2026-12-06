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

    public SystemController(JdbcTemplate jdbc, LlmProperties llm, SettingsService settings, AuditService audit) {
        this.jdbc = jdbc; this.llm = llm; this.settings = settings; this.audit = audit;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
        String schema = jdbc.queryForObject("SELECT CAST(MAX(CAST(version AS INTEGER)) AS TEXT) FROM flyway_schema_history WHERE success", String.class);
        m.put("status", one != null && one == 1 ? "UP" : "DOWN");
        m.put("db", dbKind());
        m.put("schemaVersion", schema);
        m.put("llmKeyConfigured", llm.isConfigured());
        m.put("llmProvider", "router0");
        return m;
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
