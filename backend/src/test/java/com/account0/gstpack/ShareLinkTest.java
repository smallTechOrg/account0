package com.account0.gstpack;

import com.account0.TestSupport;
import com.account0.common.AppClock;
import com.account0.common.Timestamps;
import com.account0.fixtures.FixtureGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.account0.gstpack.PackFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/** C20 CA share links in local mode: create → public view / ZIP / document, access log, revoke, expiry, validation, rate limit. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestSupport.FakeLlmConfig.class)
class ShareLinkTest {
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { TestSupport.freshDb(r); }
    @Autowired TestRestTemplate rest;
    @Autowired TestSupport.FakeTransport fake;
    @Autowired JdbcTemplate jdbc;
    @Autowired AppClock clock;
    @Autowired com.account0.documents.DocumentService docs;
    @LocalServerPort int port;

    static final String OUR = FixtureGenerator.OUR_NAME, OURG = FixtureGenerator.OUR_GSTIN, BUYER = FixtureGenerator.BUYER_GSTIN, VENDOR = FixtureGenerator.VENDOR_GSTIN;
    static final String MAILBOX = "ca-secret-mailbox@acme.test", EMAIL_LINK = "https://mail.google.com/mail/u/0/#all/18c0ffee", FROM = "billing@vendor-secret.test",
            SUBJECT = "Your November invoice from Nimbus";
    final ObjectMapper om = new ObjectMapper();
    final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    static boolean seeded;
    static String period = "2026-11";
    static long inId, outId, skippedId, octId;

    @BeforeEach void seed() throws Exception {
        if (seeded) return;
        fake.responder = PackFixtures.RESPONDER;
        rest.exchange("/api/company", HttpMethod.PUT, new HttpEntity<>(Map.of("legal_name", OUR, "gstin", OURG)), Map.class);
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("in.pdf", canned(pdf("CA-IN"), inv().sup("Nimbus Hosting Solutions Private Limited", VENDOR).rec(OUR, OURG).no("NHS/2026/0201").date("2026-11-08")
                .amounts("50000.00", null, null, "9000.00", "59000.00").json()));
        files.put("out.pdf", canned(pdf("CA-OUT"), inv().sup(OUR, OURG).rec("Bangalore Buyer Pvt Ltd", BUYER).no("ACW/26-27/101").date("2026-11-20")
                .amounts("100000.00", null, null, "18000.00", "118000.00").json()));
        files.put("proforma.pdf", canned(pdf("CA-PI"), inv().kind("PROFORMA_INVOICE").sup("Nimbus Hosting Solutions Private Limited", VENDOR).rec(OUR, OURG).no("PI-9")
                .date("2026-11-02").amounts("100.00", null, null, "18.00", "118.00").json()));
        files.put("oct.pdf", canned(pdf("CA-OCT"), inv().sup("Nimbus Hosting Solutions Private Limited", VENDOR).rec(OUR, OURG).no("NHS/2026/0150").date("2026-10-28")
                .amounts("2000.00", null, null, "360.00", "2360.00").json()));
        Map<String, Object> up = upload(rest, period, files);
        awaitBatch(rest, up.get("batchId"));
        Map<String, Object> v = month(rest, period);
        inId = l(byInvoiceNo(v, "in", "NHS/2026/0201").get("id"));
        outId = l(byInvoiceNo(v, "out", "ACW/26-27/101").get("id"));
        skippedId = l(list(v, "skipped").get(0).get("id"));
        octId = l(list(month(rest, "2026-10"), "in").get(0).get("id"));
        // a Gmail source with a mailbox address, email link, subject and from-address on the In row
        jdbc.update("""
                INSERT INTO gst_pack_source(tenant_id, item_id, kind, mailbox, message_id, attachment_id, email_link, email_date, email_subject, email_from,
                  collected_at, fetch_source) VALUES (1,?,'GMAIL',?,'msg-1','att-1',?,'2026-11-08T09:00:00Z',?,?,'2026-11-09T10:00:00Z','attachment')""",
                inId, MAILBOX, EMAIL_LINK, SUBJECT, FROM);
        seeded = true;
    }

    String base() { return "http://127.0.0.1:" + port; }

    HttpResponse<byte[]> get(String path, String xff, String ua) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + path)).GET();
        if (xff != null) b.header("X-Forwarded-For", xff);
        if (ua != null) b.header("User-Agent", ua);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    HttpResponse<String> post(String path, String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base() + path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json == null ? "" : json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    JsonNode json(HttpResponse<?> r) throws Exception {
        return om.readTree(r.body() instanceof byte[] b ? new String(b, java.nio.charset.StandardCharsets.UTF_8) : r.body().toString());
    }

    static void assertCaHeaders(HttpResponse<?> r) {
        assertThat(r.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(r.headers().firstValue("Referrer-Policy")).hasValue("no-referrer");
        assertThat(r.headers().firstValue("X-Robots-Tag")).hasValue("noindex");
    }

    record Created(long id, String token, JsonNode body) {}

    Created create(String body) throws Exception {
        HttpResponse<String> r = post("/api/gst-pack/" + period + "/share-links", body);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        JsonNode j = json(r);
        String url = j.path("url").asText();
        assertThat(url).startsWith("http://127.0.0.1:3710/ca/");
        return new Created(j.path("id").asLong(), url.substring(url.lastIndexOf('/') + 1), j);
    }

    JsonNode linkRow(long id) throws Exception {
        for (JsonNode n : json(get("/api/gst-pack/" + period + "/share-links", null, null))) if (n.path("id").asLong() == id) return n;
        throw new AssertionError("link " + id + " not listed");
    }

    static List<String> zipEntries(byte[] zip) throws Exception {
        List<String> names = new ArrayList<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) { ZipEntry e; while ((e = z.getNextEntry()) != null) names.add(e.getName()); }
        return names;
    }

    @Test void createViewZipDocumentAndAccessLog() throws Exception {
        Created c = create("{\"label\":\"Ravi (CA)\",\"expiresInDays\":7}");
        assertThat(c.body().path("label").asText()).isEqualTo("Ravi (CA)");
        assertThat(c.body().path("status").asText()).isEqualTo("ACTIVE");
        assertThat(c.token()).matches("[A-Za-z0-9_-]{43}");
        Instant exp = Instant.parse(c.body().path("expiresAt").asText());
        assertThat(Duration.between(clock.now(), exp).toHours()).isBetween(7 * 24L - 1, 7 * 24L);
        // only the hash is stored; the token is never audited
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM ca_share_link WHERE id=?", c.id());
        assertThat(row.get("token_hash")).isEqualTo(ShareLinkService.hash(c.token()));
        assertThat(row.get("created_by")).isEqualTo("local");
        assertThat(row.get("period")).isEqualTo(period);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action='ca_link_create' AND entity_id=?", Integer.class, String.valueOf(c.id()))).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE COALESCE(note,'') || COALESCE(new_value,'') || COALESCE(old_value,'') LIKE ?", Integer.class,
                "%" + c.token() + "%")).isZero();

        // owner view (sanity: the mailbox is there for the owner)
        HttpResponse<byte[]> ownerR = get("/api/gst-pack/" + period, null, null);
        JsonNode owner = json(ownerR);
        assertThat(new String(ownerR.body())).contains(MAILBOX);

        // public view
        String longUa = "Mozilla/5.0 " + "x".repeat(400);
        HttpResponse<byte[]> vr = get("/api/ca/" + c.token(), "203.0.113.7, 10.0.0.1", longUa);
        assertThat(vr.statusCode()).isEqualTo(200);
        assertCaHeaders(vr);
        String raw = new String(vr.body());
        assertThat(raw).doesNotContain(MAILBOX).doesNotContain("acme.test").doesNotContain("mail.google.com").doesNotContain(FROM).doesNotContain(SUBJECT)
                .doesNotContain("mailbox").doesNotContain("emailLink");
        JsonNode v = json(vr);
        assertThat(v.path("period").asText()).isEqualTo(period);
        assertThat(v.path("company").path("legalName").asText()).isEqualTo(OUR);
        assertThat(v.path("company").path("gstin").asText()).isEqualTo(OURG);
        assertThat(v.path("link").path("label").asText()).isEqualTo("Ravi (CA)");
        assertThat(v.path("link").path("expiresAt").asText()).isEqualTo(c.body().path("expiresAt").asText());
        assertThat(v.path("totals")).isEqualTo(owner.path("totals"));
        for (String k : List.of("paidPaise", "collectedPaise", "differencePaise", "rcm", "missingInr"))
            assertThat(v.path("gstSummary").path(k)).as(k).isEqualTo(owner.path("gstSummary").path(k));
        assertThat(v.has("needsDirection")).isFalse();
        assertThat(v.has("skipped")).isFalse();
        assertThat(v.path("in")).hasSize(1);
        assertThat(v.path("out")).hasSize(1);
        JsonNode inRow = v.path("in").get(0);
        assertThat(inRow.path("id").asLong()).isEqualTo(inId);
        assertThat(inRow.path("invoiceNo").asText()).isEqualTo("NHS/2026/0201");
        assertThat(inRow.path("totalPaise").asLong()).isEqualTo(5900000);
        for (String k : List.of("invoiceId", "invoiceStatus", "documentId", "filename")) assertThat(inRow.has(k)).as(k).isFalse();
        assertThat(inRow.path("documentUrl").asText()).isEqualTo("/api/ca/" + c.token() + "/items/" + inId + "/document");
        List<String> labels = new ArrayList<>();
        for (JsonNode s : inRow.path("sources")) {
            labels.add(s.path("label").asText());
            for (String k : List.of("mailbox", "emailLink", "subject", "uploadedBy", "from", "emailFrom")) assertThat(s.has(k)).as(k).isFalse();
        }
        assertThat(labels).containsExactlyInAnyOrder("Manual", "Gmail");

        // ZIP = the owner's ZIP (same entries, same filename header)
        HttpResponse<byte[]> oz = get("/api/gst-pack/" + period + "/zip", null, null);
        HttpResponse<byte[]> cz = get("/api/ca/" + c.token() + "/zip", "203.0.113.7", "CA-Zip-Agent");
        assertThat(cz.statusCode()).isEqualTo(200);
        assertCaHeaders(cz);
        assertThat(cz.headers().firstValue("Content-Disposition")).isEqualTo(oz.headers().firstValue("Content-Disposition"));
        assertThat(zipEntries(cz.body())).isEqualTo(zipEntries(oz.body())).contains("summary.xlsx").anyMatch(n -> n.startsWith("In/")).anyMatch(n -> n.startsWith("Out/"));

        // a row's original file; not for skipped rows, other months, unknown ids or junk
        HttpResponse<byte[]> d = get("/api/ca/" + c.token() + "/items/" + inId + "/document", "  198.51.100.20 ", "CA-Doc-Agent");
        assertThat(d.statusCode()).isEqualTo(200);
        assertCaHeaders(d);
        long inDoc = jdbc.queryForObject("SELECT document_id FROM gst_pack_item WHERE id=?", Long.class, inId);
        assertThat(d.body()).isEqualTo(docs.bytes(inDoc));
        assertThat(d.headers().firstValue("Content-Type").orElse("")).startsWith("application/pdf");
        assertThat(get("/api/ca/" + c.token() + "/items/" + outId + "/document", null, null).statusCode()).isEqualTo(200);
        for (String bad : List.of(String.valueOf(skippedId), String.valueOf(octId), "99999999", "abc")) {
            HttpResponse<byte[]> nf = get("/api/ca/" + c.token() + "/items/" + bad + "/document", null, null);
            assertThat(nf.statusCode()).as(bad).isEqualTo(404);
            assertCaHeaders(nf);
        }

        // access log: VIEW, DOWNLOAD, DOCUMENT, DOCUMENT (out row) — newest first; 404s not logged
        JsonNode lr = linkRow(c.id());
        assertThat(lr.path("accessCount").asInt()).isEqualTo(4);
        assertThat(lr.path("createdBy").asText()).isEqualTo("local");
        assertThat(lr.path("status").asText()).isEqualTo("ACTIVE");
        JsonNode acc = lr.path("accesses");
        assertThat(acc.get(0).path("action").asText()).isEqualTo("DOCUMENT");
        assertThat(acc.get(1).path("action").asText()).isEqualTo("DOCUMENT");
        assertThat(acc.get(1).path("ip").asText()).isEqualTo("198.51.100.20");
        assertThat(acc.get(1).path("userAgent").asText()).isEqualTo("CA-Doc-Agent");
        assertThat(acc.get(2).path("action").asText()).isEqualTo("DOWNLOAD");
        assertThat(acc.get(2).path("userAgent").asText()).isEqualTo("CA-Zip-Agent");
        assertThat(acc.get(3).path("action").asText()).isEqualTo("VIEW");
        assertThat(acc.get(3).path("ip").asText()).isEqualTo("203.0.113.7");
        assertThat(acc.get(3).path("userAgent").asText()).hasSize(300).isEqualTo(longUa.substring(0, 300));
        assertThat(acc.get(0).path("ip").asText()).isEqualTo("127.0.0.1");   // no X-Forwarded-For → connection address
    }

    @Test void anotherTenantsItemIdIs404() throws Exception {
        Created c = create("{\"label\":\"cross-tenant\"}");
        // tenant B with an INCLUDED In row for the same period whose document file really exists on disk
        long tenantB = jdbc.queryForObject("INSERT INTO tenant(name) VALUES ('ca-tenant-b') RETURNING id", Long.class);
        String storedPath = jdbc.queryForObject("SELECT d.stored_path FROM document d JOIN gst_pack_item i ON i.document_id=d.id WHERE i.id=?", String.class, inId);
        long docB = jdbc.queryForObject("""
                INSERT INTO document(tenant_id, filename, mime, sha256, stored_path, size_bytes, source, status)
                VALUES (?, 'tenant-b.pdf', 'application/pdf', ?, ?, 1, 'UPLOAD', 'NEEDS_REVIEW') RETURNING id""",
                Long.class, tenantB, UUID.randomUUID().toString().replace("-", ""), storedPath);
        long itemB = jdbc.queryForObject("""
                INSERT INTO gst_pack_item(tenant_id, period, direction, direction_source, period_source, status, document_id)
                VALUES (?, ?, 'IN', 'USER', 'INVOICE_DATE', 'INCLUDED', ?) RETURNING id""", Long.class, tenantB, period, docB);
        long before = jdbc.queryForObject("SELECT COUNT(*) FROM ca_share_access WHERE link_id=?", Long.class, c.id());
        HttpResponse<byte[]> r = get("/api/ca/" + c.token() + "/items/" + itemB + "/document", "192.0.2.80", null);
        assertThat(r.statusCode()).isEqualTo(404);
        assertCaHeaders(r);
        assertThat(json(r).path("error").asText()).isEqualTo("not found");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ca_share_access WHERE link_id=?", Long.class, c.id())).isEqualTo(before);
        // the same link still serves its own tenant's row
        assertThat(get("/api/ca/" + c.token() + "/items/" + inId + "/document", "192.0.2.80", null).statusCode()).isEqualTo(200);
    }

    @Test void revokeGivesGoneAndLogsNothing() throws Exception {
        Created c = create("{}");
        assertThat(c.body().path("label").isNull()).isTrue();
        assertThat(Duration.between(clock.now(), Instant.parse(c.body().path("expiresAt").asText())).toDays()).isBetween(29L, 30L);
        assertThat(get("/api/ca/" + c.token(), "192.0.2.50", null).statusCode()).isEqualTo(200);

        HttpResponse<String> rv = post("/api/gst-pack/share-links/" + c.id() + "/revoke", null);
        assertThat(rv.statusCode()).as(rv.body()).isEqualTo(200);
        JsonNode rj = json(rv);
        assertThat(rj.path("status").asText()).isEqualTo("REVOKED");
        assertThat(rj.path("revokedAt").isNull()).isFalse();
        assertThat(rj.path("accessCount").asInt()).isEqualTo(1);
        String revokedAt = rj.path("revokedAt").asText();
        // idempotent: same revokedAt, one audit row
        JsonNode again = json(post("/api/gst-pack/share-links/" + c.id() + "/revoke", null));
        assertThat(again.path("revokedAt").asText()).isEqualTo(revokedAt);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action='ca_link_revoke' AND entity_id=?", Integer.class, String.valueOf(c.id()))).isEqualTo(1);

        for (String p : List.of("", "/zip", "/items/" + inId + "/document")) {
            HttpResponse<byte[]> g = get("/api/ca/" + c.token() + p, "192.0.2.50", "UA");
            assertThat(g.statusCode()).as(p).isEqualTo(410);
            assertCaHeaders(g);
            JsonNode b = json(g);
            assertThat(b.path("error").asText()).isEqualTo("expired");
            assertThat(b.path("company").asText()).isEqualTo(OUR);
            assertThat(new String(g.body())).doesNotContain("NHS/2026/0201");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ca_share_access WHERE link_id=?", Integer.class, c.id())).isEqualTo(1);
        assertThat(linkRow(c.id()).path("status").asText()).isEqualTo("REVOKED");

        assertThat(post("/api/gst-pack/share-links/99999999/revoke", null).statusCode()).isEqualTo(404);
    }

    @Test void unknownTokenIs404AndNotLogged() throws Exception {
        long before = jdbc.queryForObject("SELECT COUNT(*) FROM ca_share_access", Long.class);
        HttpResponse<byte[]> r = get("/api/ca/not-a-real-token-123", "192.0.2.60", null);
        assertThat(r.statusCode()).isEqualTo(404);
        assertCaHeaders(r);
        assertThat(json(r).path("error").asText()).isEqualTo("not found");
        assertThat(get("/api/ca/not-a-real-token-123/zip", "192.0.2.60", null).statusCode()).isEqualTo(404);
        assertThat(get("/api/ca/" + "a".repeat(500), "192.0.2.60", null).statusCode()).isEqualTo(404);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ca_share_access", Long.class)).isEqualTo(before);
    }

    @Test void expiryAtTheBoundaryIsGone() throws Exception {
        String token = "boundary-token-" + UUID.randomUUID();
        Instant now = clock.now();
        long id = jdbc.queryForObject("""
                INSERT INTO ca_share_link(tenant_id, period, token_hash, label, created_by, created_at, expires_at)
                VALUES (1,?,?,'old','local',?,?) RETURNING id""", Long.class, period, ShareLinkService.hash(token),
                Timestamps.format(now.minus(Duration.ofDays(30))), Timestamps.format(now));   // now >= expires_at
        HttpResponse<byte[]> r = get("/api/ca/" + token, "192.0.2.70", null);
        assertThat(r.statusCode()).isEqualTo(410);
        assertThat(json(r).path("error").asText()).isEqualTo("expired");
        assertThat(linkRow(id).path("status").asText()).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ca_share_access WHERE link_id=?", Integer.class, id)).isZero();

        String live = "live-token-" + UUID.randomUUID();
        jdbc.update("INSERT INTO ca_share_link(tenant_id, period, token_hash, created_by, created_at, expires_at) VALUES (1,?,?,'local',?,?)",
                period, ShareLinkService.hash(live), Timestamps.format(now), Timestamps.format(now.plus(Duration.ofMinutes(10))));
        assertThat(get("/api/ca/" + live, "192.0.2.70", null).statusCode()).isEqualTo(200);
    }

    @Test void badInputIs400() throws Exception {
        long before = jdbc.queryForObject("SELECT COUNT(*) FROM ca_share_link", Long.class);
        for (String body : List.of("{\"expiresInDays\":0}", "{\"expiresInDays\":91}", "{\"expiresInDays\":-5}", "{\"expiresInDays\":\"30\"}",
                "{\"expiresInDays\":2.5}", "{\"expiresInDays\":true}", "{\"label\":42}", "{\"label\":\"" + "x".repeat(201) + "\"}")) {
            HttpResponse<String> r = post("/api/gst-pack/" + period + "/share-links", body);
            assertThat(r.statusCode()).as(body).isEqualTo(400);
            assertThat(json(r).path("error").asText()).as(body).isNotBlank();
        }
        assertThat(json(post("/api/gst-pack/" + period + "/share-links", "{\"expiresInDays\":0}")).path("error").asText())
                .isEqualTo("expiresInDays must be an integer from 1 to 90");
        assertThat(post("/api/gst-pack/2026-13/share-links", "{}").statusCode()).isEqualTo(400);
        assertThat(get("/api/gst-pack/nope/share-links", null, null).statusCode()).isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ca_share_link", Long.class)).isEqualTo(before);
        // the boundaries themselves are fine
        assertThat(create("{\"expiresInDays\":1}").body().path("status").asText()).isEqualTo("ACTIVE");
        assertThat(create("{\"expiresInDays\":90,\"label\":\"  \"}").body().path("label").isNull()).isTrue();
    }

    @Test void rateLimitPerClientIp() throws Exception {
        Created c = create("{\"label\":\"rate\"}");
        String ip = "198.51.100.99";
        for (int i = 0; i < CaRateLimiter.LIMIT; i++) {
            HttpResponse<byte[]> r = get("/api/ca/unknown-rate-token", ip + ", 10.1.1.1", null);
            if (r.statusCode() == 429) throw new AssertionError("limited early at request " + (i + 1));
            assertThat(r.statusCode()).isEqualTo(404);
        }
        HttpResponse<byte[]> over = get("/api/ca/" + c.token(), ip, null);
        if (over.statusCode() != 429) {   // the minute rolled over mid-loop: spend the fresh window and retry once
            for (int i = 1; i < CaRateLimiter.LIMIT; i++) get("/api/ca/unknown-rate-token", ip, null);
            over = get("/api/ca/" + c.token(), ip, null);
        }
        assertThat(over.statusCode()).isEqualTo(429);
        assertCaHeaders(over);
        assertThat(json(over).path("error").asText()).isEqualTo("Too many requests");
        // another client is unaffected; the owner API is not rate-limited
        assertThat(get("/api/ca/" + c.token(), "198.51.100.100", null).statusCode()).isEqualTo(200);
        assertThat(get("/api/gst-pack/" + period + "/share-links", ip, null).statusCode()).isEqualTo(200);
    }
}
