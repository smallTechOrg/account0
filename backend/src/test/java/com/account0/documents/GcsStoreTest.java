package com.account0.documents;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GcsStore against an in-process fake of the GCS JSON API (media upload, alt=media download, object metadata,
 * delete) and of the Cloud Run metadata-server token endpoint. No DB, no Spring context, no network.
 */
class GcsStoreTest {
    static final String BUCKET = "account0-documents";

    HttpServer server;
    String base;
    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final Map<String, String> contentTypes = new ConcurrentHashMap<>();
    final List<String> authHeaders = new CopyOnWriteArrayList<>();
    final List<String> requestLines = new CopyOnWriteArrayList<>();
    final AtomicInteger tokenCalls = new AtomicInteger();
    volatile int expiresIn = 3599;
    volatile boolean rejectAuth = false;
    volatile boolean tokenEndpointDown = false;

    /** Mutable clock so token expiry can be tested without sleeping. */
    static final class MovableClock extends Clock {
        Instant now = Instant.parse("2026-12-06T10:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/computeMetadata/v1/instance/service-accounts/default/token", ex -> {
            if (!"Google".equals(ex.getRequestHeaders().getFirst("Metadata-Flavor"))) { send(ex, 403, "missing Metadata-Flavor"); return; }
            if (tokenEndpointDown) { send(ex, 500, "metadata server unavailable"); return; }
            int n = tokenCalls.incrementAndGet();
            send(ex, 200, "{\"access_token\":\"tok-" + n + "\",\"expires_in\":" + expiresIn + ",\"token_type\":\"Bearer\"}");
        });
        server.createContext("/upload/storage/v1/b/", ex -> {
            record(ex);
            if (!authorised(ex)) return;
            String path = ex.getRequestURI().getRawPath();
            Map<String, String> q = query(ex);
            if (!"POST".equals(ex.getRequestMethod()) || !path.equals("/upload/storage/v1/b/" + BUCKET + "/o") || !"media".equals(q.get("uploadType"))) {
                send(ex, 400, "bad upload request"); return;
            }
            String name = q.get("name");
            byte[] body = ex.getRequestBody().readAllBytes();
            objects.put(name, body);
            contentTypes.put(name, String.valueOf(ex.getRequestHeaders().getFirst("Content-Type")));
            send(ex, 200, "{\"bucket\":\"" + BUCKET + "\",\"name\":\"" + name + "\",\"size\":\"" + body.length + "\"}");
        });
        server.createContext("/storage/v1/b/", ex -> {
            record(ex);
            if (!authorised(ex)) return;
            String raw = ex.getRequestURI().getRawPath();
            String prefix = "/storage/v1/b/" + BUCKET + "/o/";
            if (!raw.startsWith(prefix)) { send(ex, 404, "{\"error\":{\"code\":404,\"message\":\"bucket not found\"}}"); return; }
            String name = URLDecoder.decode(raw.substring(prefix.length()), StandardCharsets.UTF_8);
            byte[] obj = objects.get(name);
            switch (ex.getRequestMethod()) {
                case "GET" -> {
                    if (obj == null) { send(ex, 404, "{\"error\":{\"code\":404,\"message\":\"No such object\"}}"); return; }
                    if ("media".equals(query(ex).get("alt"))) {
                        ex.getResponseHeaders().add("Content-Type", contentTypes.get(name));
                        ex.sendResponseHeaders(200, obj.length);
                        ex.getResponseBody().write(obj);
                        ex.close();
                    } else send(ex, 200, "{\"name\":\"" + name + "\",\"size\":\"" + obj.length + "\"}");
                }
                case "DELETE" -> {
                    if (objects.remove(name) == null) { send(ex, 404, "{\"error\":{\"code\":404}}"); return; }
                    ex.sendResponseHeaders(204, -1); ex.close();
                }
                default -> send(ex, 405, "method");
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach void stop() { server.stop(0); }

    void record(HttpExchange ex) {
        requestLines.add(ex.getRequestMethod() + " " + ex.getRequestURI().getRawPath() + (ex.getRequestURI().getRawQuery() == null ? "" : "?" + ex.getRequestURI().getRawQuery()));
        authHeaders.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
    }

    boolean authorised(HttpExchange ex) throws IOException {
        String a = ex.getRequestHeaders().getFirst("Authorization");
        if (rejectAuth || a == null || !a.startsWith("Bearer tok-")) {
            send(ex, 401, "{\"error\":{\"code\":401,\"message\":\"Invalid Credentials\"}}");
            return false;
        }
        return true;
    }

    static Map<String, String> query(HttpExchange ex) {
        Map<String, String> m = new HashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return m;
        for (String p : q.split("&")) {
            int i = p.indexOf('=');
            m.put(URLDecoder.decode(i < 0 ? p : p.substring(0, i), StandardCharsets.UTF_8), i < 0 ? "" : URLDecoder.decode(p.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    static void send(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    GcsStore store(Clock clock) {
        return new GcsStore(BUCKET, base, base + "/computeMetadata/v1/instance/service-accounts/default/token", clock);
    }

    @Test
    void uploadThenDownloadRoundTripsBytesWithBearerToken() throws Exception {
        GcsStore s = store(Clock.systemUTC());
        byte[] pdf = new byte[70_000];
        new Random(7).nextBytes(pdf);
        String key = DocumentStore.keyFor(DocumentService.sha256(pdf), "application/pdf");

        assertFalse(s.exists(key));
        s.put(key, pdf, "application/pdf");
        assertTrue(s.exists(key));
        assertArrayEquals(pdf, s.read(key));

        assertArrayEquals(pdf, objects.get(key), "object stored under the plain key name");
        assertEquals("application/pdf", contentTypes.get(key));
        assertTrue(requestLines.contains("POST /upload/storage/v1/b/" + BUCKET + "/o?uploadType=media&name=" + key), requestLines.toString());
        assertTrue(requestLines.contains("GET /storage/v1/b/" + BUCKET + "/o/" + key + "?alt=media"), requestLines.toString());
        assertTrue(authHeaders.stream().allMatch("Bearer tok-1"::equals), authHeaders.toString());
        assertEquals("gcs", s.kind());
    }

    @Test
    void keyIsUrlEncodedInPathAndQuery() throws Exception {
        GcsStore s = store(Clock.systemUTC());
        String key = "a b+c.png"; // not a real sha key, but must survive the round trip
        s.put(key, new byte[]{1, 2, 3}, "image/png");
        assertArrayEquals(new byte[]{1, 2, 3}, objects.get(key));
        assertArrayEquals(new byte[]{1, 2, 3}, s.read(key));
        assertTrue(requestLines.stream().anyMatch(l -> l.contains("name=a%20b%2Bc.png")), requestLines.toString());
        assertTrue(requestLines.stream().anyMatch(l -> l.startsWith("GET /storage/v1/b/" + BUCKET + "/o/a%20b%2Bc.png")), requestLines.toString());
    }

    @Test
    void missingObjectIs404NoSuchFileAndExistsFalse() throws Exception {
        GcsStore s = store(Clock.systemUTC());
        assertFalse(s.exists("0000.pdf"));
        NoSuchFileException e = assertThrows(NoSuchFileException.class, () -> s.read("0000.pdf"));
        assertTrue(e.getMessage().contains("0000.pdf"));
        s.delete("0000.pdf"); // deleting a missing object is not an error
        s.put("0000.pdf", new byte[]{9}, "application/pdf");
        s.delete("0000.pdf");
        assertFalse(objects.containsKey("0000.pdf"));
    }

    @Test
    void tokenIsCachedUntilSixtySecondsBeforeExpiry() throws Exception {
        MovableClock clock = new MovableClock();
        expiresIn = 3599;
        GcsStore s = store(clock);
        s.put("k1.pdf", new byte[]{1}, "application/pdf");
        s.read("k1.pdf");
        s.exists("k1.pdf");
        assertEquals(1, tokenCalls.get(), "one metadata-server call for three GCS calls");

        clock.now = clock.now.plus(Duration.ofSeconds(3599 - 61));
        s.exists("k1.pdf");
        assertEquals(1, tokenCalls.get(), "still valid 61 s before expiry");

        clock.now = clock.now.plus(Duration.ofSeconds(2));
        s.exists("k1.pdf");
        assertEquals(2, tokenCalls.get(), "refreshed inside the 60 s margin");
        assertEquals("Bearer tok-2", authHeaders.get(authHeaders.size() - 1));
    }

    @Test
    void rejectedCredentialsFailWithoutLeakingTheToken() {
        GcsStore s = store(Clock.systemUTC());
        rejectAuth = true;
        IOException e = assertThrows(IOException.class, () -> s.put("k.pdf", new byte[]{1}, "application/pdf"));
        assertTrue(e.getMessage().contains("401"), e.getMessage());
        assertFalse(e.getMessage().contains("tok-"), "token must never appear in errors");
        assertEquals(2, tokenCalls.get(), "a 401 drops the cached token and retries once with a fresh one");
    }

    @Test
    void metadataServerFailureIsAnIOException() {
        tokenEndpointDown = true;
        GcsStore s = store(Clock.systemUTC());
        IOException e = assertThrows(IOException.class, () -> s.read("k.pdf"));
        assertTrue(e.getMessage().contains("token"), e.getMessage());
        assertTrue(objects.isEmpty());
    }

    @Test
    void rejectsBlankBucketAndBadKeys() {
        assertThrows(IllegalArgumentException.class, () -> new GcsStore(" ", base, base + "/t", Clock.systemUTC()));
        GcsStore s = store(Clock.systemUTC());
        assertThrows(IllegalArgumentException.class, () -> s.read("../x.pdf"));
        assertThrows(IllegalArgumentException.class, () -> s.put("", new byte[]{1}, "application/pdf"));
    }
}
