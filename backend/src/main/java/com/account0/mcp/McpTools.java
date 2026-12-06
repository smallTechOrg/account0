package com.account0.mcp;

import com.account0.common.ApiException;
import com.account0.common.Tenant;
import com.account0.gstpack.CollectionService;
import com.account0.gstpack.PackViewService;
import com.account0.zer0.TokenExchangeClient;
import com.account0.zer0.Zer0Exception;
import com.account0.zer0.Zer0Properties;
import com.account0.zer0.Zer0Tenants;
import com.account0.zer0.Zer0Tokens;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.*;
import java.time.format.TextStyle;
import java.util.*;

/**
 * MCP tools (architecture.md › Zer0 integration › MCP): {@code month_summary} (viewer, read-only) and
 * {@code collect_month} (editor). Every call verifies {@code X-Zer0-Identity} (contract A, aud = account0) and maps its
 * tenant to an EXISTING account0 tenant. Refusals are {@code isError} results with a plain reason. Tokens are never
 * logged; logs carry sub, tenant, tool and decision.
 */
@Component
public class McpTools {
    private static final Logger log = LoggerFactory.getLogger(McpTools.class);
    static final int DEFAULT_WAIT = 45, MAX_WAIT = 60;

    private final ObjectMapper om;
    private final Zer0Properties props;
    private final Zer0Tokens tokens;
    private final Zer0Tenants tenants;
    private final TokenExchangeClient exchange;
    private final CollectionService collection;
    private final PackViewService view;
    private final ZoneId zone;

    public McpTools(ObjectMapper om, Zer0Properties props, Zer0Tokens tokens, Zer0Tenants tenants, TokenExchangeClient exchange,
                    CollectionService collection, PackViewService view, @Value("${account0.timezone:Asia/Kolkata}") String tz) {
        this.om = om; this.props = props; this.tokens = tokens; this.tenants = tenants; this.exchange = exchange;
        this.collection = collection; this.view = view; this.zone = ZoneId.of(tz);
    }

    public ArrayNode list() {
        ArrayNode a = om.createArrayNode();
        ObjectNode ms = a.addObject();
        ms.put("name", "month_summary");
        ms.put("title", "GST month summary");
        ms.put("description", "A month's GST invoice pack in account0: In (purchases) and Out (sales) counts and totals in INR, GST paid vs collected (indicative), rows needing a direction, skipped documents, rows missing an INR value, and the latest Gmail collection. Figures are computed by account0.");
        ObjectNode s1 = ms.putObject("inputSchema"); s1.put("type", "object");
        s1.putObject("properties").putObject("month").put("type", "string").put("description", "YYYY-MM, a month name (\"November\") or \"last month\"");
        s1.putArray("required").add("month");
        ms.putObject("annotations").put("readOnlyHint", true).put("title", "GST month summary");

        ObjectNode cm = a.addObject();
        cm.put("name", "collect_month");
        cm.put("title", "Collect a month's invoices from Gmail");
        cm.put("description", "Searches the person's Gmail mailboxes connected in inbox0 for the month's invoices (received bills and sent sales invoices), fetches the invoice documents and files them into account0's GST month pack. Already collected emails are not fetched again. Returns progress counters.");
        ObjectNode s2 = cm.putObject("inputSchema"); s2.put("type", "object");
        ObjectNode p2 = s2.putObject("properties");
        p2.putObject("month").put("type", "string").put("description", "YYYY-MM, a month name (\"November\") or \"last month\"");
        p2.putObject("wait_seconds").put("type", "integer").put("minimum", 0).put("maximum", MAX_WAIT).put("description", "How long to wait for the run to finish (default 45)");
        p2.putObject("asker_slack_id").put("type", "string").put("description", "Injected by Zer0: the Slack user who asked");
        s2.putArray("required").add("month");
        cm.putObject("annotations").put("readOnlyHint", false).put("destructiveHint", false).put("idempotentHint", true).put("title", "Collect invoices from Gmail");
        return a;
    }

    public ObjectNode call(String tool, JsonNode args, String identityHeader) {
        if (!List.of("month_summary", "collect_month").contains(tool)) return error("Unknown tool " + tool);
        Zer0Tokens.Identity id;
        long tenantId;
        try {
            if (identityHeader == null || identityHeader.isBlank()) throw new Zer0Exception.InvalidToken("Missing X-Zer0-Identity — account0 needs to know who is asking");
            id = tokens.verify(identityHeader, Zer0Tokens.Kind.IDENTITY, null);
            tenantId = tenants.forMcp(id.tenant());
        } catch (Zer0Exception e) {
            log.info("mcp.call tool={} decision=refused reason={}", tool, e.reason());
            return error(e.reason());
        }
        String needed = tool.equals("month_summary") ? "viewer" : "editor";
        if (!Zer0Tokens.atLeast(id.role(), needed)) {
            log.info("mcp.call sub={} tenant={} tool={} decision=forbidden role={}", id.sub(), id.tenant(), tool, id.role());
            return error(id.role() == null ? "You don't have access to account0 in " + id.tenant() + ". Ask a Zer0 admin."
                    : "You need the " + needed + " role in account0 for " + tool + " (you are " + id.role() + "). Ask a Zer0 admin.");
        }
        String period;
        try { period = resolveMonth(args.path("month").asText(null), LocalDate.now(zone)); }
        catch (IllegalArgumentException e) { return error(e.getMessage()); }
        final Zer0Tokens.Identity who = id;
        try {
            ObjectNode r = Tenant.callAs(tenantId, () -> tool.equals("month_summary") ? monthSummary(period) : collectMonth(who, identityHeader, period, args));
            log.info("mcp.call sub={} tenant={} tool={} period={} decision={}", id.sub(), id.tenant(), tool, period, r.path("isError").asBoolean() ? "error" : "ok");
            return r;
        } catch (ApiException e) {
            return error(e.getReason());
        } catch (Exception e) {
            log.error("mcp.call tool={} failed", tool, e);
            return error("account0 could not run " + tool + ": " + e.getMessage());
        }
    }

    ObjectNode monthSummary(String period) {
        Map<String, Object> v = view.month(period);
        @SuppressWarnings("unchecked") Map<String, Object> totals = (Map<String, Object>) v.get("totals");
        @SuppressWarnings("unchecked") Map<String, Object> gs = (Map<String, Object>) v.get("gstSummary");
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("period", period);
        s.put("in", Map.of("count", included(v, "in"), "totals", totals.get("in")));
        s.put("out", Map.of("count", included(v, "out"), "totals", totals.get("out")));
        s.put("gstSummary", gs);
        s.put("needsDirection", included(v, "needsDirection"));
        s.put("skipped", ((List<?>) v.get("skipped")).size());
        s.put("processing", ((List<?>) v.get("processing")).size());
        s.put("failed", ((List<?>) v.get("failed")).size());
        @SuppressWarnings("unchecked") Map<String, Object> mi = (Map<String, Object>) gs.get("missingInr");
        s.put("missingInr", mi.get("count"));
        @SuppressWarnings("unchecked") Map<String, Object> lc = (Map<String, Object>) v.get("latestCollection");
        if (lc == null) s.put("latestCollection", null);
        else {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("runId", lc.get("id")); c.put("status", lc.get("status")); c.put("counters", counters(lc)); c.put("message", lc.get("message")); c.put("startedAt", lc.get("startedAt"));
            s.put("latestCollection", c);
        }
        s.put("url", monthUrl(period));
        String text = String.format("%s: In %d invoices (₹%s), Out %d invoices (₹%s); GST paid ₹%s, collected ₹%s (indicative). %s",
                period, included(v, "in"), rupees(((Map<?, ?>) totals.get("in")).get("totalPaise")), included(v, "out"), rupees(((Map<?, ?>) totals.get("out")).get("totalPaise")),
                rupees(gs.get("paidPaise")), rupees(gs.get("collectedPaise")), monthUrl(period));
        return ok(s, text);
    }

    ObjectNode collectMonth(Zer0Tokens.Identity id, String identityJwt, String period, JsonNode args) throws Exception {
        if (!collection.configured()) return error(CollectionService.NOT_CONFIGURED);
        int wait = args.has("wait_seconds") && args.get("wait_seconds").canConvertToInt() ? args.get("wait_seconds").asInt() : DEFAULT_WAIT;
        wait = Math.max(0, Math.min(MAX_WAIT, wait));
        TokenExchangeClient.Issued delegation;
        try { delegation = exchange.delegationFromJwt(identityJwt); }   // v1.1 C.1: identity → 30-minute delegation
        catch (Zer0Exception e) {
            log.info("mcp.call sub={} tenant={} tool=collect_month decision=exchange-refused reason={}", id.sub(), id.tenant(), e.reason());
            return error(e.reason());
        }
        long runId = collection.start(period, "MCP", id.sub(), delegation);
        Map<String, Object> run = collection.await(runId, java.time.Duration.ofSeconds(wait));
        String status = (String) run.get("status");
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("runId", runId); s.put("status", status); s.put("counters", counters(run));
        String message = (String) run.get("message");
        if ("RUNNING".equals(status))
            message = "Still running — " + run.get("invoicesExtracted") + " invoices so far; see " + monthUrl(period);
        s.put("message", message);
        s.put("url", monthUrl(period));
        if ("FAILED".equals(status)) { ObjectNode e = error(message); e.set("structuredContent", om.valueToTree(s)); return e; }
        return ok(s, message + (message.contains(monthUrl(period)) ? "" : " " + monthUrl(period)));
    }

    static Map<String, Object> counters(Map<String, Object> run) {
        Map<String, Object> c = new LinkedHashMap<>();
        for (String k : List.of("mailboxesTotal", "mailboxesSearched", "emailsFound", "docsFetched", "docsSkippedKnown", "invoicesExtracted",
                "skippedNonInvoice", "duplicates", "failed", "notFetchedLimit")) c.put(k, run.get(k));
        return c;
    }

    String monthUrl(String period) { return props.publicUrl() + "/gst-pack?period=" + period; }

    /** Rows of a list that are INCLUDED (excluded rows are listed but do not count). */
    static int included(Map<String, Object> v, String key) {
        int n = 0;
        for (Object o : (List<?>) v.get(key)) if (o instanceof Map<?, ?> m && "INCLUDED".equals(m.get("status"))) n++;
        return n;
    }

    static String rupees(Object paise) {
        long p = paise instanceof Number n ? n.longValue() : 0;
        return String.format(Locale.ROOT, "%,.2f", p / 100.0);
    }

    /**
     * {@code YYYY-MM}, a month name ("November", "Nov", "November 2026") or "last month" / "this month", resolved in
     * Asia/Kolkata (ACCOUNT0_TIMEZONE). A bare month name means its latest occurrence that is not in the future.
     */
    static String resolveMonth(String raw, LocalDate today) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("month is required (YYYY-MM, a month name or \"last month\")");
        String m = raw.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (m.matches("\\d{4}-(0[1-9]|1[0-2])")) return m;
        YearMonth now = YearMonth.from(today);
        if (m.equals("last month") || m.equals("previous month")) return now.minusMonths(1).toString();
        if (m.equals("this month") || m.equals("current month")) return now.toString();
        String[] parts = m.replace(",", " ").trim().split(" ");
        Month month = null;
        for (Month x : Month.values()) {
            String full = x.getDisplayName(TextStyle.FULL, Locale.ENGLISH).toLowerCase(Locale.ROOT);
            if (parts[0].equals(full) || (parts[0].length() >= 3 && full.startsWith(parts[0]))) { month = x; break; }
        }
        if (month != null && parts.length == 1) {
            YearMonth ym = YearMonth.of(now.getYear(), month);
            return (ym.isAfter(now) ? ym.minusYears(1) : ym).toString();
        }
        if (month != null && parts.length == 2 && parts[1].matches("\\d{4}")) return YearMonth.of(Integer.parseInt(parts[1]), month).toString();
        throw new IllegalArgumentException("I could not read the month '" + raw + "' — use YYYY-MM (e.g. 2026-11), a month name or \"last month\"");
    }

    ObjectNode ok(Object structured, String text) {
        ObjectNode r = om.createObjectNode();
        JsonNode sc = om.valueToTree(structured);
        String json;
        try { json = om.writeValueAsString(sc); } catch (Exception e) { json = "{}"; }
        ArrayNode content = r.putArray("content");
        content.addObject().put("type", "text").put("text", text);
        content.addObject().put("type", "text").put("text", json);
        r.set("structuredContent", sc);
        r.put("isError", false);
        return r;
    }

    ObjectNode error(String reason) {
        ObjectNode r = om.createObjectNode();
        r.putArray("content").addObject().put("type", "text").put("text", reason);
        r.put("isError", true);
        return r;
    }
}
