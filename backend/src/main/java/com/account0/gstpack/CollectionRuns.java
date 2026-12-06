package com.account0.gstpack;

import com.account0.common.ApiException;
import com.account0.common.Tenant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * SQL for {@code gst_collection_run} (one row per "Collect month" run; its counters are what the UI polls and what
 * Slack reads). Every statement is scoped by {@link Tenant#current()} except the startup sweep.
 */
@Repository
public class CollectionRuns {
    private static final Logger log = LoggerFactory.getLogger(CollectionRuns.class);
    /** Counter columns → Run JSON names (P14 contract). */
    static final Map<String, String> COUNTERS = new LinkedHashMap<>();
    static {
        COUNTERS.put("mailboxes_total", "mailboxesTotal"); COUNTERS.put("mailboxes_searched", "mailboxesSearched");
        COUNTERS.put("emails_found", "emailsFound"); COUNTERS.put("docs_fetched", "docsFetched");
        COUNTERS.put("docs_skipped_known", "docsSkippedKnown"); COUNTERS.put("invoices_extracted", "invoicesExtracted");
        COUNTERS.put("skipped_non_invoice", "skippedNonInvoice"); COUNTERS.put("duplicates", "duplicates");
        COUNTERS.put("failed", "failed"); COUNTERS.put("not_fetched_limit", "notFetchedLimit");
        COUNTERS.put("docs_upgraded", "docsUpgraded");
    }

    private final JdbcTemplate jdbc;
    public CollectionRuns(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    static String now() { return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(); }

    public Long runningId(String period) {
        List<Long> r = jdbc.queryForList("SELECT id FROM gst_collection_run WHERE tenant_id=? AND period=? AND status='RUNNING' ORDER BY id DESC LIMIT 1",
                Long.class, Tenant.current(), period);
        return r.isEmpty() ? null : r.get(0);
    }

    public long insert(String period, String trigger, String sub) {
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("INSERT INTO gst_collection_run(tenant_id, period, trigger, started_by_sub, status, message, started_at) VALUES (?,?,?,?,'RUNNING',?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, Tenant.current()); ps.setString(2, period); ps.setString(3, trigger); ps.setString(4, sub);
            ps.setString(5, "Starting…"); ps.setString(6, now()); return ps; }, kh);
        return kh.getKey().longValue();
    }

    public void increment(long id, String column, int by) {
        if (!COUNTERS.containsKey(column)) throw new IllegalArgumentException(column);
        if (by == 0) return;
        jdbc.update("UPDATE gst_collection_run SET " + column + "=" + column + "+? WHERE tenant_id=? AND id=?", by, Tenant.current(), id);
    }

    public void set(long id, String column, long value) {
        if (!COUNTERS.containsKey(column)) throw new IllegalArgumentException(column);
        jdbc.update("UPDATE gst_collection_run SET " + column + "=? WHERE tenant_id=? AND id=?", value, Tenant.current(), id);
    }

    public void message(long id, String message) {
        jdbc.update("UPDATE gst_collection_run SET message=? WHERE tenant_id=? AND id=?", message, Tenant.current(), id);
    }

    /** Ends a RUNNING run (no-op when it already ended). */
    public void finish(long id, String status, String message) {
        jdbc.update("UPDATE gst_collection_run SET status=?, message=?, finished_at=? WHERE tenant_id=? AND id=? AND status='RUNNING'",
                status, message, now(), Tenant.current(), id);
    }

    public Map<String, Object> row(long id) {
        List<Map<String, Object>> r = jdbc.queryForList("SELECT * FROM gst_collection_run WHERE tenant_id=? AND id=?", Tenant.current(), id);
        return r.isEmpty() ? null : r.get(0);
    }

    /** Run JSON (P14 contract) or 404. */
    public Map<String, Object> json(long id) {
        Map<String, Object> r = row(id);
        if (r == null) throw ApiException.notFound("collection run " + id);
        return toJson(r);
    }

    /** The latest run of a month (Run JSON) or null. */
    public Map<String, Object> latest(String period) {
        List<Map<String, Object>> r = jdbc.queryForList("SELECT * FROM gst_collection_run WHERE tenant_id=? AND period=? ORDER BY id DESC LIMIT 1", Tenant.current(), period);
        return r.isEmpty() ? null : toJson(r.get(0));
    }

    static Map<String, Object> toJson(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id")); m.put("period", r.get("period")); m.put("trigger", r.get("trigger")); m.put("status", r.get("status"));
        for (var e : COUNTERS.entrySet()) m.put(e.getValue(), r.get(e.getKey()) instanceof Number n ? n.longValue() : 0L);
        m.put("message", r.get("message")); m.put("startedAt", r.get("started_at")); m.put("finishedAt", r.get("finished_at"));
        return m;
    }

    /** Only the counters, as {@code counters} in MCP results. */
    static Map<String, Object> counters(Map<String, Object> runJson) {
        Map<String, Object> c = new LinkedHashMap<>();
        for (String k : COUNTERS.values()) c.put(k, runJson.get(k));
        return c;
    }

    /** A RUNNING row left by a previous process cannot finish any more: INTERRUPTED (all tenants; a re-run continues). */
    @EventListener(ApplicationReadyEvent.class)
    public void interruptStale() {
        int n = jdbc.update("UPDATE gst_collection_run SET status='INTERRUPTED', message='account0 restarted during the collection — click Collect month again (already collected emails are not fetched again)', finished_at=? WHERE status='RUNNING'", now());
        if (n > 0) log.info("gstpack.collect stale-runs interrupted={}", n);
    }
}
