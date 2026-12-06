package com.account0.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * account0's MCP server for Zer0 (Slack): {@code POST /mcp}, Streamable HTTP, stateless, JSON responses only, JSON-RPC
 * 2.0 ({@code initialize}, {@code notifications/initialized}, {@code ping}, {@code tools/list}, {@code tools/call}).
 * Bearer {@code ACCOUNT0_MCP_TOKEN} (constant-time compare; unset = endpoint disabled, 404). {@code X-Zer0-Identity} is
 * required on every {@code tools/call} (checked in {@link McpTools}). {@code GET /mcp} → 405.
 */
@RestController
public class McpController {
    private static final Logger log = LoggerFactory.getLogger(McpController.class);
    static final List<String> VERSIONS = List.of("2025-06-18", "2025-03-26");

    private final McpTools tools;
    private final ObjectMapper om;
    private final byte[] tokenHash;

    public McpController(McpTools tools, ObjectMapper om, @Value("${account0.mcp.token:}") String token) {
        this.tools = tools; this.om = om;
        this.tokenHash = token == null || token.isBlank() ? null : sha(token.trim());
    }

    @GetMapping("/mcp")
    public ResponseEntity<String> get() {
        if (tokenHash == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON).body("{\"error\":\"MCP is disabled (ACCOUNT0_MCP_TOKEN is not set)\"}");
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header(HttpHeaders.ALLOW, "POST").build();
    }

    @PostMapping("/mcp")
    public ResponseEntity<String> post(@RequestBody(required = false) String body, HttpServletRequest req) throws Exception {
        if (tokenHash == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON).body("{\"error\":\"MCP is disabled (ACCOUNT0_MCP_TOKEN is not set)\"}");
        if (!bearerOk(req.getHeader(HttpHeaders.AUTHORIZATION))) {
            log.info("mcp.call decision=unauthorized");
            return json(HttpStatus.UNAUTHORIZED, error(null, -32001, "Unauthorized: missing or wrong bearer token"));
        }
        JsonNode msg;
        try { msg = om.readTree(body == null ? "" : body); } catch (Exception e) { msg = null; }
        if (msg == null || msg.isMissingNode()) return json(HttpStatus.BAD_REQUEST, error(null, -32700, "Parse error"));
        if (msg.isArray()) return json(HttpStatus.BAD_REQUEST, error(null, -32600, "Batches are not supported"));
        if (!msg.isObject() || !"2.0".equals(msg.path("jsonrpc").asText()) || !msg.hasNonNull("method"))
            return json(HttpStatus.BAD_REQUEST, error(msg.get("id"), -32600, "Invalid request"));
        JsonNode id = msg.get("id");
        String method = msg.get("method").asText();
        if (id == null || id.isNull()) return ResponseEntity.accepted().build();   // notifications (e.g. notifications/initialized)
        JsonNode params = msg.path("params");
        ObjectNode result;
        switch (method) {
            case "initialize" -> {
                result = om.createObjectNode();
                String v = params.path("protocolVersion").asText("");
                result.put("protocolVersion", VERSIONS.contains(v) ? v : VERSIONS.get(0));
                result.putObject("capabilities").putObject("tools").put("listChanged", false);
                result.putObject("serverInfo").put("name", "account0").put("version", "0.14");
                result.put("instructions", "account0 GST invoice pack: month_summary reads a month's In/Out invoices and totals; collect_month collects the month's invoices from the person's inbox0 mailboxes.");
            }
            case "ping" -> result = om.createObjectNode();
            case "tools/list" -> { result = om.createObjectNode(); result.set("tools", tools.list()); }
            case "tools/call" -> result = tools.call(params.path("name").asText(""), params.path("arguments"), req.getHeader("X-Zer0-Identity"));
            default -> { return json(HttpStatus.OK, error(id, -32601, "Method not found: " + method)); }
        }
        ObjectNode res = om.createObjectNode();
        res.put("jsonrpc", "2.0"); res.set("id", id); res.set("result", result);
        return json(HttpStatus.OK, res);
    }

    private boolean bearerOk(String header) {
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) return false;
        return MessageDigest.isEqual(sha(header.substring(7).trim()), tokenHash);
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode e = om.createObjectNode();
        e.put("jsonrpc", "2.0");
        if (id == null) e.putNull("id"); else e.set("id", id);
        e.putObject("error").put("code", code).put("message", message);
        return e;
    }

    private ResponseEntity<String> json(HttpStatus st, JsonNode body) throws Exception {
        return ResponseEntity.status(st).contentType(MediaType.APPLICATION_JSON).body(om.writeValueAsString(body));
    }

    private static byte[] sha(String s) {
        try { return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
