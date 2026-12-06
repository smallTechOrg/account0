package com.account0.zer0;

import com.account0.mcp.McpToolsAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.nimbusds.jwt.JWTClaimsSet;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Date;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** POST /mcp: bearer, JSON-RPC transport, X-Zer0-Identity checks (contract A, aud account0), roles and Zer0 refusals. */
class McpServerTest extends Zer0ModeTestBase {
    static final FakeZer0.Person VIEWER = new FakeZer0.Person("u_v", "v@acme.test", "V", "acme", "viewer");
    static final FakeZer0.Person EDITOR = new FakeZer0.Person("u_gate", "gate@acme.test", "Gate", "acme", "editor");

    static Map<String, Object> rpc(String method, Object params) { return Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params); }

    static String text(JsonNode result) { return result.path("content").path(0).path("text").asText(); }

    @Test void bearerIsRequired() throws Exception {
        HttpResponse<String> none = mcp(null, null, rpc("tools/list", Map.of()));
        assertThat(none.statusCode()).isEqualTo(401);
        assertThat(json(none).path("error").path("code").asInt()).isEqualTo(-32001);
        assertThat(mcp("wrong-token", null, rpc("tools/list", Map.of())).statusCode()).isEqualTo(401);
        assertThat(mcp(MCP_TOKEN, null, rpc("tools/list", Map.of())).statusCode()).isEqualTo(200);
    }

    @Test void getIs405() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base() + "/mcp")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(405);
    }

    @Test void transport() throws Exception {
        JsonNode init = json(mcp(MCP_TOKEN, null, rpc("initialize", Map.of("protocolVersion", "2025-03-26", "capabilities", Map.of(), "clientInfo", Map.of("name", "zer0")))));
        assertThat(init.path("result").path("protocolVersion").asText()).isEqualTo("2025-03-26");
        assertThat(init.path("result").path("serverInfo").path("name").asText()).isEqualTo("account0");
        HttpResponse<String> note = mcp(MCP_TOKEN, null, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));
        assertThat(note.statusCode()).isEqualTo(202);
        assertThat(json(mcp(MCP_TOKEN, null, rpc("ping", Map.of()))).path("result").isObject()).isTrue();
        JsonNode tools = json(mcp(MCP_TOKEN, null, rpc("tools/list", Map.of()))).path("result").path("tools");
        assertThat(tools.size()).isEqualTo(2);
        assertThat(tools.get(0).path("name").asText()).isEqualTo("month_summary");
        assertThat(tools.get(0).path("annotations").path("readOnlyHint").asBoolean()).isTrue();
        assertThat(tools.get(1).path("name").asText()).isEqualTo("collect_month");
        assertThat(tools.get(1).path("annotations").path("readOnlyHint").asBoolean()).isFalse();
        assertThat(json(mcp(MCP_TOKEN, null, rpc("nope", Map.of()))).path("error").path("code").asInt()).isEqualTo(-32601);
        assertThat(mcp(MCP_TOKEN, null, "[1,2]").statusCode()).isEqualTo(400);
        assertThat(mcp(MCP_TOKEN, null, "{not json").statusCode()).isEqualTo(400);
    }

    @Test void identityIsRequiredOnToolsCall() throws Exception {
        JsonNode r = tool(null, "month_summary", Map.of("month", "2026-11"));
        assertThat(r.path("isError").asBoolean()).isTrue();
        assertThat(text(r)).contains("Missing X-Zer0-Identity");
    }

    @Test void identityChecks() throws Exception {
        Instant now = Instant.now();
        JsonNode aud = tool(ZER0.sign(ZER0.claims("inbox0", VIEWER, 300).build()), "month_summary", Map.of("month", "2026-11"));
        assertThat(aud.path("isError").asBoolean()).isTrue();
        assertThat(text(aud)).contains("meant for another agent");
        JsonNode iss = tool(ZER0.sign(ZER0.claims("account0", VIEWER, 300).issuer("https://zer0.evil").build()), "month_summary", Map.of("month", "2026-11"));
        assertThat(text(iss)).contains("another issuer");
        JWTClaimsSet expired = ZER0.claims("account0", VIEWER, 300).issueTime(Date.from(now.minusSeconds(600))).expirationTime(Date.from(now.minusSeconds(300))).build();
        assertThat(text(tool(ZER0.sign(expired), "month_summary", Map.of("month", "2026-11")))).contains("expired");
        JsonNode tenant = tool(ZER0.identity(new FakeZer0.Person("u_v", "v@x.test", "V", "unknownco", "admin")), "month_summary", Map.of("month", "2026-11"));
        assertThat(tenant.path("isError").asBoolean()).isTrue();
        assertThat(text(tenant)).isEqualTo("account0 is not set up for unknownco yet");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tenant WHERE zer0_slug='unknownco'", Integer.class)).isZero();   // MCP never creates tenants
        JsonNode badSig = tool(FakeZer0.sign(ZER0.claims("account0", VIEWER, 300).build(), FakeZer0.newKey(ZER0.key.getKeyID())), "month_summary", Map.of("month", "2026-11"));
        assertThat(text(badSig)).contains("bad signature");
        JsonNode noTyp = tool(ZER0.sign(ZER0.claims("account0", VIEWER, 300).claim("typ", null).build()), "month_summary", Map.of("month", "2026-11"));
        assertThat(noTyp.path("isError").asBoolean()).isTrue();
        assertThat(text(noTyp)).contains("(typ)");
        JsonNode noRole = tool(ZER0.identity(new FakeZer0.Person("u_n", "n@acme.test", "N", "acme", null)), "month_summary", Map.of("month", "2026-11"));
        assertThat(text(noRole)).isEqualTo("You don't have access to account0 in acme. Ask a Zer0 admin.");
    }

    @Test void viewerReadsSummaryButCannotCollect() throws Exception {
        JsonNode s = tool(ZER0.identity(VIEWER), "month_summary", Map.of("month", "2026-07"));
        assertThat(s.path("isError").asBoolean()).isFalse();
        JsonNode sc = s.path("structuredContent");
        assertThat(sc.path("period").asText()).isEqualTo("2026-07");
        assertThat(sc.path("in").path("count").asInt()).isZero();
        assertThat(sc.path("in").path("totals").path("totalPaise").asLong()).isZero();
        assertThat(sc.path("gstSummary").has("paidPaise")).isTrue();
        assertThat(sc.path("latestCollection").isNull()).isTrue();
        assertThat(sc.path("url").asText()).isEqualTo(PUBLIC_URL + "/gst-pack?period=2026-07");
        assertThat(om.readTree(s.path("content").path(1).path("text").asText())).isEqualTo(sc);   // same JSON as text

        int before = ZER0.delegationExchanges.get();
        JsonNode c = tool(ZER0.identity(VIEWER), "collect_month", Map.of("month", "2026-07"));
        assertThat(c.path("isError").asBoolean()).isTrue();
        assertThat(text(c)).contains("editor role").contains("you are viewer");
        assertThat(ZER0.delegationExchanges.get()).isEqualTo(before);
    }

    @Test void monthWordsAreResolvedInKolkata() throws Exception {
        JsonNode s = tool(ZER0.identity(VIEWER), "month_summary", Map.of("month", "gibberish"));
        assertThat(s.path("isError").asBoolean()).isTrue();
        assertThat(text(s)).contains("could not read the month");
        LocalDate dec6 = LocalDate.of(2026, 12, 6);
        assertThat(McpToolsAccess.resolve("November", dec6)).isEqualTo("2026-11");
        assertThat(McpToolsAccess.resolve("nov", dec6)).isEqualTo("2026-11");
        assertThat(McpToolsAccess.resolve("last month", dec6)).isEqualTo("2026-11");
        assertThat(McpToolsAccess.resolve("December", dec6)).isEqualTo("2026-12");
        assertThat(McpToolsAccess.resolve("January", dec6)).isEqualTo("2026-01");
        assertThat(McpToolsAccess.resolve("2026-11", dec6)).isEqualTo("2026-11");
        assertThat(McpToolsAccess.resolve("November 2025", dec6)).isEqualTo("2025-11");
        assertThat(McpToolsAccess.resolve("last month", LocalDate.of(2027, 1, 3))).isEqualTo("2026-12");
        assertThat(McpToolsAccess.resolve("December", LocalDate.of(2027, 1, 3))).isEqualTo("2026-12");
    }

    @Test void exchangeRefusalIsAPlainReason() throws Exception {
        ZER0.refuseDelegation = true;
        ZER0.delegationRefusalDescription = "Slack user is not linked to a Zer0 account. Link it at /me.";
        int fetches = INBOX0.documentFetches.get(), finds = INBOX0.findCalls.get();
        JsonNode c = tool(ZER0.identity(EDITOR), "collect_month", Map.of("month", "2026-06", "wait_seconds", 0));
        assertThat(c.path("isError").asBoolean()).isTrue();
        assertThat(text(c)).isEqualTo("Slack user is not linked to a Zer0 account. Link it at /me.");
        assertThat(INBOX0.findCalls.get()).isEqualTo(finds);
        assertThat(INBOX0.documentFetches.get()).isEqualTo(fetches);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM gst_collection_run WHERE period='2026-06'", Integer.class)).isZero();
    }
}
