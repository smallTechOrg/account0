package com.account0.gstpack;

import com.account0.TestSupport;
import com.account0.common.AppClock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * C21 gap hints through GET /api/gst-pack/{period}: the gate seed (Aug–Nov 2026) plus rule edges seeded in 2025 months.
 * Rows are inserted directly (no extraction); the app clock is fixed at 2026-12-06.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestSupport.FakeLlmConfig.class, GapHintTest.FixedClock.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GapHintTest {
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { TestSupport.freshDb(r); }
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;

    static final Instant NOW = Instant.parse("2026-12-06T06:00:00Z");

    @TestConfiguration
    static class FixedClock {
        @Bean @Primary AppClock fixedAppClock() { return new AppClock(Clock.fixed(NOW, ZoneOffset.UTC), 0, "http://127.0.0.1:3710", "Asia/Kolkata"); }
    }

    /** Direct row seeding: document + invoice draft (unless no invoice) + pack row (+ Gmail body source). */
    static final class Seed {
        final JdbcTemplate jdbc;
        Seed(JdbcTemplate jdbc) { this.jdbc = jdbc; }

        long doc() {
            return jdbc.queryForObject("""
                    INSERT INTO document(tenant_id, filename, mime, sha256, stored_path, size_bytes, source, status)
                    VALUES (1, 'seed.pdf', 'application/pdf', ?, '/nonexistent/seed.pdf', 1, 'UPLOAD', 'NEEDS_REVIEW') RETURNING id""",
                    Long.class, UUID.randomUUID().toString().replace("-", ""));
        }

        long row(String period, String dir, String status, String party, String gstin, String invoiceNo) {
            return row(period, dir, status, party, gstin, invoiceNo, "INVOICE", true);
        }

        long row(String period, String dir, String status, String party, String gstin, String invoiceNo, String docType, boolean withInvoice) {
            long doc = doc();
            Long inv = null;
            if (withInvoice) {
                inv = jdbc.queryForObject("""
                        INSERT INTO invoice(tenant_id, document_id, status, direction, doc_type, invoice_no, invoice_date, period, counterparty_name, counterparty_gstin,
                          taxable_paise, igst_paise, total_paise)
                        VALUES (1, ?, 'DRAFT', ?, ?, ?, ?, ?, ?, ?, 100000, 18000, 118000) RETURNING id""",
                        Long.class, doc, "IN".equals(dir) ? "PURCHASE" : "SALE", docType, invoiceNo, period + "-10", period, party, gstin);
            }
            return jdbc.queryForObject("""
                    INSERT INTO gst_pack_item(tenant_id, period, direction, direction_source, period_source, status, document_id, invoice_id)
                    VALUES (1, ?, ?, 'USER', 'INVOICE_DATE', ?, ?, ?) RETURNING id""", Long.class, period, dir, status, doc, inv);
        }

        long docOf(long itemId) { return jdbc.queryForObject("SELECT document_id FROM gst_pack_item WHERE id=?", Long.class, itemId); }

        void gmailBody(long itemId, String emailDate, String collectedAt) { gmailSource(itemId, docOf(itemId), "body_render", emailDate, collectedAt); }

        void gmailSource(long itemId, long docId, String fetchSource, String emailDate, String collectedAt) {
            jdbc.update("""
                    INSERT INTO gst_pack_source(tenant_id, item_id, kind, mailbox, message_id, attachment_id, email_link, email_date, email_subject, document_id, collected_at, fetch_source)
                    VALUES (1, ?, 'GMAIL', 'tools@acme.test', ?, 'body', 'https://mail.google.com/x', ?, 'Your receipt', ?, ?, ?)""",
                    itemId, "m-" + UUID.randomUUID(), emailDate, docId, collectedAt, fetchSource);
        }

        void run(String period, String status, String startedAt) {
            jdbc.update("INSERT INTO gst_collection_run(tenant_id, period, trigger, status, started_at, finished_at) VALUES (1, ?, 'UI', ?, ?, ?)",
                    period, status, startedAt, startedAt);
        }

        /** The contract's gate seed (scripts/p16/seed-packs.sql). Returns the Notion row id. */
        long gate() {
            for (String p : List.of("2026-08", "2026-09", "2026-10")) row(p, "IN", "INCLUDED", "Cloudly Software Pvt Ltd", null, "CLD-" + p);
            for (String p : List.of("2026-08", "2026-09", "2026-11")) row(p, "IN", "INCLUDED", "Google Cloud India Pvt Ltd", "29AAACG1234A1Z5", "GCI-" + p);
            for (int n = 36; n <= 39; n++) row("2026-10", "OUT", "INCLUDED", "Customer " + n, null, String.format("INV-%04d", n));
            long notion = row("2026-10", "IN", "INCLUDED", "Notion Labs Inc", null, "NOT-1001");
            gmailBody(notion, "2026-09-10T10:00:00Z", "2026-10-20T10:00:00Z");   // 40 days old when collected
            for (int n : new int[]{40, 41, 42, 44, 45, 46}) row("2026-11", "OUT", "INCLUDED", "Customer " + n, null, String.format("INV-%04d", n));
            row("2026-11", "IN", "INCLUDED", "Paperstack LLP", null, "PS-77");
            return notion;
        }
    }

    long notionId;

    @BeforeAll void seed() { notionId = new Seed(jdbc).gate(); }

    @SuppressWarnings("unchecked")
    Map<String, Object> view(String period) {
        ResponseEntity<Map> r = rest.getForEntity("/api/gst-pack/" + period, Map.class);
        assertThat(r.getStatusCode().value()).as(String.valueOf(r.getBody())).isEqualTo(200);
        return r.getBody();
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> hints(String period) { return (List<Map<String, Object>>) view(period).get("hints"); }

    List<Map<String, Object>> hints(String period, String kind) { return hints(period).stream().filter(h -> kind.equals(h.get("kind"))).toList(); }

    @SuppressWarnings("unchecked")
    @Test void gateNovemberShowsExactlyCloudlyAndTheInv0043Gap() {
        List<Map<String, Object>> h = hints("2026-11");
        assertThat(h).extracting(x -> x.get("text")).containsExactly(
                "No invoice from Cloudly Software Pvt Ltd this month (seen Aug, Sep, Oct)",
                "INV-0043 missing between INV-0042 and INV-0044");
        assertThat(h).extracting(x -> x.get("kind")).containsExactly("RECURRING_VENDOR", "SERIES_GAP");
        assertThat(h).extracting(x -> x.get("key")).containsExactly("vendor:cloudly-software-pvt-ltd", "series:inv-:0043-0043");
        assertThat(h.get(0)).containsEntry("party", "Cloudly Software Pvt Ltd").containsEntry("itemId", null);
        assertThat(h.get(1)).containsEntry("party", null).containsEntry("itemId", null);
        Map<String, Object> v = view("2026-11");
        assertThat(v.get("hintsDismissed")).isEqualTo(0);
        assertThat((Map<String, Object>) v.get("stubs")).containsEntry("collect", false).containsEntry("share", false).containsEntry("hints", false);
    }

    @Test void gateOctoberShowsGoogleCloudExpectedDocAndNotionBodyOnly() {
        List<Map<String, Object>> h = hints("2026-10");
        assertThat(h).extracting(x -> x.get("kind")).containsExactly("EXPECTED_DOC", "BODY_ONLY");
        assertThat(h.get(0)).containsEntry("key", "expected:google-cloud").containsEntry("text",
                "Google Cloud tax invoice for October 2026 not found — download it from Cloud Console → Billing → Invoices → 'All tax and statutory documents'"
                        + " (available by the 5th working day) and upload it here.");
        assertThat(h.get(1)).containsEntry("key", "body:" + notionId).containsEntry("party", "Notion Labs Inc")
                .containsEntry("itemId", (int) notionId)
                .containsEntry("text", "Notion Labs Inc NOT-1001: collected from the email body only — the vendor's receipt link has expired;"
                        + " download the PDF from the vendor's billing page if your CA needs it.");
        // keys use only [a-z0-9:._-] and are stable across requests
        assertThat(hints("2026-10")).extracting(x -> x.get("key")).containsExactly("expected:google-cloud", "body:" + notionId)
                .allSatisfy(k -> assertThat((String) k).matches("[a-z0-9:._-]+"));
    }

    @Test void dismissRemovesTheHintCountsItAndIsIdempotent() {
        // own month so the gate assertions stay independent: 2025-10 has a gap S-2
        Seed s = new Seed(jdbc);
        s.row("2025-10", "OUT", "INCLUDED", "C1", null, "S-1");
        s.row("2025-10", "OUT", "INCLUDED", "C3", null, "S-3");
        assertThat(hints("2025-10", "SERIES_GAP")).extracting(x -> x.get("key")).containsExactly("series:s-:2-2");
        for (int i = 0; i < 2; i++) {
            ResponseEntity<Map> r = rest.postForEntity("/api/gst-pack/2025-10/hints/series:s-:2-2/dismiss", null, Map.class);
            assertThat(r.getStatusCode().value()).isEqualTo(200);
            assertThat(r.getBody()).containsEntry("ok", true);
        }
        Map<String, Object> v = view("2025-10");
        assertThat(hints("2025-10", "SERIES_GAP")).isEmpty();
        assertThat(v.get("hintsDismissed")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT dismissed_by FROM gst_pack_hint_dismissal WHERE period='2025-10' AND hint_key='series:s-:2-2'", String.class)).isEqualTo("local");
        // idempotent: one row
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM gst_pack_hint_dismissal", Integer.class)).isEqualTo(1);
        // bad key / bad period → 400
        assertThat(rest.postForEntity("/api/gst-pack/2025-10/hints/BAD!/dismiss", null, Map.class).getStatusCode().value()).isEqualTo(400);
        assertThat(rest.postForEntity("/api/gst-pack/2025-13/hints/series:s-:2-2/dismiss", null, Map.class).getStatusCode().value()).isEqualTo(400);
        // a dismissed key that no longer shows does not count
        rest.postForEntity("/api/gst-pack/2025-10/hints/vendor:nobody/dismiss", null, Map.class);
        assertThat(view("2025-10").get("hintsDismissed")).isEqualTo(1);
    }

    @Test void seriesGapsAcrossMonthsAndPresentStatuses() {
        Seed s = new Seed(jdbc);
        s.row("2025-02", "OUT", "INCLUDED", "C", null, "ACW/26-27/010");
        s.row("2025-03", "OUT", "INCLUDED", "C", null, "ACW/26-27/012");
        s.row("2025-03", "OUT", "EXCLUDED", "C", null, "ACW/26-27/013");   // EXCLUDED counts as present
        s.row("2025-03", "OUT", "SKIPPED", "C", null, "ACW/26-27/014");    // SKIPPED does not
        s.row("2025-03", "OUT", "INCLUDED", "C", null, "ACW/26-27/015");
        s.row("2025-03", "OUT", "INCLUDED", "C", null, "ACW/26-27/019");
        s.row("2025-03", "OUT", "INCLUDED", "C", null, "CN-5", "CREDIT_NOTE", true);   // not an invoice: ignored
        s.row("2025-03", "OUT", "INCLUDED", "C", null, "CN-9", "CREDIT_NOTE", true);
        s.row("2025-03", "OUT", "INCLUDED", "C", null, "NO-NUMBER-X");                // no trailing digits: ignored
        s.row("2025-03", "IN", "INCLUDED", "V", null, "P-1");                          // In rows are not a sales series
        s.row("2025-03", "IN", "INCLUDED", "V", null, "P-5");
        assertThat(hints("2025-03", "SERIES_GAP")).extracting(x -> x.get("text")).containsExactly(
                "ACW/26-27/011 missing between ACW/26-27/010 and ACW/26-27/012",
                "ACW/26-27/014 missing between ACW/26-27/013 and ACW/26-27/015",
                "ACW/26-27/016 to ACW/26-27/018 missing between ACW/26-27/015 and ACW/26-27/019");
        assertThat(hints("2025-03", "SERIES_GAP")).extracting(x -> x.get("key")).containsExactly(
                "series:acw-26-27-:011-011", "series:acw-26-27-:014-014", "series:acw-26-27-:016-018");
    }

    @Test void seriesGapUnitRules() {
        assertThat(GapHintService.seriesGaps(List.of("INV-0042", "INV-0046"), List.of())).extracting(GapHintService.Hint::text)
                .containsExactly("INV-0043 to INV-0045 missing between INV-0042 and INV-0046");
        assertThat(GapHintService.seriesGaps(List.of("INV-0042", "INV-0043"), List.of("INV-0039", "INV-0020"))).extracting(GapHintService.Hint::text)
                .containsExactly("INV-0040 to INV-0041 missing between INV-0039 and INV-0042");
        // last month's highest not below this month's lowest: no cross-month gap
        assertThat(GapHintService.seriesGaps(List.of("INV-0042"), List.of("INV-0050"))).isEmpty();
        // several prefixes ordered by prefix, then first missing number; widths follow the lower neighbour
        assertThat(GapHintService.seriesGaps(List.of("B7", "B9", "A-099", "A-101", "A-104"), List.of())).extracting(GapHintService.Hint::text)
                .containsExactly("A-100 missing between A-099 and A-101", "A-102 to A-103 missing between A-101 and A-104", "B8 missing between B7 and B9");
        assertThat(GapHintService.seriesGaps(List.of("X", "", "INV-1"), List.of())).isEmpty();
        assertThat(GapHintService.key("series:INV/26 27:1-2")).isEqualTo("series:inv-26-27:1-2");
    }

    @Test void recurringVendorRules() {
        Seed s = new Seed(jdbc);
        String bolt = "29AABCB1234B1Z5";
        s.row("2025-04", "IN", "INCLUDED", "Bolt Hosting", bolt, "B-1");
        s.row("2025-06", "IN", "INCLUDED", "Bolt Hosting Pvt Ltd", bolt, "B-2");          // latest name wins
        s.row("2025-07", "IN", "SKIPPED", "Bolt Hosting Pvt Ltd", bolt, "B-3");           // SKIPPED is not present
        s.row("2025-04", "IN", "INCLUDED", "Anvil Tools", null, "A-1");
        s.row("2025-05", "IN", "INCLUDED", "Anvil Tools", null, "A-2");
        s.row("2025-07", "IN", "EXCLUDED", "Anvil Tools", null, "A-3");                   // EXCLUDED is present
        s.row("2025-05", "IN", "INCLUDED", "Once Only Co", null, "O-1");                  // 1 of 3 months
        s.row("2025-04", "IN", "EXCLUDED", "Excluded Co", null, "E-1");                   // seen months count INCLUDED only
        s.row("2025-05", "IN", "EXCLUDED", "Excluded Co", null, "E-2");
        s.row("2025-03", "IN", "INCLUDED", "Too Old Co", null, "T-1");                    // outside previous 3 months
        s.row("2025-06", "IN", "INCLUDED", "Too Old Co", null, "T-2");
        s.row("2025-05", "OUT", "INCLUDED", "Customer Co", null, "S-1");                  // Out rows never recurring vendors
        s.row("2025-06", "OUT", "INCLUDED", "Customer Co", null, "S-2");
        s.row("2025-05", "IN", "INCLUDED", "Zeta Labs", null, "Z-1");
        s.row("2025-06", "IN", "INCLUDED", "Zeta Labs", null, "Z-2");
        List<Map<String, Object>> h = hints("2025-07", "RECURRING_VENDOR");
        assertThat(h).extracting(x -> x.get("text")).containsExactly(
                "No invoice from Bolt Hosting Pvt Ltd this month (seen Apr, Jun)",
                "No invoice from Zeta Labs this month (seen May, Jun)");
        assertThat(h).extracting(x -> x.get("key")).containsExactly("vendor:29aabcb1234b1z5", "vendor:zeta-labs");
        // month with no rows at all: no EXPECTED_DOC, but recurring vendors still show
        assertThat(hints("2025-08", "EXPECTED_DOC")).isEmpty();
        assertThat(hints("2025-07", "EXPECTED_DOC")).extracting(x -> x.get("key")).containsExactly("expected:google-cloud");
    }

    @Test void currentAndFutureMonthsHaveNoExpectedDocHint() {
        Seed s = new Seed(jdbc);
        s.row("2026-12", "IN", "INCLUDED", "Paperstack LLP", null, "PS-90");
        s.row("2027-01", "IN", "INCLUDED", "Paperstack LLP", null, "PS-91");
        assertThat(hints("2026-12", "EXPECTED_DOC")).isEmpty();
        assertThat(hints("2027-01", "EXPECTED_DOC")).isEmpty();
        // the gate's September has Google Cloud: no hint either
        assertThat(hints("2026-09", "EXPECTED_DOC")).isEmpty();
    }

    @Test void bodyOnlyNeedsOldEmailOrALaterFinishedRun() {
        Seed s = new Seed(jdbc);
        long fresh = s.row("2025-11", "IN", "INCLUDED", "Fresh Receipts Inc", null, "FR-1");
        s.gmailBody(fresh, "2025-11-15T10:00:00+05:30", "2025-11-20T10:00:00Z");          // 5 days old
        long upgraded = s.row("2025-11", "IN", "INCLUDED", "Upgraded Inc", null, "UP-1");
        s.gmailBody(upgraded, "2025-10-01T10:00:00Z", "2025-11-20T10:00:00Z");            // old, but the row now holds the vendor PDF
        s.jdbc.update("UPDATE gst_pack_item SET document_id=? WHERE id=?", s.doc(), upgraded);
        long excluded = s.row("2025-11", "IN", "EXCLUDED", "Excluded Body Inc", null, "EB-1");
        s.gmailBody(excluded, "2025-10-01T10:00:00Z", "2025-11-20T10:00:00Z");            // not INCLUDED
        assertThat(hints("2025-11", "BODY_ONLY")).isEmpty();

        s.run("2025-11", "FAILED", "2025-11-25T10:00:00Z");
        s.run("2025-11", "RUNNING", "2025-11-26T10:00:00Z");
        assertThat(hints("2025-11", "BODY_ONLY")).isEmpty();
        s.run("2025-11", "DONE", "2025-11-19T10:00:00Z");                                  // before collection: no
        assertThat(hints("2025-11", "BODY_ONLY")).isEmpty();
        s.run("2025-12", "DONE", "2025-12-02T10:00:00Z");                                  // a later finished run still got the body
        assertThat(hints("2025-11", "BODY_ONLY")).extracting(x -> x.get("key")).containsExactly("body:" + fresh);
    }
}
