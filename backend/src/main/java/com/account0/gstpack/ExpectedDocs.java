package com.account0.gstpack;

import com.account0.common.ApiException;
import com.account0.common.AppClock;
import com.account0.common.Tenant;
import com.account0.common.Timestamps;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.YearMonth;
import java.time.format.TextStyle;
import java.util.*;

/**
 * C21 (c) expected documents per tenant: built-in entries live in code (a {@code builtin} row in
 * gst_pack_expected_doc exists only once the tenant toggled it); custom entries are rows keyed {@code custom-<id>}.
 */
@Service
public class ExpectedDocs {
    public static final String GOOGLE_CLOUD = "google-cloud";
    static final String GOOGLE_CLOUD_TEXT = "Google Cloud tax invoice for {month} not found — download it from Cloud Console → Billing → Invoices"
            + " → 'All tax and statutory documents' (available by the 5th working day) and upload it here.";

    /** One expected document (built-in or custom). hintText may contain "{month}"; null = default text. */
    public record Entry(String key, String label, List<String> matchNames, String hintText, boolean builtin, boolean enabled) {
        public Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", key); m.put("label", label); m.put("matchNames", matchNames); m.put("hintText", hintText);
            m.put("builtin", builtin); m.put("enabled", enabled);
            return m;
        }

        /** The hint text for a month: hintText with {month} replaced, else "<label> for <Month YYYY> not found — upload it here." */
        public String textFor(YearMonth month) {
            String m = monthName(month);
            if (hintText == null || hintText.isBlank()) return label + " for " + m + " not found — upload it here.";
            return hintText.replace("{month}", m);
        }
    }

    static final List<Entry> BUILTINS = List.of(
            new Entry(GOOGLE_CLOUD, "Google Cloud tax invoice", List.of("Google Cloud India", "Google Cloud"), GOOGLE_CLOUD_TEXT, true, true));

    static final int MAX_LABEL = 200, MAX_NAMES = 20, MAX_NAME = 200, MAX_TEXT = 1000;

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final AppClock clock;

    public ExpectedDocs(JdbcTemplate jdbc, ObjectMapper om, AppClock clock) { this.jdbc = jdbc; this.om = om; this.clock = clock; }

    static String monthName(YearMonth m) { return m.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + m.getYear(); }

    /** All entries of the current tenant: built-ins first (with the tenant's override), then custom rows by id. One query. */
    public List<Entry> list() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT doc_key, label, match_names, hint_text, enabled, builtin FROM gst_pack_expected_doc WHERE tenant_id=? ORDER BY id", Tenant.current());
        Map<String, Boolean> overrides = new HashMap<>();
        List<Entry> custom = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String key = (String) r.get("doc_key");
            boolean enabled = Boolean.TRUE.equals(r.get("enabled"));
            if (builtin(key) != null) { overrides.put(key, enabled); continue; }
            custom.add(new Entry(key, (String) r.get("label"), names((String) r.get("match_names")), (String) r.get("hint_text"), false, enabled));
        }
        List<Entry> out = new ArrayList<>();
        for (Entry b : BUILTINS) out.add(new Entry(b.key(), b.label(), b.matchNames(), b.hintText(), true, overrides.getOrDefault(b.key(), true)));
        out.addAll(custom);
        return out;
    }

    /** Enabled entries only (what the EXPECTED_DOC rule checks). */
    public List<Entry> active() { return list().stream().filter(Entry::enabled).toList(); }

    public Entry create(Map<String, Object> body) {
        if (body == null) throw ApiException.bad("body {label, matchNames} required");
        String label = text(body.get("label"), "label", MAX_LABEL, true);
        Object raw = body.get("matchNames");
        if (!(raw instanceof List<?> l) || l.isEmpty()) throw ApiException.bad("matchNames must be a non-empty list of names");
        if (l.size() > MAX_NAMES) throw ApiException.bad("at most " + MAX_NAMES + " matchNames");
        List<String> names = new ArrayList<>();
        for (Object o : l) {
            if (!(o instanceof String s) || s.isBlank()) throw ApiException.bad("matchNames must be non-empty strings");
            String t = s.trim();
            if (t.length() > MAX_NAME) throw ApiException.bad("a match name is longer than " + MAX_NAME + " characters");
            if (GapHintService.normName(t).isEmpty()) throw ApiException.bad("match name '" + t + "' has no letters or digits");
            if (!names.contains(t)) names.add(t);
        }
        String hintText = body.get("hintText") == null ? null : text(body.get("hintText"), "hintText", MAX_TEXT, false);
        if (hintText != null && hintText.isBlank()) hintText = null;
        Long id = jdbc.queryForObject("SELECT nextval(pg_get_serial_sequence('gst_pack_expected_doc', 'id'))", Long.class);
        String key = "custom-" + id;
        jdbc.update("INSERT INTO gst_pack_expected_doc(id, tenant_id, doc_key, label, match_names, hint_text, enabled, builtin, created_at) VALUES (?,?,?,?,?,?,TRUE,FALSE,?)",
                id, Tenant.current(), key, label, json(names), hintText, Timestamps.format(clock.now()));
        return get(key);
    }

    public Entry setEnabled(String key, Map<String, Object> body) {
        Object e = body == null ? null : body.get("enabled");
        if (!(e instanceof Boolean enabled)) throw ApiException.bad("enabled must be true or false");
        Entry b = builtin(key);
        if (b != null) {
            jdbc.update("""
                    INSERT INTO gst_pack_expected_doc(tenant_id, doc_key, label, match_names, hint_text, enabled, builtin, created_at)
                    VALUES (?,?,?,?,NULL,?,TRUE,?)
                    ON CONFLICT (tenant_id, doc_key) DO UPDATE SET enabled = EXCLUDED.enabled""",
                    Tenant.current(), b.key(), b.label(), json(b.matchNames()), enabled, Timestamps.format(clock.now()));
        } else {
            int n = jdbc.update("UPDATE gst_pack_expected_doc SET enabled=? WHERE tenant_id=? AND doc_key=? AND builtin=FALSE", enabled, Tenant.current(), key);
            if (n == 0) throw ApiException.notFound("expected document '" + key + "'");
        }
        return get(key);
    }

    public void delete(String key) {
        if (builtin(key) != null) throw ApiException.bad("Built-in entries can be disabled, not deleted");
        int n = jdbc.update("DELETE FROM gst_pack_expected_doc WHERE tenant_id=? AND doc_key=? AND builtin=FALSE", Tenant.current(), key);
        if (n == 0) throw ApiException.notFound("expected document '" + key + "'");
    }

    Entry get(String key) {
        return list().stream().filter(x -> x.key().equals(key)).findFirst().orElseThrow(() -> ApiException.notFound("expected document '" + key + "'"));
    }

    static Entry builtin(String key) { return BUILTINS.stream().filter(b -> b.key().equals(key)).findFirst().orElse(null); }

    private static String text(Object o, String field, int max, boolean required) {
        if (!(o instanceof String s)) throw ApiException.bad(field + " must be a string");
        String t = s.trim();
        if (required && t.isEmpty()) throw ApiException.bad(field + " is required");
        if (t.length() > max) throw ApiException.bad(field + " is longer than " + max + " characters");
        return t;
    }

    private String json(List<String> names) {
        try { return om.writeValueAsString(names); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private List<String> names(String json) {
        if (json == null) return List.of();
        try { return om.readValue(json, new TypeReference<List<String>>() {}); } catch (Exception e) { return List.of(); }
    }
}
