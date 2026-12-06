package com.account0.gstpack;

import com.account0.TestSupport;
import com.account0.fixtures.FixtureGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

import static com.account0.gstpack.PackFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

/** No company profile: GSTIN/name rules are skipped, only the AI's our_role (≥ 0.8) can decide; the view says profileSet:false. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestSupport.FakeLlmConfig.class)
class PackNoProfileTest {
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { TestSupport.freshDb(r); }
    @Autowired TestRestTemplate rest;
    @Autowired TestSupport.FakeTransport fake;

    @Test void onlyAiDecidesWithoutProfile() throws Exception {
        fake.responder = PackFixtures.RESPONDER;
        String ourG = FixtureGenerator.OUR_GSTIN;
        byte[] ai = canned(pdf("np-ai"), inv().sup("Some Vendor", FixtureGenerator.VENDOR_GSTIN).rec("Us", ourG).role("RECIPIENT", 0.85).no("NP-1").date("2026-07-02").amounts("100.00", null, null, "18.00", "118.00").json());
        byte[] none = canned(pdf("np-none"), inv().sup(FixtureGenerator.OUR_NAME, ourG).rec("Them", null).role("SUPPLIER", 0.6).no("NP-2").date("2026-07-03").amounts("100.00", null, null, "18.00", "118.00").json());
        Map<String, Object> up = upload(rest, "2026-07", new LinkedHashMap<>(Map.of("ai.pdf", ai, "none.pdf", none)));
        awaitBatch(rest, up.get("batchId"));
        Map<String, Object> v = month(rest, "2026-07");
        assertThat(v.get("profileSet")).isEqualTo(false);
        Map<String, Object> row = byInvoiceNo(v, "in", "NP-1");
        assertThat(row.get("directionSource")).isEqualTo("AI");
        // our GSTIN printed as supplier, but no profile → rule 1 skipped; AI confidence 0.6 < 0.8 → needs direction
        assertThat(list(v, "needsDirection")).extracting(x -> x.get("invoiceNo")).containsExactly("NP-2");
        assertThat(list(v, "out")).isEmpty();
        // the user picks a direction for the needs-direction row
        Map<String, Object> picked = rest.postForObject("/api/gst-pack/items/" + list(v, "needsDirection").get(0).get("id") + "/direction", Map.of("direction", "OUT"), Map.class);
        assertThat(picked).containsEntry("direction", "OUT").containsEntry("directionSource", "USER").containsEntry("party", "Them");
        assertThat(totals(month(rest, "2026-07"), "out")).containsEntry("count", 1).containsEntry("totalPaise", 11800);
    }
}
