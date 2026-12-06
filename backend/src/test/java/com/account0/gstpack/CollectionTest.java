package com.account0.gstpack;

import com.account0.fixtures.FixtureGenerator;
import com.account0.zer0.FakeInbox0;
import com.account0.zer0.FakeZer0;
import com.account0.zer0.Zer0ModeTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.*;

import static com.account0.gstpack.PackFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * C17 "Collect month" end to end: fake Zer0 (token exchange), fake inbox0 MCP server (2 mailboxes, paging, Sent
 * mail, an HTML-receipt body candidate, a byte-identical resend, a re-sent invoice with other bytes, a proforma) and
 * the fake LLM transport (canned extraction per document).
 */
class CollectionTest extends Zer0ModeTestBase {
    static final String OUR = FixtureGenerator.OUR_NAME, OURG = FixtureGenerator.OUR_GSTIN, BUYER = FixtureGenerator.BUYER_GSTIN, VENDOR = FixtureGenerator.VENDOR_GSTIN;
    static final FakeZer0.Person EDITOR = new FakeZer0.Person("u_gate", "gate@acme.test", "Gate", "acme", "editor");
    static final String T = "tools@acme.test", A = "admin@acme.test";

    String admin;

    @BeforeEach void setUp() throws Exception {
        fakeLlm.responder = PackFixtures.RESPONDER;
        INBOX0.findDelayMs = 0;
        admin = signIn("u_admin_c", "acme", "admin");
        assertThat(call("PUT", "/api/company", admin, om.writeValueAsString(Map.of("legal_name", OUR, "gstin", OURG))).statusCode()).isEqualTo(200);
    }

    static FakeInbox0.Attachment pdfAtt(String id, String name, byte[] b) { return new FakeInbox0.Attachment(id, name, "application/pdf", b); }
    static FakeInbox0.Email email(String mb, String id, String date, String hint, String subject, List<FakeInbox0.Attachment> atts, byte[] body) {
        return new FakeInbox0.Email(mb, id, date, hint.equals("sent") ? mb : "billing@vendor.test", subject, hint, atts, body);
    }

    long llmCalls() { return fakeLlm.requests.stream().filter(r -> "extraction".equals(r.purpose())).count(); }

    JsonNode awaitRun(long runId, String cookie) throws Exception {
        for (int i = 0; i < 300; i++) {
            JsonNode r = json(call("GET", "/api/gst-pack/collections/" + runId, cookie, null));
            if (!"RUNNING".equals(r.path("status").asText())) return r;
            Thread.sleep(100);
        }
        throw new AssertionError("run " + runId + " did not finish");
    }

    /** The gate's month: 2 mailboxes, 6 emails over 2 pages, 6 document parts. */
    void novemberFixtures() {
        String vendorJson = inv().sup("Nimbus Hosting Solutions Private Limited", VENDOR).rec(OUR, OURG).no("NHS/2026/0300").date("2026-11-08")
                .amounts("50000.00", null, null, "9000.00", "59000.00").json();
        byte[] a1 = canned(pdf("gmail-vendor"), vendorJson);
        byte[] a2 = canned(pdf("gmail-sale"), inv().sup("Unlisted Seller", null).rec("Customer X Pvt Ltd", BUYER).no("ACW/26-27/031").date("2026-11-12")
                .amounts("20000.00", "1800.00", "1800.00", null, "23600.00").json());
        byte[] a3 = canned(pdf("gmail-proforma"), inv().kind("PROFORMA_INVOICE").sup("Nimbus Hosting Solutions Private Limited", VENDOR).rec(OUR, OURG).no("PI-9").date("2026-11-02")
                .amounts("100.00", null, null, "18.00", "118.00").json());
        byte[] body = canned(pdf("gmail-receipt-body"), inv().sup("Cloudly Inc", null).supCountry("USA").rec(OUR, null).cur("USD").no("CLD-1101").date(null)
                .role("RECIPIENT", 0.9).amounts("120.00", null, null, null, "120.00").json());
        byte[] a7 = canned(pdf("gmail-vendor-resend-other-bytes"), vendorJson.replace("NHS/2026/0300", "NHS-2026-300"));
        INBOX0.emails.put("2026-11", List.of(
                email(T, "m1", "2026-11-08T09:00:00+05:30", "received", "Invoice NHS/2026/0300", List.of(pdfAtt("p1", "NHS-0300.pdf", a1)), null),
                email(T, "m2", "2026-11-12T11:00:00+05:30", "sent", "Invoice ACW/26-27/031", List.of(pdfAtt("p1", "ACW-031.pdf", a2)), null),
                email(T, "m3", "2026-11-02T08:00:00+05:30", "received", "Proforma PI-9", List.of(pdfAtt("p2", "PI-9.pdf", a3)), null),
                email(T, "m4", "2026-11-20T10:00:00+05:30", "received", "Your Cloudly receipt", List.of(), body),
                email(A, "m6", "2026-11-09T09:00:00+05:30", "received", "Fwd: Invoice NHS/2026/0300", List.of(pdfAtt("p1", "NHS-0300.pdf", a1)), null),
                email(A, "m7", "2026-11-10T09:00:00+05:30", "received", "Invoice NHS-2026-300 (copy)", List.of(pdfAtt("p3", "NHS-copy.pdf", a7)), null)));
    }

    @SuppressWarnings("unchecked")
    @Test void collectMonthViaMcpThenRerunFetchesNothing() throws Exception {
        novemberFixtures();
        long llm0 = llmCalls();
        int finds0 = INBOX0.findCalls.get(), fetch0 = INBOX0.documentFetches.get();

        JsonNode r = tool(ZER0.identity(EDITOR), "collect_month", Map.of("month", "2026-11", "wait_seconds", 30));
        assertThat(r.path("isError").asBoolean()).as(r.toString()).isFalse();
        JsonNode sc = r.path("structuredContent");
        assertThat(sc.path("status").asText()).isEqualTo("DONE");
        JsonNode c = sc.path("counters");
        assertThat(c.path("mailboxesTotal").asInt()).isEqualTo(2);
        assertThat(c.path("mailboxesSearched").asInt()).isEqualTo(2);
        assertThat(c.path("emailsFound").asInt()).isEqualTo(6);
        assertThat(c.path("docsFetched").asInt()).isEqualTo(6);
        assertThat(c.path("docsSkippedKnown").asInt()).isZero();
        assertThat(c.path("invoicesExtracted").asInt()).isEqualTo(3);
        assertThat(c.path("skippedNonInvoice").asInt()).isEqualTo(1);
        assertThat(c.path("duplicates").asInt()).isEqualTo(2);
        assertThat(c.path("failed").asInt()).isZero();
        assertThat(c.path("notFetchedLimit").asInt()).isZero();
        assertThat(sc.path("message").asText()).isEqualTo("Found 6 emails in 2 mailboxes; 3 invoices (2 In, 1 Out), 1 skipped, 2 duplicates");
        assertThat(sc.path("url").asText()).isEqualTo(PUBLIC_URL + "/gst-pack?period=2026-11");
        assertThat(INBOX0.findCalls.get() - finds0).isEqualTo(2);            // 6 candidates, page size 4
        assertThat(INBOX0.documentFetches.get() - fetch0).isEqualTo(6);
        assertThat(llmCalls() - llm0).isEqualTo(5);                           // the byte-identical resend is never extracted
        assertThat(INBOX0.refusals.get()).isZero();                           // every inbox0 call carried a valid act/scope identity

        // month view: GMAIL sources with mailbox + email link; Sent mail → Out by MAILBOX; body receipt filed by email date
        String viewer = signIn("u_view_c", "acme", "viewer");
        JsonNode v = json(call("GET", "/api/gst-pack/2026-11", viewer, null));
        // m1/m6 (same bytes) and m7 (other bytes, same invoice) race: the first one extracted is the row, the others its sources
        JsonNode vendor = findAny(v.path("in"), "invoiceNo", "NHS/2026/0300", "NHS-2026-300");
        assertThat(vendor.path("sources").size()).isEqualTo(3);
        Set<String> mailboxes = new HashSet<>();
        for (JsonNode s : vendor.path("sources")) {
            assertThat(s.path("kind").asText()).isEqualTo("GMAIL");
            assertThat(s.path("emailLink").asText()).startsWith("https://mail.google.com/mail/u/?authuser=");
            assertThat(s.path("emailDate").asText()).startsWith("2026-11-");
            assertThat(s.path("subject").asText()).isNotBlank();
            assertThat(s.path("collectedAt").asText()).isNotBlank();
            mailboxes.add(s.path("mailbox").asText());
        }
        assertThat(mailboxes).containsExactlyInAnyOrder(T, A);
        JsonNode sale = find(v.path("out"), "invoiceNo", "ACW/26-27/031");
        assertThat(sale.path("directionSource").asText()).isEqualTo("MAILBOX");
        assertThat(sale.path("flags").toString()).contains("DIRECTION_MAILBOX");
        JsonNode receipt = find(v.path("in"), "invoiceNo", "CLD-1101");
        assertThat(receipt.path("periodSource").asText()).isEqualTo("EMAIL_DATE");
        assertThat(receipt.path("filename").asText()).isEqualTo("receipt-m4.pdf");
        assertThat(v.path("skipped").size()).isEqualTo(1);
        assertThat(v.path("stubs").path("collect").asBoolean(true)).isFalse();
        JsonNode latest = v.path("latestCollection");
        assertThat(latest.path("id").asLong()).isEqualTo(sc.path("runId").asLong());
        assertThat(latest.path("trigger").asText()).isEqualTo("MCP");
        assertThat(latest.path("status").asText()).isEqualTo("DONE");
        assertThat(latest.path("finishedAt").asText()).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM gst_pack_source WHERE kind='GMAIL' AND collection_run_id=? AND direction_hint IS NOT NULL",
                Integer.class, sc.path("runId").asLong())).isEqualTo(6);

        // month_summary equals the month view
        JsonNode ms = tool(ZER0.identity(EDITOR), "month_summary", Map.of("month", "2026-11")).path("structuredContent");
        assertThat(ms.path("in").path("totals")).isEqualTo(v.path("totals").path("in"));
        assertThat(ms.path("out").path("totals")).isEqualTo(v.path("totals").path("out"));
        assertThat(ms.path("gstSummary")).isEqualTo(v.path("gstSummary"));
        assertThat(ms.path("in").path("count").asInt()).isEqualTo(2);
        assertThat(ms.path("out").path("count").asInt()).isEqualTo(1);
        assertThat(ms.path("skipped").asInt()).isEqualTo(1);
        assertThat(ms.path("latestCollection").path("status").asText()).isEqualTo("DONE");
        assertThat(ms.path("latestCollection").path("counters").path("invoicesExtracted").asInt()).isEqualTo(3);

        // re-run from the UI: everything is already collected → 0 fetched, 0 LLM calls
        long llm1 = llmCalls();
        int fetch1 = INBOX0.documentFetches.get();
        String editor = signIn("u_gate", "acme", "editor");
        HttpResponse<String> start = call("POST", "/api/gst-pack/2026-11/collect", editor, null);
        assertThat(start.statusCode()).as(start.body()).isEqualTo(200);
        JsonNode run = awaitRun(json(start).path("runId").asLong(), editor);
        assertThat(run.path("status").asText()).isEqualTo("DONE");
        assertThat(run.path("trigger").asText()).isEqualTo("UI");
        assertThat(run.path("docsFetched").asInt()).isZero();
        assertThat(run.path("docsSkippedKnown").asInt()).isEqualTo(6);
        assertThat(run.path("emailsFound").asInt()).isEqualTo(6);
        assertThat(run.path("message").asText()).isEqualTo("Found 6 emails in 2 mailboxes; 0 invoices (0 In, 0 Out), 0 skipped, 0 duplicates; 6 already collected");
        assertThat(INBOX0.documentFetches.get()).isEqualTo(fetch1);
        assertThat(llmCalls()).isEqualTo(llm1);
        for (String k : List.of("id", "period", "trigger", "status", "mailboxesTotal", "mailboxesSearched", "emailsFound", "docsFetched", "docsSkippedKnown",
                "invoicesExtracted", "skippedNonInvoice", "duplicates", "failed", "notFetchedLimit", "message", "startedAt", "finishedAt"))
            assertThat(run.has(k)).as(k).isTrue();
    }

    @Test void linkDisabledFailsWithZer0ReasonAndFetchesNothing() throws Exception {
        INBOX0.emails.put("2026-10", List.of(email(T, "o1", "2026-10-05T09:00:00+05:30", "received", "Invoice", List.of(pdfAtt("p1", "o1.pdf", pdf("oct"))), null)));
        ZER0.linkEnabled = false;
        int finds = INBOX0.findCalls.get(), fetches = INBOX0.documentFetches.get();
        long llm = llmCalls();
        JsonNode r = tool(ZER0.identity(EDITOR), "collect_month", Map.of("month", "October 2026", "wait_seconds", 0));
        String reason = String.format(FakeZer0.LINK_REASON_FMT, "acme");
        assertThat(r.path("isError").asBoolean()).isTrue();
        assertThat(r.path("content").path(0).path("text").asText()).isEqualTo(reason);
        assertThat(r.path("structuredContent").path("status").asText()).isEqualTo("FAILED");
        assertThat(r.path("structuredContent").path("counters").path("docsFetched").asInt()).isZero();
        assertThat(INBOX0.findCalls.get()).isEqualTo(finds);
        assertThat(INBOX0.documentFetches.get()).isEqualTo(fetches);
        assertThat(llmCalls()).isEqualTo(llm);
        Map<String, Object> row = jdbc.queryForMap("SELECT status, message, docs_fetched FROM gst_collection_run WHERE period='2026-10' ORDER BY id DESC LIMIT 1");
        assertThat(row).containsEntry("status", "FAILED").containsEntry("message", reason).containsEntry("docs_fetched", 0);
    }

    @Test void limitThenRerunContinues() throws Exception {
        List<FakeInbox0.Attachment> atts = new ArrayList<>();
        for (int i = 0; i < 10; i++)
            atts.add(pdfAtt("q" + i, "quote-" + i + ".pdf", canned(pdf("quote-" + i), inv().kind("QUOTATION").sup("Vendor " + i, null).rec(OUR, OURG).no("Q-" + i).date("2026-08-03").amounts("1.00", null, null, null, "1.00").json())));
        INBOX0.emails.put("2026-08", List.of(email(T, "q", "2026-08-03T09:00:00+05:30", "received", "Quotes", atts, null)));
        String editor = signIn("u_gate", "acme", "editor");
        JsonNode first = awaitRun(json(call("POST", "/api/gst-pack/2026-08/collect", editor, null)).path("runId").asLong(), editor);
        assertThat(first.path("docsFetched").asInt()).isEqualTo(8);                  // ACCOUNT0_COLLECT_MAX_DOCS = 8 in this context
        assertThat(first.path("notFetchedLimit").asInt()).isEqualTo(2);
        assertThat(first.path("skippedNonInvoice").asInt()).isEqualTo(8);
        assertThat(first.path("message").asText()).contains("2 not fetched (limit 8) — run again to continue");
        JsonNode second = awaitRun(json(call("POST", "/api/gst-pack/2026-08/collect", editor, null)).path("runId").asLong(), editor);
        assertThat(second.path("docsFetched").asInt()).isEqualTo(2);
        assertThat(second.path("docsSkippedKnown").asInt()).isEqualTo(8);
        assertThat(second.path("notFetchedLimit").asInt()).isZero();
    }

    @Test void delegationExpiringMidRunInterrupts() throws Exception {
        INBOX0.emails.put("2026-03", List.of(
                email(T, "x1", "2026-03-05T09:00:00+05:30", "received", "Invoice", List.of(pdfAtt("p1", "x1.pdf", pdf("mar-1"))), null),
                email(A, "x2", "2026-03-06T09:00:00+05:30", "received", "Invoice", List.of(pdfAtt("p1", "x2.pdf", pdf("mar-2"))), null)));
        // identities shorter than the 30 s re-exchange margin → every inbox0 call re-exchanges; the 3rd exchange is refused
        ZER0.identityLifetime = 20;
        ZER0.expireDelegationsAfter = ZER0.identityExchanges.get() + 2;
        int fetches = INBOX0.documentFetches.get();
        JsonNode r = tool(ZER0.identity(EDITOR), "collect_month", Map.of("month", "2026-03", "wait_seconds", 30));
        JsonNode sc = r.path("structuredContent");
        assertThat(r.path("isError").asBoolean()).isFalse();
        assertThat(sc.path("status").asText()).isEqualTo("INTERRUPTED");
        assertThat(sc.path("message").asText()).startsWith("Authorization expired — click Collect month again. Found 2 emails in 2 mailboxes;");
        assertThat(sc.path("counters").path("emailsFound").asInt()).isEqualTo(2);
        assertThat(sc.path("counters").path("docsFetched").asInt()).isZero();
        assertThat(INBOX0.documentFetches.get()).isEqualTo(fetches);
    }

    @Test void mailboxErrorIsReportedAndOthersContinue() throws Exception {
        byte[] b = canned(pdf("sep-vendor"), inv().sup("Nimbus Hosting Solutions Private Limited", VENDOR).rec(OUR, OURG).no("NHS/2026/0900").date("2026-09-04")
                .amounts("1000.00", null, null, "180.00", "1180.00").json());
        INBOX0.emails.put("2026-09", List.of(email(T, "s1", "2026-09-04T09:00:00+05:30", "received", "Invoice", List.of(pdfAtt("p1", "s1.pdf", b)), null)));
        INBOX0.mailboxErrors.put("2026-09", Map.of(A, "needs_reconnect"));
        JsonNode sc = tool(ZER0.identity(EDITOR), "collect_month", Map.of("month", "2026-09", "wait_seconds", 30)).path("structuredContent");
        assertThat(sc.path("status").asText()).isEqualTo("DONE");
        assertThat(sc.path("counters").path("mailboxesTotal").asInt()).isEqualTo(2);
        assertThat(sc.path("counters").path("mailboxesSearched").asInt()).isEqualTo(1);
        assertThat(sc.path("counters").path("invoicesExtracted").asInt()).isEqualTo(1);
        assertThat(sc.path("message").asText()).isEqualTo("Found 1 email in 1 mailbox; 1 invoice (1 In, 0 Out), 0 skipped, 0 duplicates; admin@acme.test: needs reconnecting in inbox0 (not searched)");
    }

    @Test void oneRunningRunPerMonth() throws Exception {
        INBOX0.emails.put("2026-05", List.of());
        INBOX0.findDelayMs = 1500;
        String editor = signIn("u_gate", "acme", "editor");
        long a = json(call("POST", "/api/gst-pack/2026-05/collect", editor, null)).path("runId").asLong();
        long b = json(call("POST", "/api/gst-pack/2026-05/collect", editor, null)).path("runId").asLong();
        assertThat(b).isEqualTo(a);
        JsonNode done = awaitRun(a, editor);
        INBOX0.findDelayMs = 0;
        assertThat(done.path("status").asText()).isEqualTo("DONE");
        assertThat(done.path("message").asText()).isEqualTo("Found 0 emails in 2 mailboxes; 0 invoices (0 In, 0 Out), 0 skipped, 0 duplicates");
        long c = json(call("POST", "/api/gst-pack/2026-05/collect", editor, null)).path("runId").asLong();
        assertThat(c).isNotEqualTo(a);
        awaitRun(c, editor);
    }

    @Test void collectRefusals() throws Exception {
        assertThat(call("POST", "/api/gst-pack/2026-11/collect", null, null).statusCode()).isEqualTo(401);
        String editor = signIn("u_gate", "acme", "editor");
        assertThat(call("POST", "/api/gst-pack/2026-13/collect", editor, null).statusCode()).isEqualTo(400);
        assertThat(call("GET", "/api/gst-pack/collections/999999", editor, null).statusCode()).isEqualTo(404);
        // another tenant cannot read acme's runs
        INBOX0.emails.put("2026-04", List.of());
        long run = json(call("POST", "/api/gst-pack/2026-04/collect", editor, null)).path("runId").asLong();
        awaitRun(run, editor);
        String other = signIn("u_tenant2", "tenant-two", "admin");
        assertThat(call("GET", "/api/gst-pack/collections/" + run, other, null).statusCode()).isEqualTo(404);
    }

    static JsonNode findAny(JsonNode list, String field, String... values) {
        for (JsonNode n : list) if (Arrays.asList(values).contains(n.path(field).asText())) return n;
        throw new AssertionError(Arrays.toString(values) + " not in " + list);
    }

    static JsonNode find(JsonNode list, String field, String value) {
        for (JsonNode n : list) if (value.equals(n.path(field).asText())) return n;
        throw new AssertionError(value + " not in " + list);
    }
}
