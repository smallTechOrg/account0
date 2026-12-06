package com.account0.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;

import static org.assertj.core.api.Assertions.*;

/** Router0HttpTransport against a fake router0 (com.sun.net.httpserver) — no network, no tokens. */
class Router0HttpTransportTest {
    record Scripted(int status, String body, Map<String, String> headers) {}
    record Captured(Map<String, String> headers, byte[] body) {}

    static final ObjectMapper OM = new ObjectMapper();
    HttpServer server;
    final ConcurrentLinkedDeque<Scripted> script = new ConcurrentLinkedDeque<>();
    final List<Captured> captured = Collections.synchronizedList(new ArrayList<>());
    final List<Long> sleeps = Collections.synchronizedList(new ArrayList<>());
    LlmProperties props;
    Router0HttpTransport transport;

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            Map<String, String> h = new LinkedHashMap<>();
            ex.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(), v.get(0)));
            captured.add(new Captured(h, body));
            Scripted s = script.isEmpty() ? new Scripted(500, "{\"error\":{\"message\":\"no script\"}}", Map.of()) : script.pollFirst();
            s.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
            ex.getResponseHeaders().add("Content-Type", "application/json");
            byte[] out = s.body().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(s.status(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        props = new LlmProperties();
        props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        props.setApiKey("r0-sk-test");
        props.setMaxPdfPages(8);
        transport = new Router0HttpTransport(props, OM, new PdfPageRenderer(), sleeps::add, 5);
    }

    @AfterEach void stop() { server.stop(0); }

    static String ok(String text, String finish) {
        return "{\"id\":\"c1\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":" + json(text)
                + "},\"finish_reason\":\"" + finish + "\"}],\"usage\":{\"prompt_tokens\":123,\"completion_tokens\":45}}";
    }
    static String json(String s) { try { return OM.writeValueAsString(s); } catch (Exception e) { throw new RuntimeException(e); } }
    static LlmRequest textReq(String model) {
        return new LlmRequest(model, "test", null, "sys prompt", List.of(Map.of("type", "text", "text", "Reply OK")), 16);
    }
    JsonNode sentBody(int i) throws Exception { return OM.readTree(captured.get(i).body()); }

    // ---- happy path + response mapping ----

    @Test void ok200MapsTextUsageAndRouter0Headers() throws Exception {
        script.add(new Scripted(200, ok("OK", "stop"), Map.of("X-Router0-Request-Id", "req-abc", "X-Router0-Provider", "anthropic")));
        LlmResponse r = transport.send(textReq("claude-haiku-5-5"));
        assertThat(r.text()).isEqualTo("OK");
        assertThat(r.inputTokens()).isEqualTo(123);
        assertThat(r.outputTokens()).isEqualTo(45);
        assertThat(r.stopReason()).isEqualTo("end_turn");
        assertThat(r.requestId()).isEqualTo("req-abc");
        assertThat(r.provider()).isEqualTo("anthropic");

        Captured c = captured.get(0);
        assertThat(c.headers().get("authorization")).isEqualTo("Bearer r0-sk-test");
        assertThat(c.headers()).doesNotContainKeys("x-api-key", "anthropic-version", "anthropic-workspace-id");
        JsonNode b = sentBody(0);
        assertThat(b.path("model").asText()).isEqualTo("claude-haiku-5-5");
        assertThat(b.path("max_tokens").asInt()).isEqualTo(16);
        assertThat(b.has("temperature")).isFalse();
        assertThat(b.has("top_p")).isFalse();
        assertThat(b.path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(b.path("messages").get(0).path("content").asText()).isEqualTo("sys prompt");
        JsonNode user = b.path("messages").get(1);
        assertThat(user.path("role").asText()).isEqualTo("user");
        assertThat(user.path("content").get(0).path("type").asText()).isEqualTo("text");
        assertThat(user.path("content").get(0).path("text").asText()).isEqualTo("Reply OK");
    }

    @Test void finishLengthMapsToMaxTokens() throws Exception {
        script.add(new Scripted(200, ok("{\"partial\":", "length"), Map.of()));
        LlmResponse r = transport.send(textReq("m"));
        assertThat(r.stopReason()).isEqualTo("max_tokens");
        assertThat(r.text()).isEqualTo("{\"partial\":");
        assertThat(r.provider()).isNull();
        assertThat(r.requestId()).isNull();
    }

    @Test void contentFilterIsRefusalError() {
        script.add(new Scripted(200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null},\"finish_reason\":\"content_filter\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":0}}", Map.of()));
        assertThatThrownBy(() -> transport.send(textReq("m"))).isInstanceOf(LlmException.class).hasMessageContaining("refusal");
    }

    // ---- retries ----

    @Test void retry429HonoursRetryAfterThenSucceeds() throws Exception {
        script.add(new Scripted(429, "{\"error\":{\"message\":\"slow down\"}}", Map.of("Retry-After", "1")));
        script.add(new Scripted(200, ok("OK", "stop"), Map.of()));
        assertThat(transport.send(textReq("m")).text()).isEqualTo("OK");
        assertThat(captured).hasSize(2);
        assertThat(sleeps).containsExactly(1000L);
    }

    @Test void retryAfterIsCappedAt30Seconds() throws Exception {
        script.add(new Scripted(429, "{}", Map.of("Retry-After", "120")));
        script.add(new Scripted(200, ok("OK", "stop"), Map.of()));
        transport.send(textReq("m"));
        assertThat(sleeps).containsExactly(30_000L);
    }

    @Test void realSleepHonoursSmallRetryAfter() throws Exception {
        Router0HttpTransport real = new Router0HttpTransport(props, OM, new PdfPageRenderer(), Thread::sleep, 5);
        script.add(new Scripted(429, "{}", Map.of("Retry-After", "0.3")));
        script.add(new Scripted(200, ok("OK", "stop"), Map.of()));
        long t0 = System.currentTimeMillis();
        assertThat(real.send(textReq("m")).text()).isEqualTo("OK");
        assertThat(System.currentTimeMillis() - t0).isGreaterThanOrEqualTo(290);
    }

    @Test void retry503ThenSucceeds() throws Exception {
        script.add(new Scripted(503, "{\"error\":{\"message\":\"upstream down\"}}", Map.of()));
        script.add(new Scripted(200, ok("OK", "stop"), Map.of("X-Router0-Provider", "bedrock")));
        LlmResponse r = transport.send(textReq("m"));
        assertThat(r.provider()).isEqualTo("bedrock");
        assertThat(captured).hasSize(2);
        assertThat(sleeps).hasSize(1);
    }

    @Test void gives429UpAfterThreeAttempts() {
        for (int i = 0; i < 3; i++) script.add(new Scripted(429, "{}", Map.of("Retry-After", "0")));
        assertThatThrownBy(() -> transport.send(textReq("m"))).isInstanceOf(LlmException.class).hasMessageContaining("429");
        assertThat(captured).hasSize(3);
    }

    // ---- error mapping (architecture.md › Conventions) ----

    @Test void unauthorized401() {
        script.add(new Scripted(401, "{\"error\":{\"message\":\"invalid token\"}}", Map.of()));
        assertThatThrownBy(() -> transport.send(textReq("m"))).hasMessage("router0 rejected ACCOUNT0_LLM_API_KEY");
        assertThat(captured).hasSize(1);
    }

    @Test void budget402() {
        script.add(new Scripted(402, "{\"error\":{\"message\":\"budget exceeded\"}}", Map.of()));
        assertThatThrownBy(() -> transport.send(textReq("m"))).hasMessage("router0 budget/credits exhausted");
    }

    @Test void modelNotFound404() {
        script.add(new Scripted(404, "{\"error\":{\"code\":\"model_not_found\",\"message\":\"no such model\"}}", Map.of()));
        assertThatThrownBy(() -> transport.send(textReq("claude-nope-1")))
                .hasMessage("Model 'claude-nope-1' not available on router0 — check ACCOUNT0_LLM_MODEL");
    }

    @Test void missingKeyFailsWithoutCalling() {
        props.setApiKey("");
        assertThatThrownBy(() -> transport.send(textReq("m"))).hasMessageContaining("ACCOUNT0_LLM_API_KEY");
        assertThat(captured).isEmpty();
    }

    // ---- request translation ----

    @Test void imageBecomesHighDetailDataUrl() throws Exception {
        script.add(new Scripted(200, ok("{}", "stop"), Map.of()));
        String data = Base64.getEncoder().encodeToString(new byte[]{1, 2, 3});
        transport.send(new LlmRequest("m", "test", null, null, List.of(
                Map.of("type", "image", "source", Map.of("type", "base64", "media_type", "image/jpeg", "data", data)),
                Map.of("type", "text", "text", "extract")), 100));
        JsonNode content = sentBody(0).path("messages").get(0).path("content");
        assertThat(sentBody(0).path("messages")).hasSize(1); // no system message when system is null
        assertThat(content.get(0).path("type").asText()).isEqualTo("image_url");
        assertThat(content.get(0).path("image_url").path("url").asText()).isEqualTo("data:image/jpeg;base64," + data);
        assertThat(content.get(0).path("image_url").path("detail").asText()).isEqualTo("high");
        assertThat(content.get(1).path("text").asText()).isEqualTo("extract");
    }

    @Test void pdfDocumentBecomesPagePngsPlusTextLayer() throws Exception {
        script.add(new Scripted(200, ok("{}", "stop"), Map.of()));
        byte[] pdf = PdfPageRendererTest.pdf(2, "Invoice INV-42 total 11800.00");
        transport.send(pdfReq(pdf));
        JsonNode content = sentBody(0).path("messages").get(1).path("content");
        assertThat(content).hasSize(4); // 2 pages + text layer + prompt
        for (int i = 0; i < 2; i++) {
            String url = content.get(i).path("image_url").path("url").asText();
            assertThat(url).startsWith("data:image/png;base64,");
            assertThat(content.get(i).path("image_url").path("detail").asText()).isEqualTo("high");
            assertThat(pngWidth(url)).isEqualTo(Math.round(595 * 150 / 72f)); // A4 at 150 DPI
        }
        String layer = content.get(2).path("text").asText();
        assertThat(layer).startsWith("PDF text layer (may be empty for scans): ");
        assertThat(layer).contains("INV-42").contains("11800.00");
        assertThat(content.get(3).path("text").asText()).isEqualTo("extract");
        assertThat(sentBody(0).toString()).doesNotContain("\"document\"").doesNotContain("application/pdf");
    }

    @Test void pdfOverMaxPagesSendsOnlyFirstPagesAndSaysSo() throws Exception {
        props.setMaxPdfPages(2);
        script.add(new Scripted(200, ok("{}", "stop"), Map.of()));
        transport.send(pdfReq(PdfPageRendererTest.pdf(3, "page text")));
        JsonNode content = sentBody(0).path("messages").get(1).path("content");
        assertThat(content.get(0).path("type").asText()).isEqualTo("image_url");
        assertThat(content.get(1).path("type").asText()).isEqualTo("image_url");
        assertThat(content.get(2).path("text").asText()).contains("first 2 of 3 pages");
    }

    @Test void status413ReRendersAt110DpiOnceThenFails() throws Exception {
        script.add(new Scripted(413, "{\"error\":{\"message\":\"too large\"}}", Map.of()));
        script.add(new Scripted(413, "{\"error\":{\"message\":\"too large\"}}", Map.of()));
        script.add(new Scripted(200, ok("never", "stop"), Map.of()));
        assertThatThrownBy(() -> transport.send(pdfReq(PdfPageRendererTest.pdf(1, "x"))))
                .hasMessage("document too large for the model");
        assertThat(captured).hasSize(2);
        String first = OM.readTree(captured.get(0).body()).path("messages").get(1).path("content").get(0).path("image_url").path("url").asText();
        String second = OM.readTree(captured.get(1).body()).path("messages").get(1).path("content").get(0).path("image_url").path("url").asText();
        assertThat(pngWidth(first)).isEqualTo(Math.round(595 * 150 / 72f));
        assertThat(pngWidth(second)).isEqualTo(Math.round(595 * 110 / 72f));
    }

    @Test void status413ThenReRenderSucceeds() throws Exception {
        script.add(new Scripted(413, "{}", Map.of()));
        script.add(new Scripted(200, ok("{\"ok\":true}", "stop"), Map.of("X-Router0-Request-Id", "r2")));
        LlmResponse r = transport.send(pdfReq(PdfPageRendererTest.pdf(1, "x")));
        assertThat(r.text()).isEqualTo("{\"ok\":true}");
        assertThat(r.requestId()).isEqualTo("r2");
    }

    @Test void status413WithoutDocumentFailsImmediately() {
        script.add(new Scripted(413, "{}", Map.of()));
        assertThatThrownBy(() -> transport.send(textReq("m"))).hasMessage("document too large for the model");
        assertThat(captured).hasSize(1);
    }

    @Test void bodyOver18MiBRefusedBeforeSending() {
        String huge = "A".repeat(19 * 1024 * 1024);
        LlmRequest req = new LlmRequest("m", "test", null, null, List.of(
                Map.of("type", "image", "source", Map.of("type", "base64", "media_type", "image/png", "data", huge))), 100);
        assertThatThrownBy(() -> transport.send(req)).hasMessage("document too large for the model");
        assertThat(captured).isEmpty();
    }

    @Test void corruptPdfIsAClearError() {
        LlmRequest req = pdfReq("not a pdf".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> transport.send(req)).isInstanceOf(LlmException.class).hasMessageContaining("could not read PDF");
        assertThat(captured).isEmpty();
    }

    static LlmRequest pdfReq(byte[] pdf) {
        return new LlmRequest("claude-sonnet-5-5", "extraction", "document:1", "sys", List.of(
                Map.of("type", "document", "source", Map.of("type", "base64", "media_type", "application/pdf",
                        "data", Base64.getEncoder().encodeToString(pdf))),
                Map.of("type", "text", "text", "extract")), 8000);
    }

    static int pngWidth(String dataUrl) throws Exception {
        byte[] png = Base64.getDecoder().decode(dataUrl.substring(dataUrl.indexOf(',') + 1));
        return ImageIO.read(new ByteArrayInputStream(png)).getWidth();
    }
}
