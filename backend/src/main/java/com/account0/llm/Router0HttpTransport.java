package com.account0.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Raw HTTP client for router0's OpenAI-compatible {@code POST {base}/chat/completions} (no SDK).
 * Translates the internal Anthropic-style content blocks: text → text part; image → image_url data URL
 * (detail high); PDF document → {@link PdfPageRenderer} page PNGs + one text part with the PDF text layer.
 */
@Component
public class Router0HttpTransport implements LlmTransport {
    private static final Logger log = LoggerFactory.getLogger(Router0HttpTransport.class);

    public static final long MAX_BODY_BYTES = 18L * 1024 * 1024;
    public static final long MAX_RETRY_AFTER_MS = 30_000;
    static final int MAX_ATTEMPTS = 3;
    public static final String TOO_LARGE = "document too large for the model";
    public static final String PDF_TEXT_PREFIX = "PDF text layer (may be empty for scans): ";

    /** Indirection so tests can observe back-off without waiting. */
    interface Sleeper { void sleep(long ms) throws InterruptedException; }

    private final LlmProperties props;
    private final ObjectMapper om;
    private final PdfPageRenderer renderer;
    private final Sleeper sleeper;
    private final long backoffBaseMs;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    @Autowired
    public Router0HttpTransport(LlmProperties props, ObjectMapper om, PdfPageRenderer renderer) {
        this(props, om, renderer, Thread::sleep, 2000);
        warnLegacyEnv();
    }

    Router0HttpTransport(LlmProperties props, ObjectMapper om, PdfPageRenderer renderer, Sleeper sleeper, long backoffBaseMs) {
        this.props = props; this.om = om; this.renderer = renderer; this.sleeper = sleeper; this.backoffBaseMs = backoffBaseMs;
    }

    /** P12: ACCOUNT0_ANTHROPIC_* are no longer read. Names only — never values. */
    private static void warnLegacyEnv() {
        TreeSet<String> legacy = new TreeSet<>();
        for (String k : System.getenv().keySet()) if (k.startsWith("ACCOUNT0_ANTHROPIC_")) legacy.add(k);
        if (!legacy.isEmpty())
            log.warn("Ignoring legacy env vars {} — LLM calls now go through router0; set ACCOUNT0_LLM_API_KEY (and optionally ACCOUNT0_LLM_BASE_URL, ACCOUNT0_LLM_MODEL, ACCOUNT0_LLM_CHEAP_MODEL)", legacy);
    }

    @Override
    public LlmResponse send(LlmRequest req) throws LlmException {
        if (!props.isConfigured()) throw new LlmException("ACCOUNT0_LLM_API_KEY is not set");
        boolean hasPdf = req.content() != null && req.content().stream().anyMatch(b -> "document".equals(b.get("type")));
        try {
            boolean reduced = false;
            byte[] body = buildBody(req, PdfPageRenderer.DEFAULT_DPI);
            if (body.length > MAX_BODY_BYTES && hasPdf) { body = buildBody(req, PdfPageRenderer.REDUCED_DPI); reduced = true; }
            if (body.length > MAX_BODY_BYTES) throw new LlmException(TOO_LARGE);
            HttpResponse<String> r = post(body);
            if (r.statusCode() == 413) {
                if (!hasPdf || reduced) throw new LlmException(TOO_LARGE);
                log.info("router0 413 for purpose={} ref={} — re-rendering PDF at {} DPI", req.purpose(), req.ref(), PdfPageRenderer.REDUCED_DPI);
                body = buildBody(req, PdfPageRenderer.REDUCED_DPI);
                if (body.length > MAX_BODY_BYTES) throw new LlmException(TOO_LARGE);
                r = post(body);
                if (r.statusCode() == 413) throw new LlmException(TOO_LARGE);
            }
            return parse(req, r);
        } catch (LlmException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("interrupted", e);
        } catch (Exception e) {
            throw new LlmException("router0 call failed: " + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()), e);
        }
    }

    /** POST with retries on 429 (honouring Retry-After, ≤ 30 s) and 503; up to {@link #MAX_ATTEMPTS} attempts. */
    private HttpResponse<String> post(byte[] body) throws Exception {
        HttpRequest httpReq = HttpRequest.newBuilder(URI.create(stripSlash(props.getBaseUrl()) + "/chat/completions"))
                .timeout(Duration.ofMinutes(5))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + props.getApiKey())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<String> r = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            r = http.send(httpReq, HttpResponse.BodyHandlers.ofString());
            int s = r.statusCode();
            if (s != 429 && s != 503) return r;
            if (attempt == MAX_ATTEMPTS) break;
            long wait = s == 429 ? retryAfterMs(r) : -1;
            if (wait < 0) wait = backoffBaseMs * attempt;
            wait = Math.min(wait, MAX_RETRY_AFTER_MS);
            log.info("router0 {} (attempt {}/{}), retrying in {} ms requestId={}", s, attempt, MAX_ATTEMPTS, wait, header(r, "X-Router0-Request-Id"));
            sleeper.sleep(wait);
        }
        return r;
    }

    static long retryAfterMs(HttpResponse<?> r) {
        String v = r.headers().firstValue("Retry-After").orElse(null);
        if (v == null || v.isBlank()) return -1;
        v = v.trim();
        try {
            return Math.max(0, (long) (Double.parseDouble(v) * 1000));
        } catch (NumberFormatException ignore) {
            try {
                ZonedDateTime at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME);
                return Math.max(0, Duration.between(ZonedDateTime.now(at.getZone()), at).toMillis());
            } catch (Exception e) { return -1; }
        }
    }

    private LlmResponse parse(LlmRequest req, HttpResponse<String> r) throws Exception {
        int s = r.statusCode();
        String requestId = header(r, "X-Router0-Request-Id");
        String provider = header(r, "X-Router0-Provider");
        if (s != 200) {
            JsonNode err = safeJson(r.body()).path("error");
            String code = err.path("code").asText(err.path("type").asText(""));
            String msg = err.isTextual() ? err.asText() : err.path("message").asText("");
            switch (s) {
                case 401 -> throw new LlmException("router0 rejected ACCOUNT0_LLM_API_KEY");
                case 402 -> throw new LlmException("router0 budget/credits exhausted");
                case 404 -> {
                    if ("model_not_found".equals(code) || String.valueOf(r.body()).contains("model_not_found"))
                        throw new LlmException("Model '" + req.model() + "' not available on router0 — check ACCOUNT0_LLM_MODEL");
                    throw new LlmException("router0 404 at " + stripSlash(props.getBaseUrl()) + "/chat/completions — check ACCOUNT0_LLM_BASE_URL");
                }
                case 429 -> throw new LlmException("router0 rate limited (429) after " + MAX_ATTEMPTS + " attempts" + idSuffix(requestId));
                case 503 -> throw new LlmException("router0 unavailable (503) after " + MAX_ATTEMPTS + " attempts" + idSuffix(requestId));
                default -> throw new LlmException("router0 HTTP " + s + ": " + truncate(msg.isBlank() ? r.body() : msg) + idSuffix(requestId));
            }
        }
        JsonNode j = om.readTree(r.body());
        JsonNode choice = j.path("choices").path(0);
        if (choice.isMissingNode()) throw new LlmException("router0 returned no choices" + idSuffix(requestId));
        String finish = choice.path("finish_reason").asText("");
        if ("content_filter".equals(finish)) throw new LlmException("Model declined the request (refusal)" + idSuffix(requestId));
        JsonNode content = choice.path("message").path("content");
        StringBuilder text = new StringBuilder();
        if (content.isTextual()) text.append(content.asText());
        else if (content.isArray()) for (JsonNode p : content) if ("text".equals(p.path("type").asText())) text.append(p.path("text").asText());
        String stop = switch (finish) {
            case "length" -> "max_tokens";
            case "stop", "" -> "end_turn";
            case "tool_calls" -> "tool_use";
            default -> finish;
        };
        JsonNode usage = j.path("usage");
        return new LlmResponse(text.toString(), usage.path("prompt_tokens").asLong(), usage.path("completion_tokens").asLong(), stop, provider, requestId);
    }

    /** Builds the chat-completions JSON. Package-visible for tests. */
    byte[] buildBody(LlmRequest req, float pdfDpi) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", req.model());
        body.put("max_tokens", req.maxTokens());
        List<Map<String, Object>> messages = new ArrayList<>();
        if (req.system() != null && !req.system().isBlank()) messages.add(Map.of("role", "system", "content", req.system()));
        messages.add(Map.of("role", "user", "content", translate(req.content(), pdfDpi)));
        body.put("messages", messages);
        return om.writeValueAsBytes(body);
    }

    private List<Map<String, Object>> translate(List<Map<String, Object>> blocks, float pdfDpi) throws LlmException {
        List<Map<String, Object>> parts = new ArrayList<>();
        if (blocks == null) return parts;
        for (Map<String, Object> b : blocks) {
            String type = String.valueOf(b.get("type"));
            switch (type) {
                case "text" -> parts.add(textPart(String.valueOf(b.get("text"))));
                case "image" -> {
                    Map<?, ?> src = source(b);
                    parts.add(imagePart(String.valueOf(src.get("media_type")), String.valueOf(src.get("data"))));
                }
                case "document" -> {
                    Map<?, ?> src = source(b);
                    String mt = String.valueOf(src.get("media_type"));
                    if ("text".equals(src.get("type"))) { parts.add(textPart(String.valueOf(src.get("data")))); break; }
                    if (!"application/pdf".equals(mt)) throw new LlmException("unsupported document media type for router0: " + mt);
                    byte[] pdf;
                    try { pdf = Base64.getDecoder().decode(String.valueOf(src.get("data"))); }
                    catch (IllegalArgumentException e) { throw new LlmException("PDF data is not valid base64", e); }
                    PdfPageRenderer.Rendered rr = renderer.render(pdf, pdfDpi, props.getMaxPdfPages());
                    for (byte[] png : rr.pngPages()) parts.add(imagePart("image/png", Base64.getEncoder().encodeToString(png)));
                    String note = rr.totalPages() > rr.pngPages().size()
                            ? "\n[Only the first " + rr.pngPages().size() + " of " + rr.totalPages() + " pages are attached as images.]" : "";
                    parts.add(textPart(PDF_TEXT_PREFIX + rr.text() + note));
                }
                default -> throw new LlmException("unsupported content block type: " + type);
            }
        }
        return parts;
    }

    private static Map<?, ?> source(Map<String, Object> b) throws LlmException {
        if (b.get("source") instanceof Map<?, ?> m) return m;
        throw new LlmException("content block '" + b.get("type") + "' has no source");
    }

    private static Map<String, Object> textPart(String text) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", "text"); p.put("text", text);
        return p;
    }

    private static Map<String, Object> imagePart(String mediaType, String base64) {
        Map<String, Object> url = new LinkedHashMap<>();
        url.put("url", "data:" + mediaType + ";base64," + base64);
        url.put("detail", "high");
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", "image_url"); p.put("image_url", url);
        return p;
    }

    private JsonNode safeJson(String s) {
        try { return om.readTree(s == null ? "{}" : s); } catch (Exception e) { return om.createObjectNode(); }
    }
    private static String header(HttpResponse<?> r, String name) { return r.headers().firstValue(name).orElse(null); }
    private static String idSuffix(String requestId) { return requestId == null ? "" : " (requestId=" + requestId + ")"; }
    private static String stripSlash(String s) { return s.endsWith("/") ? s.substring(0, s.length() - 1) : s; }
    private static String truncate(String s) { return s == null ? "" : s.length() > 400 ? s.substring(0, 400) : s; }
}
