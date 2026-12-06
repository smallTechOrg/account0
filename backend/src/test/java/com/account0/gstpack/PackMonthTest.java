package com.account0.gstpack;

import com.account0.TestSupport;
import com.account0.fixtures.FixtureGenerator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.account0.gstpack.PackFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/** C16 month pack end to end through the HTTP API, with canned extraction replies (one fake LLM call per new document). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestSupport.FakeLlmConfig.class)
class PackMonthTest {
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { TestSupport.freshDb(r); }
    @Autowired TestRestTemplate rest;
    @Autowired TestSupport.FakeTransport fake;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.account0.documents.DocumentService docs;

    static final String OUR = FixtureGenerator.OUR_NAME, OURG = FixtureGenerator.OUR_GSTIN, BUYER = FixtureGenerator.BUYER_GSTIN, VENDOR = FixtureGenerator.VENDOR_GSTIN;

    @BeforeEach void setUp() {
        fake.responder = PackFixtures.RESPONDER;
        rest.exchange("/api/company", HttpMethod.PUT, new HttpEntity<>(Map.of("legal_name", OUR, "gstin", OURG)), Map.class);
    }

    long extractionCalls() { return fake.requests.stream().filter(r -> "extraction".equals(r.purpose())).count(); }

    @SuppressWarnings("unchecked")
    @Test void fullMonth() throws Exception {
        long baseline = extractionCalls();
        byte[] a = canned(pdf("A"), inv().sup("Bangalore Office Supplies Pvt Ltd", BUYER).rec(OUR, OURG).no("BOS/0042").date("2026-11-03").amounts("10000.00", "900.00", "900.00", null, "11800.00").json());
        String bJson = inv().sup("Nimbus Hosting Solutions Private Limited", VENDOR).rec(OUR, OURG).no("NHS/2026/0187").date("2026-11-08").amounts("50000.00", null, null, "9000.00", "59000.00").json();
        byte[] b = canned(pdf("B"), bJson);
        byte[] c = canned(pdf("C-resend"), bJson.replace("NHS/2026/0187", "NHS-2026-187"));
        byte[] d = canned(pdf("D"), inv().sup("Cloudly Inc", null).supCountry("USA").rec(OUR, null).cur("USD").no("CLD-981").date("2026-11-01").amounts("120.00", null, null, null, "120.00").json());
        byte[] e = canned(png("E"), inv().sup("Sharma Stationers", null).rec(OUR, null).no("SS/77").date("2026-11-12").amounts("1000.00", "90.00", "90.00", null, "1180.00").json());
        byte[] f = canned(pdf("F"), inv().sup("Metro Cabs", OTHER_GSTIN).rec("A C W", null).role("RECIPIENT", 0.9).no("MC-5").date("2026-11-15").amounts("500.00", null, null, "25.00", "525.00").json());
        byte[] g = canned(pdf("G"), inv().sup(OUR, OURG).rec("Bangalore Buyer Pvt Ltd", BUYER).no("ACW/26-27/011").date("2026-11-20").amounts("100000.00", null, null, "18000.00", "118000.00").json());
        byte[] h = canned(pdf("H"), inv().kind("EXPORT_INVOICE").sup(OUR, OURG).rec("Globex LLC", null).cur("USD").no("ACW/EXP/003").date("2026-11-25").amounts("1000.00", null, null, null, "1000.00").inr("83250.00").json());
        byte[] i = canned(pdf("I"), inv().kind("PROFORMA_INVOICE").sup("Nimbus Hosting Solutions Private Limited", VENDOR).rec(OUR, OURG).no("PI-1").date("2026-11-02").amounts("100.00", null, null, "18.00", "118.00").json());
        byte[] j = canned(pdf("J"), inv().sup("Nimbus Hosting Solutions Private Limited", VENDOR).rec(OUR, OURG).no("NHS/2026/0150").date("2026-10-28").amounts("2000.00", null, null, "360.00", "2360.00").json());
        byte[] k = canned(pdf("K"), inv().sup(OUR, OURG).rec("Delhi Client", OTHER_GSTIN).role("RECIPIENT", 0.95).no("ACW/26-27/012").date("2026-11-21").amounts("2000.00", null, null, "360.00", "2360.00").json());
        byte[] lDoc = canned(pdf("L"), inv().sup("Random Co", null).rec("Someone Else", null).role("UNKNOWN", 0.3).no("R-1").date("2026-11-05").amounts("100.00", null, null, null, "100.00").json());

        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("a.pdf", a); files.put("b.pdf", b); files.put("c.pdf", c); files.put("d.pdf", d); files.put("e.png", e); files.put("f.pdf", f);
        files.put("g.pdf", g); files.put("h.pdf", h); files.put("i.pdf", i); files.put("j.pdf", j); files.put("k.pdf", k); files.put("l.pdf", lDoc);
        Map<String, Object> up = upload(rest, "2026-11", files);
        List<Map<String, Object>> upItems = (List<Map<String, Object>>) up.get("items");
        assertThat(upItems).hasSize(12).allSatisfy(x -> { assertThat(x.get("status")).isEqualTo("PROCESSING"); assertThat(x.get("duplicate")).isEqualTo(false); });
        awaitBatch(rest, up.get("batchId"));
        assertThat(extractionCalls() - baseline).isEqualTo(12);

        Map<String, Object> v = month(rest, "2026-11");
        assertThat(v.get("profileSet")).isEqualTo(true);
        assertThat(((Map<String, Object>) v.get("company")).get("gstin")).isEqualTo(OURG);
        assertThat(list(v, "in")).extracting(x -> x.get("invoiceNo")).containsExactlyInAnyOrder("BOS/0042", "NHS/2026/0187", "CLD-981", "SS/77", "MC-5");
        assertThat(list(v, "out")).extracting(x -> x.get("invoiceNo")).containsExactlyInAnyOrder("ACW/26-27/011", "ACW/EXP/003", "ACW/26-27/012");
        assertThat(list(v, "processing")).isEmpty();
        assertThat(list(v, "failed")).isEmpty();

        // direction bases
        Map<String, Object> rowA = byInvoiceNo(v, "in", "BOS/0042");
        assertThat(rowA.get("directionSource")).isEqualTo("GSTIN");
        assertThat(rowA.get("party")).isEqualTo("Bangalore Office Supplies Pvt Ltd");
        assertThat(rowA.get("periodSource")).isEqualTo("INVOICE_DATE");
        assertThat(rowA.get("invoiceStatus")).isEqualTo("DRAFT");
        assertThat(l(rowA.get("cgstPaise"))).isEqualTo(90000);
        Map<String, Object> rowE = byInvoiceNo(v, "in", "SS/77");
        assertThat(rowE.get("directionSource")).isEqualTo("NAME");
        assertThat(String.valueOf(rowE.get("flags"))).contains("DIRECTION_BY_NAME");
        Map<String, Object> rowF = byInvoiceNo(v, "in", "MC-5");
        assertThat(rowF.get("directionSource")).isEqualTo("AI");
        assertThat(String.valueOf(rowF.get("flags"))).contains("DIRECTION_AI").contains("decided by AI");
        assertThat(rowF.get("party")).isEqualTo("Metro Cabs");
        Map<String, Object> rowK = byInvoiceNo(v, "out", "ACW/26-27/012");
        assertThat(rowK.get("directionSource")).isEqualTo("GSTIN");
        assertThat(String.valueOf(rowK.get("flags"))).contains("DIRECTION_CONFLICT");
        assertThat(rowK.get("party")).isEqualTo("Delhi Client");
        // the draft in Review carries the pack's direction
        assertThat(jdbc.queryForObject("SELECT direction FROM invoice WHERE id=?", String.class, rowF.get("invoiceId"))).isEqualTo("PURCHASE");
        assertThat(jdbc.queryForObject("SELECT direction FROM invoice WHERE id=?", String.class, rowK.get("invoiceId"))).isEqualTo("SALE");

        // needs direction: no basis at all → listed apart, out of totals
        assertThat(list(v, "needsDirection")).hasSize(1);
        Map<String, Object> rowL = list(v, "needsDirection").get(0);
        assertThat(rowL.get("direction")).isNull();
        assertThat(rowL.get("status")).isEqualTo("INCLUDED");

        // skipped proforma: reason, no draft
        assertThat(list(v, "skipped")).hasSize(1);
        Map<String, Object> rowI = list(v, "skipped").get(0);
        assertThat(rowI.get("skipReason")).isEqualTo("Proforma invoice — not a tax invoice");
        assertThat(rowI.get("invoiceId")).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM invoice WHERE document_id=?", Integer.class, rowI.get("documentId"))).isZero();

        // dedupe: B + resend C = one row with 2 sources; C's draft rejected + document DUPLICATE
        Map<String, Object> rowB = byInvoiceNo(v, "in", "NHS/2026/0187");
        assertThat((List<?>) rowB.get("sources")).hasSize(2);
        long docC = l(upItems.get(2).get("documentId"));
        assertThat(jdbc.queryForObject("SELECT status FROM document WHERE id=?", String.class, docC)).isEqualTo("DUPLICATE");
        Map<String, Object> invC = jdbc.queryForMap("SELECT id, status FROM invoice WHERE document_id=?", docC);
        assertThat(invC.get("status")).isEqualTo("REJECTED");
        assertThat(jdbc.queryForObject("SELECT note FROM audit_log WHERE entity='invoice' AND entity_id=? AND action='reject'", String.class, String.valueOf(invC.get("id"))))
                .isEqualTo("duplicate of pack item " + rowB.get("id"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM gst_pack_item WHERE document_id=?", Integer.class, docC)).isZero();

        // foreign: USD without INR → inrKnown false, RCM marked; export printing INR → INR total = printed value
        Map<String, Object> rowD = byInvoiceNo(v, "in", "CLD-981");
        assertThat(rowD.get("inrKnown")).isEqualTo(false);
        assertThat(rowD.get("totalPaise")).isNull();
        assertThat(rowD.get("foreignAmount")).isEqualTo("120.00");
        assertThat(rowD.get("currency")).isEqualTo("USD");
        assertThat(rowD.get("rcm")).isEqualTo(true);
        assertThat(String.valueOf(rowD.get("flags"))).contains("INR_VALUE_NEEDED");
        Map<String, Object> rowH = byInvoiceNo(v, "out", "ACW/EXP/003");
        assertThat(rowH.get("inrKnown")).isEqualTo(true);
        assertThat(l(rowH.get("totalPaise"))).isEqualTo(8325000);
        assertThat(l(rowH.get("taxablePaise"))).isEqualTo(8325000);
        assertThat(rowH.get("rcm")).isEqualTo(false);

        // October invoice uploaded into November → October, basis invoice date
        Map<String, Object> oct = month(rest, "2026-10");
        assertThat(list(oct, "in")).hasSize(1);
        assertThat(list(oct, "in").get(0).get("periodSource")).isEqualTo("INVOICE_DATE");
        assertThat(list(oct, "in").get(0).get("invoiceNo")).isEqualTo("NHS/2026/0150");

        // totals to the paise
        Map<String, Object> tIn = totals(v, "in"), tOut = totals(v, "out");
        assertThat(tIn).containsEntry("count", 4).containsEntry("taxablePaise", 6150000).containsEntry("cgstPaise", 99000).containsEntry("sgstPaise", 99000)
                .containsEntry("igstPaise", 902500).containsEntry("cessPaise", 0).containsEntry("totalPaise", 7250500);
        assertThat(tOut).containsEntry("count", 3).containsEntry("taxablePaise", 18525000).containsEntry("igstPaise", 1836000).containsEntry("totalPaise", 20361000);
        Map<String, Object> gs = (Map<String, Object>) v.get("gstSummary");
        assertThat(gs).containsEntry("paidPaise", 1100500).containsEntry("collectedPaise", 1836000).containsEntry("differencePaise", 735500);
        assertThat((Map<String, Object>) gs.get("rcm")).containsEntry("count", 1).containsEntry("inrValuePaise", 0);
        assertThat((Map<String, Object>) gs.get("missingInr")).containsEntry("count", 1);
        assertThat((Map<String, Object>) gs.get("needsDirection")).containsEntry("count", 1);
        assertThat(v.get("latestCollection")).isNull();
        // P16: Collect month, Share with CA and Gap hints are all built (every stub false); hints are a list
        Map<String, Object> stubs = (Map<String, Object>) v.get("stubs");
        assertThat(stubs).containsEntry("collect", false).containsEntry("share", false).containsEntry("hints", false);
        assertThat(v.get("hints")).isInstanceOf(List.class);
        assertThat(v.get("hintsDismissed")).isEqualTo(0);

        // months list
        List<Map<String, Object>> months = rest.getForObject("/api/gst-pack/months", List.class);
        Map<String, Object> nov = months.stream().filter(m -> "2026-11".equals(m.get("period"))).findFirst().orElseThrow();
        assertThat(nov).containsEntry("in", 5).containsEntry("out", 3).containsEntry("needsDirection", 1).containsEntry("skipped", 1).containsEntry("processing", 0);

        // ---- ZIP
        ResponseEntity<byte[]> z = rest.getForEntity("/api/gst-pack/2026-11/zip", byte[].class);
        assertThat(z.getStatusCode().value()).isEqualTo(200);
        assertThat(z.getHeaders().getContentType().toString()).isEqualTo("application/zip");
        assertThat(z.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).contains("GST-pack_Acme-Cloudworks-Private-Limited_2026-11.zip");
        Map<String, byte[]> entries = unzip(z.getBody());
        assertThat(entries.keySet().stream().filter(n -> n.startsWith("In/"))).containsExactlyInAnyOrder(
                "In/2026-11-03_Bangalore-Office-Supplies-Pvt-Ltd_BOS-0042.pdf",
                "In/2026-11-08_Nimbus-Hosting-Solutions-Private-Limited_NHS-2026-0187.pdf",
                "In/2026-11-01_Cloudly-Inc_CLD-981.pdf",
                "In/2026-11-12_Sharma-Stationers_SS-77.pdf",
                "In/2026-11-15_Metro-Cabs_MC-5.pdf");
        assertThat(entries.keySet().stream().filter(n -> n.startsWith("Out/"))).containsExactlyInAnyOrder(
                "Out/2026-11-20_Bangalore-Buyer-Pvt-Ltd_ACW-26-27-011.pdf",
                "Out/2026-11-25_Globex-LLC_ACW-EXP-003.pdf",
                "Out/2026-11-21_Delhi-Client_ACW-26-27-012.pdf");
        assertThat(new String(entries.get("In/2026-11-12_Sharma-Stationers_SS-77.pdf"), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-"); // PNG wrapped
        assertThat(entries).containsKeys("summary.xlsx", "README.txt");
        assertThat(entries.keySet()).noneMatch(n -> n.startsWith("drafts/"));
        String readme = new String(entries.get("README.txt"), StandardCharsets.UTF_8);
        assertThat(readme).contains("DRAFT").contains("8 of 8 pack row(s) are not yet confirmed in Review").contains("NOT COMPUTED")
                .contains("Needs direction").contains("Proforma invoice").contains("not filed returns");
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(entries.get("summary.xlsx")))) {
            assertThat(wb.getNumberOfSheets()).isEqualTo(3);
            assertThat(List.of(wb.getSheetName(0), wb.getSheetName(1), wb.getSheetName(2))).containsExactly("In", "Out", "Summary");
            Sheet in = wb.getSheet("In");
            List<String> header = new ArrayList<>();
            for (int col = 0; col < 20; col++) header.add(in.getRow(0).getCell(col).getStringCellValue());
            assertThat(header).isEqualTo(PackZipService.COLUMNS);
            assertThat(in.getLastRowNum()).isEqualTo(6); // header + 5 rows + Total
            Row total = in.getRow(6);
            assertThat(total.getCell(0).getStringCellValue()).isEqualTo("Total");
            assertThat(total.getCell(8).getNumericCellValue()).isEqualTo(61500.00);
            assertThat(total.getCell(13).getNumericCellValue()).isEqualTo(72505.00);
            Sheet out = wb.getSheet("Out");
            assertThat(out.getLastRowNum()).isEqualTo(4);
            assertThat(out.getRow(4).getCell(13).getNumericCellValue()).isEqualTo(203610.00);
            StringBuilder summary = new StringBuilder();
            for (Row r : wb.getSheet("Summary")) for (var cell : r) summary.append(cell.toString()).append('|');
            assertThat(summary.toString()).contains("indicative — not your GSTR-3B").contains("GST paid").contains("GST collected").contains("RCM").contains("missing an INR");
        }

        // ---- identical bytes re-upload: MANUAL source on the existing row, ZERO LLM calls
        long calls = extractionCalls();
        Map<String, Object> again = upload(rest, "2026-11", Map.of("a-again.pdf", a, "c-again.pdf", c));
        List<Map<String, Object>> againItems = (List<Map<String, Object>>) again.get("items");
        assertThat(againItems).allSatisfy(x -> { assertThat(x.get("duplicate")).isEqualTo(true); assertThat(x.get("status")).isEqualTo("INCLUDED"); });
        assertThat(againItems).extracting(x -> l(x.get("id"))).containsExactlyInAnyOrder(l(rowA.get("id")), l(rowB.get("id")));
        awaitBatch(rest, again.get("batchId"));
        assertThat(extractionCalls()).isEqualTo(calls);
        v = month(rest, "2026-11");
        assertThat((List<Map<String, Object>>) byInvoiceNo(v, "in", "BOS/0042").get("sources")).hasSize(2).allSatisfy(s -> {
            assertThat(s.get("kind")).isEqualTo("MANUAL"); assertThat(s.get("uploadedBy")).isEqualTo("you"); });
        assertThat((List<?>) byInvoiceNo(v, "in", "NHS/2026/0187").get("sources")).hasSize(3);
        assertThat(list(v, "in")).hasSize(5);

        // ---- flip E (In → Out): both lists move by exactly its amounts
        Map<String, Object> inBefore = totals(v, "in"), outBefore = totals(v, "out");
        ResponseEntity<Map> flipped = rest.postForEntity("/api/gst-pack/items/" + rowE.get("id") + "/direction", Map.of("direction", "OUT"), Map.class);
        assertThat(flipped.getStatusCode().value()).isEqualTo(200);
        assertThat(flipped.getBody()).containsEntry("direction", "OUT").containsEntry("directionSource", "USER").containsEntry("party", "Sharma Stationers"); // still the side that is not us
        v = month(rest, "2026-11");
        for (String key : PackViewService.MONEY) {
            assertThat(l(totals(v, "in").get(key))).isEqualTo(l(inBefore.get(key)) - l(rowE.get(key)));
            assertThat(l(totals(v, "out").get(key))).isEqualTo(l(outBefore.get(key)) + l(rowE.get(key)));
        }
        assertThat(jdbc.queryForObject("SELECT direction FROM invoice WHERE id=?", String.class, rowE.get("invoiceId"))).isEqualTo("SALE");
        assertThat(jdbc.queryForObject("SELECT counterparty_name FROM invoice WHERE id=?", String.class, rowE.get("invoiceId"))).isEqualTo("Sharma Stationers");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE entity='gst_pack_item' AND entity_id=? AND action='direction'", Integer.class, String.valueOf(rowE.get("id")))).isEqualTo(1);

        // ---- exclude A: leaves totals + ZIP, stays visible with the reason; draft is NOT rejected; restore puts it back
        Map<String, Object> inNow = totals(v, "in");
        Map<String, Object> ex = rest.postForObject("/api/gst-pack/items/" + rowA.get("id") + "/exclude", Map.of("reason", "personal purchase"), Map.class);
        assertThat(ex).containsEntry("status", "EXCLUDED").containsEntry("excludeReason", "personal purchase");
        v = month(rest, "2026-11");
        assertThat(l(totals(v, "in").get("totalPaise"))).isEqualTo(l(inNow.get("totalPaise")) - 1180000);
        assertThat(byInvoiceNo(v, "in", "BOS/0042").get("status")).isEqualTo("EXCLUDED");
        assertThat(jdbc.queryForObject("SELECT status FROM invoice WHERE id=?", String.class, rowA.get("invoiceId"))).isEqualTo("DRAFT");
        Map<String, byte[]> z2 = unzip(rest.getForEntity("/api/gst-pack/2026-11/zip", byte[].class).getBody());
        assertThat(z2.keySet()).noneMatch(n -> n.contains("BOS-0042"));
        assertThat(new String(z2.get("README.txt"), StandardCharsets.UTF_8)).contains("Excluded").contains("personal purchase");
        Map<String, Object> rs = rest.postForObject("/api/gst-pack/items/" + rowA.get("id") + "/restore", null, Map.class);
        assertThat(rs).containsEntry("status", "INCLUDED");
        assertThat(l(totals(month(rest, "2026-11"), "in").get("totalPaise"))).isEqualTo(l(inNow.get("totalPaise")));

        // ---- force-include the skipped proforma from the stored extraction: no LLM call
        calls = extractionCalls();
        Map<String, Object> incl = rest.postForObject("/api/gst-pack/items/" + rowI.get("id") + "/include", null, Map.class);
        assertThat(incl).containsEntry("status", "INCLUDED").containsEntry("direction", "IN").containsEntry("invoiceNo", "PI-1");
        assertThat(incl.get("invoiceId")).isNotNull();
        assertThat(extractionCalls()).isEqualTo(calls);

        // ---- FX on the USD row → INR known (foreign × rate, to the paisa)
        ResponseEntity<Map> fx = rest.exchange("/api/gst-pack/items/" + rowD.get("id") + "/fx", HttpMethod.PATCH, new HttpEntity<>(Map.of("fxRate", "83.25")), Map.class);
        assertThat(fx.getStatusCode().value()).isEqualTo(200);
        assertThat(fx.getBody()).containsEntry("inrKnown", true).containsEntry("fxRate", "83.25").containsEntry("totalPaise", 999000).containsEntry("taxablePaise", 999000);
        ResponseEntity<Map> badFx = rest.exchange("/api/gst-pack/items/" + rowD.get("id") + "/fx", HttpMethod.PATCH, new HttpEntity<>(Map.of("fxRate", "abc")), Map.class);
        assertThat(badFx.getStatusCode().value()).isEqualTo(400);
        assertThat(badFx.getBody()).containsKey("error");
        v = month(rest, "2026-11");
        assertThat((Map<String, Object>) ((Map<String, Object>) v.get("gstSummary")).get("missingInr")).containsEntry("count", 0);
        assertThat((Map<String, Object>) ((Map<String, Object>) v.get("gstSummary")).get("rcm")).containsEntry("count", 1).containsEntry("inrValuePaise", 999000);

        // ---- original document
        ResponseEntity<byte[]> doc = rest.getForEntity("/api/gst-pack/items/" + rowE.get("id") + "/document", byte[].class);
        assertThat(doc.getHeaders().getContentType().toString()).isEqualTo("image/png");
        assertThat(doc.getBody()).isEqualTo(e);

        // ---- the pack never confirms or posts
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM invoice WHERE status='CONFIRMED' AND period IN ('2026-10','2026-11')", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM journal WHERE period IN ('2026-10','2026-11')", Integer.class)).isZero();
    }

    @SuppressWarnings("unchecked")
    @Test void flipConflictsAndFailures() throws Exception {
        // X: In via AI, counterparty = supplier BUYER (neither side is us). Y: Out to BUYER with the same number.
        // Flipping X → Out keeps the counterparty BUYER (we cannot tell which side is us) → same key as Y → 409.
        byte[] x = canned(pdf("X"), inv().sup("Bangalore Buyer Pvt Ltd", BUYER).rec("Vendor V", null).role("RECIPIENT", 0.9).no("Q-0007").date("2027-01-05").amounts("100.00", null, null, "18.00", "118.00").json());
        byte[] y = canned(pdf("Y"), inv().sup(OUR, OURG).rec("Bangalore Buyer Pvt Ltd", BUYER).no("Q-7").date("2027-01-06").amounts("100.00", null, null, "18.00", "118.00").json());
        byte[] z = canned(pdf("Z"), inv().sup("Zed Supplies", OTHER_GSTIN).rec(OUR, OURG).no("Z-1").date("2027-01-07").amounts("100.00", "9.00", "9.00", null, "118.00").json());
        byte[] bad = canned(pdf("BAD"), "this is not json at all");
        Map<String, Object> up = upload(rest, "2027-01", new LinkedHashMap<>(Map.of("x.pdf", x, "y.pdf", y, "z.pdf", z, "bad.pdf", bad)));
        awaitBatch(rest, up.get("batchId"));
        Map<String, Object> v = month(rest, "2027-01");
        Map<String, Object> rowX = byInvoiceNo(v, "in", "Q-0007"), rowY = byInvoiceNo(v, "out", "Q-7"), rowZ = byInvoiceNo(v, "in", "Z-1");

        ResponseEntity<Map> clash = rest.postForEntity("/api/gst-pack/items/" + rowX.get("id") + "/direction", Map.of("direction", "OUT"), Map.class);
        assertThat(clash.getStatusCode().value()).isEqualTo(409);
        assertThat(clash.getBody().get("error")).isEqualTo("Same invoice is already row " + rowY.get("id"));
        assertThat(jdbc.queryForObject("SELECT direction FROM invoice WHERE id=?", String.class, rowX.get("invoiceId"))).isEqualTo("PURCHASE"); // untouched

        jdbc.update("UPDATE invoice SET status='CONFIRMED' WHERE id=?", rowZ.get("invoiceId"));
        ResponseEntity<Map> confirmed = rest.postForEntity("/api/gst-pack/items/" + rowZ.get("id") + "/direction", Map.of("direction", "OUT"), Map.class);
        assertThat(confirmed.getStatusCode().value()).isEqualTo(409);
        assertThat(String.valueOf(confirmed.getBody().get("error"))).contains("reopen it in Review");
        assertThat(rest.postForEntity("/api/gst-pack/items/" + rowZ.get("id") + "/direction", Map.of("direction", "SIDEWAYS"), Map.class).getStatusCode().value()).isEqualTo(400);

        // invalid JSON → FAILED with the reason; retry re-queues and succeeds once the reply is valid
        assertThat(list(v, "failed")).hasSize(1);
        Map<String, Object> failed = list(v, "failed").get(0);
        assertThat(String.valueOf(failed.get("flags"))).contains("EXTRACTION_FAILED").contains("valid JSON");
        canned(bad, inv().sup("Late Vendor", null).rec(OUR, OURG).no("LV-1").date("2027-01-09").amounts("10.00", null, null, null, "10.00").json());
        long before = fake.requests.size();
        ResponseEntity<Map> retry = rest.postForEntity("/api/gst-pack/items/" + failed.get("id") + "/retry", null, Map.class);
        assertThat(retry.getBody()).containsEntry("ok", true);
        for (int i = 0; i < 50 && !list(month(rest, "2027-01"), "processing").isEmpty(); i++) Thread.sleep(100);
        v = month(rest, "2027-01");
        assertThat(list(v, "failed")).isEmpty();
        assertThat(byInvoiceNo(v, "in", "LV-1").get("status")).isEqualTo("INCLUDED");
        assertThat(fake.requests.size()).isEqualTo(before + 1);
        // retry of a non-failed row is refused
        assertThat(rest.postForEntity("/api/gst-pack/items/" + rowY.get("id") + "/retry", null, Map.class).getStatusCode().value()).isEqualTo(400);

        // drafts only with ≥ 1 CONFIRMED invoice: Z is confirmed now → either the drafts or a NOT COMPUTED reason
        Map<String, byte[]> entries = unzip(rest.getForEntity("/api/gst-pack/2027-01/zip", byte[].class).getBody());
        String readme = new String(entries.get("README.txt"), StandardCharsets.UTF_8);
        boolean drafts = entries.containsKey("drafts/GSTR-1_2027-01_DRAFT.json") && entries.containsKey("drafts/GST-workbook_2027-01_DRAFT.xlsx");
        assertThat(drafts || readme.contains("NOT COMPUTED")).isTrue();
        assertThat(readme).contains("1 invoice(s) of 2027-01 are CONFIRMED");
    }

    /** gate-p12 regression: flipping a bill that names us only by name must keep the OTHER party, not swap to us. */
    @SuppressWarnings("unchecked")
    @Test void flipKeepsTheCounterpartyThatIsNotUs() throws Exception {
        byte[] s = canned(pdf("SLS"), inv().sup("Sri Lakshmi Stationers", OTHER_GSTIN).rec(OUR, null).no("SLS-1187").date("2027-03-12").amounts("1000.00", "90.00", "90.00", null, "1180.00").json());
        byte[] n = canned(pdf("NEITHER"), inv().sup("Neither Vendor", VENDOR).rec("Someone Else Pvt Ltd", null).role("RECIPIENT", 0.9).no("NV-9").date("2027-03-14").amounts("200.00", null, null, "36.00", "236.00").json());
        Map<String, Object> up = upload(rest, "2027-03", new LinkedHashMap<>(Map.of("s.pdf", s, "n.pdf", n)));
        awaitBatch(rest, up.get("batchId"));
        Map<String, Object> v = month(rest, "2027-03");
        Map<String, Object> rowS = byInvoiceNo(v, "in", "SLS-1187"), rowN = byInvoiceNo(v, "in", "NV-9");
        assertThat(rowS).containsEntry("directionSource", "NAME").containsEntry("party", "Sri Lakshmi Stationers");
        assertThat(rowN).containsEntry("directionSource", "AI").containsEntry("party", "Neither Vendor");

        // we are the recipient (by name) → flipping In→Out keeps the supplier as the counterparty
        ResponseEntity<Map> fs = rest.postForEntity("/api/gst-pack/items/" + rowS.get("id") + "/direction", Map.of("direction", "OUT"), Map.class);
        assertThat(fs.getStatusCode().value()).isEqualTo(200);
        assertThat(fs.getBody()).containsEntry("direction", "OUT").containsEntry("directionSource", "USER").containsEntry("party", "Sri Lakshmi Stationers");
        Map<String, Object> invS = jdbc.queryForMap("SELECT direction, counterparty_name, counterparty_gstin FROM invoice WHERE id=?", rowS.get("invoiceId"));
        assertThat(invS).containsEntry("direction", "SALE").containsEntry("counterparty_name", "Sri Lakshmi Stationers").containsEntry("counterparty_gstin", OTHER_GSTIN);
        assertThat(jdbc.queryForObject("SELECT dedupe_key FROM gst_pack_item WHERE id=?", String.class, rowS.get("id"))).isEqualTo("OUT|" + OTHER_GSTIN + "|INVOICE|SLS1187");

        // neither side is us → counterparty unchanged
        ResponseEntity<Map> fn = rest.postForEntity("/api/gst-pack/items/" + rowN.get("id") + "/direction", Map.of("direction", "OUT"), Map.class);
        assertThat(fn.getStatusCode().value()).isEqualTo(200);
        assertThat(fn.getBody()).containsEntry("direction", "OUT").containsEntry("party", "Neither Vendor");
        Map<String, Object> invN = jdbc.queryForMap("SELECT direction, counterparty_name, counterparty_gstin FROM invoice WHERE id=?", rowN.get("invoiceId"));
        assertThat(invN).containsEntry("direction", "SALE").containsEntry("counterparty_name", "Neither Vendor").containsEntry("counterparty_gstin", VENDOR);

        v = month(rest, "2027-03");
        assertThat(list(v, "out")).extracting(x -> x.get("party")).containsExactlyInAnyOrder("Sri Lakshmi Stationers", "Neither Vendor");
        Map<String, byte[]> entries = unzip(rest.getForEntity("/api/gst-pack/2027-03/zip", byte[].class).getBody());
        assertThat(entries.keySet().stream().filter(k -> k.startsWith("Out/"))).containsExactlyInAnyOrder(
                "Out/2027-03-12_Sri-Lakshmi-Stationers_SLS-1187.pdf", "Out/2027-03-14_Neither-Vendor_NV-9.pdf");
        assertThat(entries.keySet()).noneMatch(k -> k.contains("Acme"));
    }

    @SuppressWarnings("unchecked")
    @Test void validationAndEmptyMonth() throws Exception {
        ResponseEntity<Map> badPeriod = rest.getForEntity("/api/gst-pack/2026-13", Map.class);
        assertThat(badPeriod.getStatusCode().value()).isEqualTo(400);
        assertThat(badPeriod.getBody()).containsKey("error");
        ResponseEntity<Map> badUpload = uploadRaw(rest, "2026-1", Map.of("a.pdf", pdf("v")), "files");
        assertThat(badUpload.getStatusCode().value()).isEqualTo(400);
        ResponseEntity<Map> badType = uploadRaw(rest, "2026-09", Map.of("notes.txt", "hello".getBytes()), "files");
        assertThat(badType.getStatusCode().value()).isEqualTo(400);
        assertThat(String.valueOf(badType.getBody().get("error"))).contains("Unsupported file type");
        assertThat(rest.getForEntity("/api/gst-pack/items/999999/exclude", Map.class).getStatusCode().value()).isIn(404, 405);
        assertThat(rest.postForEntity("/api/gst-pack/items/999999/exclude", Map.of(), Map.class).getStatusCode().value()).isEqualTo(404);

        Map<String, Object> empty = month(rest, "2030-02");
        for (String k : List.of("in", "out", "needsDirection", "skipped", "processing", "failed")) assertThat(list(empty, k)).isEmpty();
        assertThat(totals(empty, "in")).containsEntry("count", 0).containsEntry("totalPaise", 0);
        Map<String, byte[]> entries = unzip(rest.getForEntity("/api/gst-pack/2030-02/zip", byte[].class).getBody());
        assertThat(entries.keySet()).containsExactlyInAnyOrder("summary.xlsx", "README.txt");
    }

    @Test void filesArrayFieldNameIsAccepted() throws Exception {
        byte[] p = canned(pdf("bracket"), inv().sup("Bracket Co", null).rec(OUR, OURG).no("BR-1").date("2026-08-01").amounts("10.00", null, null, null, "10.00").json());
        ResponseEntity<Map> r = uploadRaw(rest, "2026-08", Map.of("br.pdf", p), "files[]");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        awaitBatch(rest, r.getBody().get("batchId"));
        assertThat(byInvoiceNo(month(rest, "2026-08"), "in", "BR-1").get("directionSource")).isEqualTo("GSTIN");
    }

    /** The original-document endpoint serves the store's bytes; a stored object that is gone is a 404, not a 500. */
    @SuppressWarnings("unchecked")
    @Test void documentEndpointServesStoreBytesAnd404sWhenObjectIsGone() throws Exception {
        byte[] p = canned(pdf("gone"), inv().sup("Gone Co", null).rec(OUR, OURG).no("GONE-1").date("2026-07-03").amounts("10.00", null, null, null, "10.00").json());
        ResponseEntity<Map> r = uploadRaw(rest, "2026-07", Map.of("gone.pdf", p), "files");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        awaitBatch(rest, r.getBody().get("batchId"));
        Object itemId = byInvoiceNo(month(rest, "2026-07"), "in", "GONE-1").get("id");
        ResponseEntity<byte[]> ok = rest.getForEntity("/api/gst-pack/items/" + itemId + "/document", byte[].class);
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getHeaders().getContentType().toString()).isEqualTo("application/pdf");
        assertThat(ok.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).startsWith("inline").contains("gone.pdf");
        assertThat(ok.getBody()).isEqualTo(p);

        String stored = jdbc.queryForObject("SELECT d.stored_path FROM document d JOIN gst_pack_item i ON i.document_id=d.id WHERE i.id=?", String.class, ((Number) itemId).longValue());
        docs.store().delete(com.account0.documents.DocumentStore.keyOf(stored));
        ResponseEntity<Map> gone = rest.getForEntity("/api/gst-pack/items/" + itemId + "/document", Map.class);
        assertThat(gone.getStatusCode().value()).isEqualTo(404);
        assertThat(String.valueOf(gone.getBody().get("error"))).contains("not found");
    }

    static Map<String, byte[]> unzip(byte[] zip) throws Exception {
        Map<String, byte[]> m = new LinkedHashMap<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = zin.getNextEntry()) != null; ) m.put(e.getName(), zin.readAllBytes());
        }
        return m;
    }
}
