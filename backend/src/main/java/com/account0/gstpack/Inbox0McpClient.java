package com.account0.gstpack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * inbox0's MCP server (inbox0 spec/capabilities/mcp-server.md) as account0 calls it: JSON-RPC 2.0 over HTTP POST,
 * {@code Authorization: Bearer ACCOUNT0_INBOX0_MCP_TOKEN}, {@code X-Zer0-Identity} = a fresh identity from Zer0's token
 * exchange (supplied by the caller's cache, re-exchanged 30 s before {@code exp}). One client per collection run;
 * {@code initialize} is sent once. Tokens and document bytes are never logged.
 */
public class Inbox0McpClient {
    public static final String PROTOCOL = "2025-06-18";

    /** inbox0 answered a tool call with {@code isError: true}; the reason is inbox0's plain text. */
    public static class ToolError extends RuntimeException { public ToolError(String reason) { super(reason); } }
    /** inbox0 is unreachable or answered something that is not a usable MCP response. */
    public static class Unavailable extends RuntimeException { public Unavailable(String reason) { super(reason); } }

    private final String url, bearer;
    private final Supplier<String> identity;
    private final ObjectMapper om;
    private final HttpClient http;
    private final AtomicLong ids = new AtomicLong();
    private volatile boolean initialized;

    public Inbox0McpClient(String url, String bearer, Supplier<String> identity, ObjectMapper om) {
        this.url = url; this.bearer = bearer; this.identity = identity; this.om = om;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public synchronized void initialize() {
        if (initialized) return;
        ObjectNode p = om.createObjectNode();
        p.put("protocolVersion", PROTOCOL);
        p.putObject("capabilities");
        p.putObject("clientInfo").put("name", "account0").put("version", "0.14");
        rpc("initialize", p, false);
        notifyInitialized();
        initialized = true;
    }

    /** Most candidates per find_invoices page (agent standard § MCP: limit maximum 50). */
    public static final int FIND_LIMIT = 50;

    /**
     * find_invoices, one page, for the window [{@code from}, {@code to}) — ISO dates in {@code timezone}, {@code to}
     * exclusive (agent standard § MCP).
     */
    public JsonNode findInvoices(java.time.LocalDate from, java.time.LocalDate to, String timezone, String pageToken) {
        ObjectNode a = om.createObjectNode();
        a.put("from", from.toString()); a.put("to", to.toString()); a.put("timezone", timezone); a.put("limit", FIND_LIMIT);
        if (pageToken != null) a.put("page_token", pageToken);
        return callTool("find_invoices", a);
    }

    /** get_invoice_document for one attachment part ({@code attachmentId}) or the email body ({@code attachmentId == null}). */
    public JsonNode getInvoiceDocument(String mailbox, String messageId, String attachmentId) {
        ObjectNode a = om.createObjectNode();
        a.put("mailbox", mailbox); a.put("message_id", messageId);
        if (attachmentId == null) a.put("body", true); else a.put("attachment_id", attachmentId);
        return callTool("get_invoice_document", a);
    }

    /**
     * Where inbox0 got a get_invoice_document result from: {@code attachment} | {@code hosted_link} | {@code body_render}.
     * An older inbox0 without {@code source} is read from {@code rendered_from_body}.
     */
    public static String fetchSource(JsonNode doc) {
        String s = doc == null ? null : doc.path("source").asText("");
        if ("attachment".equals(s) || "hosted_link".equals(s) || "body_render".equals(s)) return s;
        return doc != null && doc.path("rendered_from_body").asBoolean(false) ? "body_render" : "attachment";
    }

    /** {@code link_host} of a hosted_link result (host only), else null. */
    public static String linkHost(JsonNode doc) {
        if (!"hosted_link".equals(fetchSource(doc))) return null;
        String h = doc.path("link_host").asText("").trim().toLowerCase(java.util.Locale.ROOT);
        return h.isEmpty() || !h.matches("[a-z0-9.-]{1,253}") ? null : h;
    }

    /** tools/call → structuredContent (or the JSON text of content[0]); isError → {@link ToolError}. */
    public JsonNode callTool(String name, ObjectNode arguments) {
        initialize();
        ObjectNode p = om.createObjectNode();
        p.put("name", name);
        p.set("arguments", arguments);
        JsonNode result = rpc("tools/call", p, true);
        String text = result.path("content").path(0).path("text").asText(null);
        if (result.path("isError").asBoolean(false)) throw new ToolError(text == null || text.isBlank() ? "inbox0 refused " + name : text.trim());
        JsonNode sc = result.get("structuredContent");
        if (sc != null && sc.isObject()) return sc;
        try { if (text != null) return om.readTree(text); } catch (Exception ignored) { }
        throw new Unavailable("inbox0 returned no result for " + name);
    }

    private void notifyInitialized() {
        try {
            ObjectNode n = om.createObjectNode();
            n.put("jsonrpc", "2.0"); n.put("method", "notifications/initialized");
            send(n, false);
        } catch (RuntimeException ignored) { /* a notification has no answer that matters */ }
    }

    private JsonNode rpc(String method, ObjectNode params, boolean withIdentity) {
        ObjectNode req = om.createObjectNode();
        req.put("jsonrpc", "2.0"); req.put("id", ids.incrementAndGet()); req.put("method", method); req.set("params", params);
        HttpResponse<String> r = send(req, withIdentity);
        if (r.statusCode() == 401) throw new Unavailable("inbox0 rejected account0's MCP token (check ACCOUNT0_INBOX0_MCP_TOKEN)");
        if (r.statusCode() != 200) throw new Unavailable("inbox0 answered HTTP " + r.statusCode());
        JsonNode body = parseBody(r);
        if (body.has("error")) throw new Unavailable("inbox0 error: " + body.path("error").path("message").asText("unknown"));
        JsonNode result = body.get("result");
        if (result == null) throw new Unavailable("inbox0 returned no result");
        return result;
    }

    /** JSON, or (lenient) the last {@code data:} line of an SSE body. */
    private JsonNode parseBody(HttpResponse<String> r) {
        String b = r.body() == null ? "" : r.body().trim();
        try {
            if (b.startsWith("{")) return om.readTree(b);
            String last = null;
            for (String line : b.split("\n")) if (line.startsWith("data:")) last = line.substring(5).trim();
            if (last != null) return om.readTree(last);
        } catch (Exception ignored) { }
        throw new Unavailable("inbox0 answered something that is not JSON-RPC");
    }

    private HttpResponse<String> send(ObjectNode body, boolean withIdentity) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(300))
                    .header("Authorization", "Bearer " + bearer)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", PROTOCOL);
            if (withIdentity) b.header("X-Zer0-Identity", identity.get());
            return http.send(b.POST(HttpRequest.BodyPublishers.ofString(om.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString());
        } catch (RuntimeException e) { throw e; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Unavailable("interrupted"); }
        catch (Exception e) { throw new Unavailable("inbox0 is unreachable (" + e.getClass().getSimpleName() + ")"); }
    }
}
