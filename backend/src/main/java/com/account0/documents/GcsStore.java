package com.account0.documents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Documents in a Google Cloud Storage bucket over the GCS JSON API with plain java.net.http (no Google SDK).
 * Auth: an access token for the Cloud Run service account from the metadata server, cached until 60 s before expiry.
 * Logs carry key, size and latency only — never the token or the bytes.
 */
public class GcsStore implements DocumentStore {
    private static final Logger log = LoggerFactory.getLogger(GcsStore.class);
    static final Duration REFRESH_MARGIN = Duration.ofSeconds(60);
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private final String bucket;
    private final String baseUrl;
    private final String tokenUrl;
    private final Clock clock;
    private final HttpClient http;
    private final ObjectMapper om = new ObjectMapper();

    private String token;          // guarded by this
    private Instant tokenExpiry;   // guarded by this

    public GcsStore(String bucket, String baseUrl, String tokenUrl, Clock clock) {
        if (bucket == null || bucket.isBlank()) throw new IllegalArgumentException("GCS bucket is required");
        this.bucket = bucket.trim();
        this.baseUrl = stripSlash(baseUrl);
        this.tokenUrl = tokenUrl;
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override public String kind() { return "gcs"; }
    public String bucket() { return bucket; }

    @Override
    public void put(String key, byte[] bytes, String contentType) throws IOException {
        DocumentStore.validKey(key);
        long t0 = System.nanoTime();
        URI uri = URI.create(baseUrl + "/upload/storage/v1/b/" + enc(bucket) + "/o?uploadType=media&name=" + enc(key));
        HttpResponse<byte[]> r = send(() -> HttpRequest.newBuilder(uri)
                .header("Content-Type", contentType == null ? "application/octet-stream" : contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)));
        if (r.statusCode() / 100 != 2) throw fail("upload", key, r);
        log.info("gcs put key={} bytes={} ms={}", key, bytes.length, ms(t0));
    }

    @Override
    public byte[] read(String key) throws IOException {
        DocumentStore.validKey(key);
        long t0 = System.nanoTime();
        URI uri = URI.create(objectUrl(key) + "?alt=media");
        HttpResponse<byte[]> r = send(() -> HttpRequest.newBuilder(uri).GET());
        if (r.statusCode() == 404) throw new NoSuchFileException("gs://" + bucket + "/" + key);
        if (r.statusCode() != 200) throw fail("download", key, r);
        log.info("gcs read key={} bytes={} ms={}", key, r.body().length, ms(t0));
        return r.body();
    }

    @Override
    public boolean exists(String key) throws IOException {
        DocumentStore.validKey(key);
        long t0 = System.nanoTime();
        URI uri = URI.create(objectUrl(key));
        HttpResponse<byte[]> r = send(() -> HttpRequest.newBuilder(uri).GET());
        if (r.statusCode() == 404) { log.debug("gcs exists key={} false ms={}", key, ms(t0)); return false; }
        if (r.statusCode() != 200) throw fail("metadata", key, r);
        log.debug("gcs exists key={} true ms={}", key, ms(t0));
        return true;
    }

    @Override
    public void delete(String key) throws IOException {
        DocumentStore.validKey(key);
        long t0 = System.nanoTime();
        URI uri = URI.create(objectUrl(key));
        HttpResponse<byte[]> r = send(() -> HttpRequest.newBuilder(uri).DELETE());
        if (r.statusCode() != 404 && r.statusCode() / 100 != 2) throw fail("delete", key, r);
        log.info("gcs delete key={} status={} ms={}", key, r.statusCode(), ms(t0));
    }

    private String objectUrl(String key) { return baseUrl + "/storage/v1/b/" + enc(bucket) + "/o/" + enc(key); }

    /** Sends with the bearer token; on 401 the cached token is dropped and the request retried once with a fresh one. */
    private HttpResponse<byte[]> send(java.util.function.Supplier<HttpRequest.Builder> req) throws IOException {
        HttpResponse<byte[]> r = sendOnce(req.get(), token(false));
        if (r.statusCode() == 401) r = sendOnce(req.get(), token(true));
        return r;
    }

    private HttpResponse<byte[]> sendOnce(HttpRequest.Builder b, String bearer) throws IOException {
        try {
            return http.send(b.timeout(TIMEOUT).header("Authorization", "Bearer " + bearer).build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted talking to Cloud Storage", e);
        }
    }

    /** Cached service-account token; refreshed when within {@link #REFRESH_MARGIN} of expiry (or when forced after a 401). */
    synchronized String token(boolean forceRefresh) throws IOException {
        Instant now = clock.instant();
        if (!forceRefresh && token != null && now.isBefore(tokenExpiry.minus(REFRESH_MARGIN))) return token;
        HttpResponse<String> r;
        try {
            r = http.send(HttpRequest.newBuilder(URI.create(tokenUrl)).timeout(Duration.ofSeconds(10))
                    .header("Metadata-Flavor", "Google").GET().build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted fetching GCS access token", e);
        } catch (IOException e) {
            throw new IOException("could not fetch GCS access token from the metadata server: " + e.getMessage(), e);
        }
        if (r.statusCode() != 200) throw new IOException("could not fetch GCS access token: metadata server returned HTTP " + r.statusCode());
        JsonNode j = om.readTree(r.body());
        String t = j.path("access_token").asText(null);
        if (t == null || t.isBlank()) throw new IOException("could not fetch GCS access token: no access_token in metadata response");
        token = t;
        tokenExpiry = now.plusSeconds(Math.max(0, j.path("expires_in").asLong(0)));
        log.info("gcs access token refreshed, expires in {} s", j.path("expires_in").asLong(0));
        return token;
    }

    private IOException fail(String op, String key, HttpResponse<byte[]> r) {
        String body = new String(r.body() == null ? new byte[0] : r.body(), StandardCharsets.UTF_8);
        String msg = body;
        try { JsonNode j = om.readTree(body); if (j.path("error").path("message").isTextual()) msg = j.path("error").path("message").asText(); }
        catch (Exception ignored) { /* not JSON */ }
        if (msg.length() > 200) msg = msg.substring(0, 200) + "...";
        log.warn("gcs {} key={} failed: HTTP {}", op, key, r.statusCode());
        return new IOException("Cloud Storage " + op + " of " + key + " failed: HTTP " + r.statusCode() + (msg.isBlank() ? "" : " " + msg));
    }

    static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"); }
    private static String stripSlash(String s) { return s.endsWith("/") ? s.substring(0, s.length() - 1) : s; }
    private static long ms(long t0) { return (System.nanoTime() - t0) / 1_000_000; }
}
