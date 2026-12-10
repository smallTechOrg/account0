package com.account0.zer0;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-test fake of inbox0's MCP server (inbox0 spec/capabilities/mcp-server.md): bearer per caller, X-Zer0-Identity
 * verified against {@link FakeZer0} (aud inbox0, act.sub = account0, scope inbox0:invoices.read), find_invoices with
 * paging, get_invoice_document (attachment or body), and counters like the gate's {@code /_fake/stats}.
 */
public class FakeInbox0 {
    public static final String BEARER = "fake-inbox0-token-for-account0";
    private final HttpServer server;
    private final ObjectMapper om = new ObjectMapper();
    private final FakeZer0 zer0;
    public final String url;

    public record Attachment(String id, String filename, String mime, byte[] bytes) {}
    public record Email(String mailbox, String messageId, String date, String from, String subject, String directionHint,
                        List<Attachment> attachments, byte[] bodyPdf) {}

    /** The vendor's own PDF behind an email's link (inbox0 source hosted_link), served for body:true once set. */
    public record Hosted(String filename, byte[] bytes, String host) {}
    /** mailbox + "/" + message_id → vendor PDF; while absent, body:true returns the body rendering (body_render). */
    public final Map<String, Hosted> hosted = new ConcurrentHashMap<>();

    /** period → emails; period → mailbox → error (e.g. needs_reconnect). */
    public final Map<String, List<Email>> emails = new ConcurrentHashMap<>();
    public final Map<String, Map<String, String>> mailboxErrors = new ConcurrentHashMap<>();
    public volatile List<String> mailboxes = List.of("tools@acme.test", "admin@acme.test");
    public volatile int pageSize = 4;
    public volatile long findDelayMs = 0;
    /** The arguments of the latest find_invoices call. */
    public volatile JsonNode lastFindArgs;

    public final AtomicInteger findCalls = new AtomicInteger(), documentFetches = new AtomicInteger(), refusals = new AtomicInteger();

    public FakeInbox0(FakeZer0 zer0) {
        this.zer0 = zer0;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            server.createContext("/mcp", this::mcp);
            server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "fake-inbox0"); t.setDaemon(true); return t; }));
            server.start();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private void mcp(HttpExchange ex) throws IOException {
        if (!("Bearer " + BEARER).equals(ex.getRequestHeaders().getFirst("Authorization"))) { FakeZer0.send(ex, 401, "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32001,\"message\":\"Unauthorized\"}}"); return; }
        JsonNode req = om.readTree(ex.getRequestBody().readAllBytes());
        JsonNode id = req.get("id");
        if (id == null) { FakeZer0.send(ex, 202, ""); return; }
        String method = req.path("method").asText();
        Map<String, Object> result;
        switch (method) {
            case "initialize" -> result = Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", "inbox0"));
            case "tools/call" -> result = call(req.path("params"), ex.getRequestHeaders().getFirst("X-Zer0-Identity"));
            default -> result = Map.of();
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("jsonrpc", "2.0"); res.put("id", om.treeToValue(id, Object.class)); res.put("result", result);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        FakeZer0.send(ex, 200, om.writeValueAsString(res));
    }

    private Map<String, Object> call(JsonNode params, String identity) {
        String why = checkIdentity(identity);
        if (why != null) { refusals.incrementAndGet(); return error(why); }
        JsonNode a = params.path("arguments");
        return switch (params.path("name").asText()) {
            case "find_invoices" -> find(a);
            case "get_invoice_document" -> document(a);
            default -> error("Unknown tool");
        };
    }

    private String checkIdentity(String identity) {
        if (identity == null) return "Missing X-Zer0-Identity";
        try {
            SignedJWT j = SignedJWT.parse(identity);
            if (!j.verify(new RSASSAVerifier(zer0.key.toRSAPublicKey()))) return "bad signature";
            JWTClaimsSet c = j.getJWTClaimsSet();
            if (!c.getAudience().contains("inbox0")) return "wrong aud";
            if (c.getExpirationTime().before(new Date())) return "expired";
            Object act = c.getClaim("act");
            if (!(act instanceof Map<?, ?> m) || !"account0".equals(m.get("sub"))) return "act.sub must be account0";
            if (!String.valueOf(c.getClaim("scope")).contains("inbox0:invoices.read")) return "missing scope";
            return null;
        } catch (Exception e) { return "unreadable identity"; }
    }

    private Map<String, Object> find(JsonNode a) {
        findCalls.incrementAndGet();
        if (findDelayMs > 0) try { Thread.sleep(findDelayMs); } catch (InterruptedException ignored) { }
        // agent standard: from/to (to exclusive); month (older callers) still accepted. The period is the window's middle.
        String month = a.hasNonNull("from") && a.hasNonNull("to")
                ? java.time.YearMonth.from(java.time.LocalDate.parse(a.get("from").asText()).plusDays(
                        java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.parse(a.get("from").asText()), java.time.LocalDate.parse(a.get("to").asText())) / 2)).toString()
                : a.path("month").asText();
        lastFindArgs = a;
        List<Email> all = emails.getOrDefault(month, List.of());
        int offset = a.hasNonNull("page_token") ? Integer.parseInt(a.get("page_token").asText()) : 0;
        List<Map<String, Object>> cands = new ArrayList<>();
        for (Email e : all.subList(Math.min(offset, all.size()), Math.min(offset + pageSize, all.size()))) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("mailbox", e.mailbox()); c.put("message_id", e.messageId()); c.put("thread_id", "t-" + e.messageId()); c.put("date", e.date());
            c.put("from", e.from()); c.put("to", e.mailbox()); c.put("subject", e.subject()); c.put("direction_hint", e.directionHint()); c.put("tier", "rule");
            List<Map<String, Object>> atts = new ArrayList<>();
            for (Attachment at : e.attachments()) atts.add(Map.of("attachment_id", at.id(), "filename", at.filename(), "mime", at.mime(), "size", at.bytes().length));
            c.put("attachments", atts);
            c.put("body_candidate", e.bodyPdf() != null);
            c.put("email_link", "https://mail.google.com/mail/u/?authuser=" + e.mailbox() + "#all/t-" + e.messageId());
            cands.add(c);
        }
        Map<String, String> errs = mailboxErrors.getOrDefault(month, Map.of());
        List<Map<String, Object>> mbs = new ArrayList<>();
        for (String mb : mailboxes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("address", mb); m.put("searched", !errs.containsKey(mb)); m.put("messages_scanned", 10);
            m.put("candidates", all.stream().filter(e -> e.mailbox().equals(mb)).count()); m.put("error", errs.get(mb));
            mbs.add(m);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("find_id", "f-" + findCalls.get()); r.put("month", month); r.put("window", Map.of("from", month + "-01", "to", month + "-28"));
        r.put("mailboxes", mbs); r.put("candidates", cands);
        r.put("next_page_token", offset + pageSize < all.size() ? String.valueOf(offset + pageSize) : null);
        r.put("url", "http://inbox0.test/invoices");
        return ok(r);
    }

    private Map<String, Object> document(JsonNode a) {
        String mb = a.path("mailbox").asText(), msg = a.path("message_id").asText();
        for (List<Email> list : emails.values())
            for (Email e : list) {
                if (!e.mailbox().equals(mb) || !e.messageId().equals(msg)) continue;
                if (a.path("body").asBoolean(false) && e.bodyPdf() != null) {
                    documentFetches.incrementAndGet();
                    Hosted h = hosted.get(mb + "/" + msg);
                    if (h != null) return ok(doc(h.filename(), "application/pdf", h.bytes(), "hosted_link", h.host()));
                    return ok(doc("receipt-" + msg + ".pdf", "application/pdf", e.bodyPdf(), "body_render", null));
                }
                for (Attachment at : e.attachments())
                    if (at.id().equals(a.path("attachment_id").asText())) { documentFetches.incrementAndGet(); return ok(doc(at.filename(), at.mime(), at.bytes(), "attachment", null)); }
            }
        return error("That email part is not an invoice candidate");
    }

    private static Map<String, Object> doc(String filename, String mime, byte[] bytes, String source, String linkHost) {
        try {
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("filename", filename); d.put("mime", mime); d.put("size", bytes.length); d.put("sha256", sha);
            d.put("data_base64", Base64.getEncoder().encodeToString(bytes)); d.put("rendered_from_body", "body_render".equals(source));
            d.put("source", source); d.put("link_host", linkHost);
            return d;
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private Map<String, Object> ok(Map<String, Object> structured) {
        String text;
        try { text = om.writeValueAsString(structured); } catch (Exception e) { text = "{}"; }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("content", List.of(Map.of("type", "text", "text", text)));
        r.put("structuredContent", structured);
        r.put("isError", false);
        return r;
    }

    private static Map<String, Object> error(String why) {
        return Map.of("content", List.of(Map.of("type", "text", "text", why)), "isError", true);
    }
}
