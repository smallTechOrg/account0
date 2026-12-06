package com.account0.gstpack;

import com.account0.extraction.ExtractionMapper;
import com.account0.fixtures.FixtureGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.*;

import static com.account0.gstpack.PackFixtures.inv;
import static org.assertj.core.api.Assertions.assertThat;

/** Pure pack rules: direction order, skip routing, dedupe key normalisation, ZIP file names. */
class PackRulesTest {
    static final ObjectMapper OM = new ObjectMapper();
    static final String OUR = FixtureGenerator.OUR_NAME, OURG = FixtureGenerator.OUR_GSTIN;

    static JsonNode j(PackFixtures.Inv i) throws Exception { return OM.readTree(i.json()); }

    @Test void directionRuleOrder() throws Exception {
        var gstinSup = PackIngestService.decideDirection(j(inv().sup("X", OURG).rec("Y", FixtureGenerator.BUYER_GSTIN)), OURG, OUR, null);
        assertThat(gstinSup.direction()).isEqualTo("OUT"); assertThat(gstinSup.source()).isEqualTo("GSTIN"); assertThat(gstinSup.flags()).isEmpty();
        var gstinRec = PackIngestService.decideDirection(j(inv().sup("V", FixtureGenerator.VENDOR_GSTIN).rec("Y", OURG.toLowerCase())), OURG, OUR, null);
        assertThat(gstinRec.direction()).isEqualTo("IN"); assertThat(gstinRec.source()).isEqualTo("GSTIN");
        var name = PackIngestService.decideDirection(j(inv().sup("Acme Cloudworks Private Limited", null).rec("Z", null)), OURG, OUR, null);
        assertThat(name.direction()).isEqualTo("OUT"); assertThat(name.source()).isEqualTo("NAME");
        assertThat(name.flags()).extracting(f -> f.code()).containsExactly("DIRECTION_BY_NAME");
        var trade = PackIngestService.decideDirection(j(inv().sup("Shop", null).rec("Acme Brand", null)), OURG, OUR, "Acme Brand");
        assertThat(trade.direction()).isEqualTo("IN"); assertThat(trade.source()).isEqualTo("NAME");
        var ai = PackIngestService.decideDirection(j(inv().sup("Pqr Traders", null).rec("Xyz Stores", null).role("SUPPLIER", 0.8)), OURG, OUR, null);
        assertThat(ai.direction()).isEqualTo("OUT"); assertThat(ai.source()).isEqualTo("AI");
        assertThat(ai.flags()).extracting(f -> f.severity()).containsExactly("WARN");
        var lowAi = PackIngestService.decideDirection(j(inv().sup("Pqr Traders", null).rec("Xyz Stores", null).role("RECIPIENT", 0.79)), OURG, OUR, null);
        assertThat(lowAi.direction()).isNull();
        var neither = PackIngestService.decideDirection(j(inv().sup("Pqr Traders", null).rec("Xyz Stores", null).role("NEITHER", 0.99)), OURG, OUR, null);
        assertThat(neither.direction()).isNull();
        var conflict = PackIngestService.decideDirection(j(inv().sup("V", FixtureGenerator.VENDOR_GSTIN).rec("Us", OURG).role("SUPPLIER", 0.95)), OURG, OUR, null);
        assertThat(conflict.direction()).isEqualTo("IN"); assertThat(conflict.source()).isEqualTo("GSTIN");
        assertThat(conflict.flags()).extracting(f -> f.code()).containsExactly("DIRECTION_CONFLICT");
        var noProfile = PackIngestService.decideDirection(j(inv().sup(OUR, OURG).rec("B", null)), null, null, null);
        assertThat(noProfile.direction()).isNull();
    }

    @Test void skipRouting() throws Exception {
        assertThat(ExtractionMapper.skipReason(j(inv().kind("PROFORMA_INVOICE")))).isEqualTo("Proforma invoice — not a tax invoice");
        assertThat(ExtractionMapper.skipReason(j(inv().kind("QUOTATION").skip("Quotation for 3 laptops, not a bill")))).isEqualTo("Quotation for 3 laptops, not a bill");
        for (String k : List.of("PURCHASE_ORDER", "STATEMENT", "PAYMENT_CONFIRMATION", "NOT_AN_INVOICE"))
            assertThat(ExtractionMapper.skipReason(j(inv().kind(k)))).isNotBlank();
        assertThat(ExtractionMapper.skipReason(j(inv().kind("RECEIPT").no(null)))).isEqualTo("Payment receipt without invoice number");
        assertThat(ExtractionMapper.skipReason(j(inv().kind("RECEIPT").no("R-77")))).isNull();
        assertThat(ExtractionMapper.skipReason(j(inv().kind("TAX_INVOICE").no("1")))).isNull();
        assertThat(ExtractionMapper.skipReason(j(inv().kind("SOMETHING_ELSE").skip("Marketing brochure")))).isEqualTo("Marketing brochure");
        // the mapper exposes the additive fields; skip kinds get the NOT_INVOICE flag in Review
        ExtractionMapper.Result r = ExtractionMapper.map(j(inv().kind("QUOTATION").role("SUPPLIER", 0.9)), OURG, OUR);
        assertThat(r.kind()).isEqualTo("QUOTATION"); assertThat(r.ourRole()).isEqualTo("SUPPLIER"); assertThat(r.ourRoleConfidence()).isEqualTo(0.9);
        assertThat(r.skipReason()).isEqualTo("Quotation — not a tax invoice");
        assertThat(r.flags()).extracting(f -> f.code()).contains("NOT_INVOICE");
    }

    @Test void forcedDirectionMapsTheOtherSide() throws Exception {
        JsonNode doc = j(inv().sup("Vendor", FixtureGenerator.VENDOR_GSTIN).rec("Client", FixtureGenerator.BUYER_GSTIN).cur("USD").amounts("10", null, null, null, "10"));
        ExtractionMapper.Result out = ExtractionMapper.map(doc, OURG, OUR, "SALE");
        assertThat(out.header()).containsEntry("direction", "SALE").containsEntry("counterparty_name", "Client").containsEntry("counterparty_gstin", FixtureGenerator.BUYER_GSTIN);
        assertThat(out.flags()).extracting(f -> f.code()).doesNotContain("DIRECTION_UNKNOWN", "FOREIGN_VENDOR");
        ExtractionMapper.Result in = ExtractionMapper.map(doc, OURG, OUR, "PURCHASE");
        assertThat(in.header()).containsEntry("direction", "PURCHASE").containsEntry("counterparty_name", "Vendor");
        assertThat(in.flags()).extracting(f -> f.code()).contains("FOREIGN_VENDOR");
    }

    @Test void flipKeepsTheSideThatIsNotUs() throws Exception {
        String sls = PackFixtures.OTHER_GSTIN;
        // we are the recipient by NAME only (no GSTIN of ours on the bill): the counterparty is the supplier, whatever the flip
        JsonNode byName = j(inv().sup("Sri Lakshmi Stationers", sls).rec(OUR, null).no("SLS-1187"));
        assertThat(PackIngestService.usIsSupplier(byName, OURG, OUR, null)).isFalse();
        assertThat(PackIngestService.counterpartyNotUs(byName, OURG, OUR, null))
                .containsEntry("counterparty_name", "Sri Lakshmi Stationers").containsEntry("counterparty_gstin", sls).containsEntry("counterparty_country", "India");
        // trade name match counts too
        assertThat(PackIngestService.usIsSupplier(j(inv().sup("ACW Cloud", null).rec("Client", null)), OURG, OUR, "ACW Cloud")).isTrue();
        // GSTIN decides before the name: our GSTIN on the supplier side beats our name printed on the recipient side
        JsonNode gstinFirst = j(inv().sup("Some Trading Name", OURG).rec(OUR, null));
        assertThat(PackIngestService.usIsSupplier(gstinFirst, OURG, OUR, null)).isTrue();
        assertThat(PackIngestService.counterpartyNotUs(gstinFirst, OURG, OUR, null)).containsEntry("counterparty_name", OUR).containsEntry("counterparty_gstin", null);
        // neither side is us → null (caller keeps the current counterparty)
        JsonNode neither = j(inv().sup("Vendor V", FixtureGenerator.VENDOR_GSTIN).rec("Bangalore Buyer Pvt Ltd", FixtureGenerator.BUYER_GSTIN));
        assertThat(PackIngestService.usIsSupplier(neither, OURG, OUR, null)).isNull();
        assertThat(PackIngestService.counterpartyNotUs(neither, OURG, OUR, null)).isNull();
        // both sides look like us → null too
        assertThat(PackIngestService.counterpartyNotUs(j(inv().sup(OUR, null).rec(OUR, null)), OURG, OUR, null)).isNull();
        assertThat(PackIngestService.counterpartyNotUs(j(inv().sup("A", OURG).rec("B", OURG)), OURG, OUR, null)).isNull();
        // no profile at all → null
        assertThat(PackIngestService.counterpartyNotUs(byName, null, null, null)).isNull();
    }

    @Test void dedupeKeyNormalisation() {
        Map<String, Object> a = new HashMap<>(Map.of("invoice_no", "INV/0042", "counterparty_gstin", "27aadcn4321d1z5", "doc_type", "INVOICE"));
        Map<String, Object> b = new HashMap<>(Map.of("invoice_no", "inv-42", "counterparty_gstin", "27AADCN4321D1Z5", "doc_type", "INVOICE"));
        assertThat(PackIngestService.dedupeKey("IN", a)).isEqualTo(PackIngestService.dedupeKey("IN", b)).isEqualTo("IN|27AADCN4321D1Z5|INVOICE|INV42");
        assertThat(PackIngestService.dedupeKey("OUT", a)).isNotEqualTo(PackIngestService.dedupeKey("IN", a));
        Map<String, Object> cn = new HashMap<>(a); cn.put("doc_type", "CREDIT_NOTE");
        assertThat(PackIngestService.dedupeKey("IN", cn)).isNotEqualTo(PackIngestService.dedupeKey("IN", a));
        Map<String, Object> byName = new HashMap<>(Map.of("invoice_no", "007", "counterparty_name", "Cloudly, Inc.", "doc_type", "INVOICE"));
        assertThat(PackIngestService.dedupeKey("IN", byName)).isEqualTo("IN|CLOUDLYINC|INVOICE|7");
        assertThat(PackIngestService.dedupeKey(null, a)).isNull();
        assertThat(PackIngestService.dedupeKey("IN", new HashMap<>(Map.of("counterparty_name", "X")))).isNull();
        assertThat(PackIngestService.normInvoiceNo("A-1002/03")).isEqualTo("A10023");
    }

    @Test void zipFileNames() {
        Map<String, Object> it = new HashMap<>();
        it.put("invoiceDate", "2026-11-03"); it.put("party", "Ünïcode & Sons (India) Private Limited — Bengaluru Branch Office"); it.put("invoiceNo", "AB/12\\3:4*?");
        String base = PackZipService.fileBase(it);
        assertThat(base).startsWith("2026-11-03_").endsWith("_AB-12-34");
        String party = base.substring(11, base.length() - "_AB-12-34".length());
        assertThat(party).matches("[A-Za-z0-9-]+").hasSizeLessThanOrEqualTo(40).startsWith("Unicode-Sons-India");
        it.put("invoiceDate", null); it.put("party", null); it.put("invoiceNo", null);
        assertThat(PackZipService.fileBase(it)).isEqualTo("undated_unknown_no-number");
        Set<String> used = new HashSet<>();
        assertThat(PackZipService.unique("x", ".pdf", used)).isEqualTo("x.pdf");
        assertThat(PackZipService.unique("x", ".pdf", used)).isEqualTo("x_2.pdf");
        assertThat(PackZipService.unique("x", ".pdf", used)).isEqualTo("x_3.pdf");
        assertThat(PackZipService.companyName("Acme Analytics Pvt. Ltd.")).isEqualTo("Acme-Analytics-Pvt-Ltd");
        assertThat(PackZipService.companyName(null)).isEqualTo("company");
        assertThat(PackZipService.imageToPdf(PackFixtures.png("wrap"))).startsWith("%PDF".getBytes());
        assertThat(PackZipService.imageToPdf("not an image".getBytes())).isNull();
    }
}
