package com.account0.gstpack;

import com.account0.TestSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/** C21 expected documents CRUD (/api/gst-pack/expected-docs) and its effect on the gate seed's October hints. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestSupport.FakeLlmConfig.class, GapHintTest.FixedClock.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExpectedDocsTest {
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { TestSupport.freshDb(r); }
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;

    static final String GC_OCT = "Google Cloud tax invoice for October 2026 not found — download it from Cloud Console → Billing → Invoices →"
            + " 'All tax and statutory documents' (available by the 5th working day) and upload it here.";

    @BeforeAll void seed() { new GapHintTest.Seed(jdbc).gate(); }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> list() {
        ResponseEntity<Object> r = rest.getForEntity("/api/gst-pack/expected-docs", Object.class);
        assertThat(r.getStatusCode().value()).as(String.valueOf(r.getBody())).isEqualTo(200);
        assertThat(r.getBody()).as("GET /expected-docs must not be routed to the month view").isInstanceOf(List.class);
        return (List<Map<String, Object>>) r.getBody();
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> hints(String period) {
        return (List<Map<String, Object>>) rest.getForObject("/api/gst-pack/" + period, Map.class).get("hints");
    }

    List<String> texts(String period) { return hints(period).stream().map(h -> (String) h.get("text")).toList(); }

    ResponseEntity<Map> post(String path, Object body) { return rest.postForEntity("/api/gst-pack/expected-docs" + path, body, Map.class); }
    ResponseEntity<Map> delete(String key) { return rest.exchange("/api/gst-pack/expected-docs/" + key, HttpMethod.DELETE, HttpEntity.EMPTY, Map.class); }

    @Test void builtinListedFirstAndCanBeDisabledButNotDeleted() {
        Map<String, Object> gc = list().get(0);
        assertThat(gc).containsEntry("key", "google-cloud").containsEntry("label", "Google Cloud tax invoice").containsEntry("builtin", true)
                .containsEntry("enabled", true).containsEntry("matchNames", List.of("Google Cloud India", "Google Cloud"));
        assertThat(texts("2026-10")).contains(GC_OCT);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM gst_pack_expected_doc WHERE doc_key='google-cloud'", Integer.class)).isZero();   // code built-in, no row yet

        ResponseEntity<Map> off = post("/google-cloud/enabled", Map.of("enabled", false));
        assertThat(off.getStatusCode().value()).isEqualTo(200);
        assertThat(off.getBody()).containsEntry("key", "google-cloud").containsEntry("enabled", false).containsEntry("builtin", true);
        assertThat(list().get(0)).containsEntry("enabled", false);
        // the October hint is gone; without it the Google Cloud recurring-vendor hint is no longer suppressed
        assertThat(hints("2026-10")).extracting(h -> h.get("kind")).containsExactly("RECURRING_VENDOR", "BODY_ONLY");
        assertThat(texts("2026-10").get(0)).isEqualTo("No invoice from Google Cloud India Pvt Ltd this month (seen Aug, Sep)");

        assertThat(post("/google-cloud/enabled", Map.of("enabled", true)).getBody()).containsEntry("enabled", true);
        assertThat(hints("2026-10")).extracting(h -> h.get("kind")).containsExactly("EXPECTED_DOC", "BODY_ONLY");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM gst_pack_expected_doc WHERE doc_key='google-cloud' AND builtin", Integer.class)).isEqualTo(1);

        ResponseEntity<Map> del = delete("google-cloud");
        assertThat(del.getStatusCode().value()).isEqualTo(400);
        assertThat(del.getBody()).containsEntry("error", "Built-in entries can be disabled, not deleted");
    }

    @Test void customEntriesProduceHintsAndCanBeToggledAndDeleted() {
        ResponseEntity<Map> c = post("", Map.of("label", "AWS invoice", "matchNames", List.of(" Amazon Web Services ", "AWS India")));
        assertThat(c.getStatusCode().value()).as(String.valueOf(c.getBody())).isEqualTo(200);
        String key = (String) c.getBody().get("key");
        assertThat(key).matches("custom-\\d+");
        assertThat(c.getBody()).containsEntry("label", "AWS invoice").containsEntry("matchNames", List.of("Amazon Web Services", "AWS India"))
                .containsEntry("builtin", false).containsEntry("enabled", true).containsEntry("hintText", null);

        Map<String, Object> withText = post("", Map.of("label", "Zoom statement", "matchNames", List.of("Zoom"), "hintText", "Get the Zoom statement for {month} from zoom.us")).getBody();
        // matches a present In invoice (Cloudly is in October): no hint
        post("", Map.of("label", "Cloudly bill", "matchNames", List.of("cloudly software")));

        List<Map<String, Object>> h = hints("2026-10");
        assertThat(h).extracting(x -> x.get("text")).containsExactly(
                "AWS invoice for October 2026 not found — upload it here.",
                GC_OCT,
                "Get the Zoom statement for October 2026 from zoom.us",
                h.get(3).get("text"));
        assertThat(h.get(0)).containsEntry("key", "expected:" + key).containsEntry("kind", "EXPECTED_DOC");
        assertThat(h.get(3)).containsEntry("kind", "BODY_ONLY");
        assertThat(list()).extracting(x -> x.get("key")).first().isEqualTo("google-cloud");

        assertThat(post("/" + key + "/enabled", Map.of("enabled", false)).getBody()).containsEntry("enabled", false);
        assertThat(texts("2026-10")).doesNotContain("AWS invoice for October 2026 not found — upload it here.");

        ResponseEntity<Map> d = delete(key);
        assertThat(d.getStatusCode().value()).isEqualTo(200);
        assertThat(d.getBody()).containsEntry("ok", true);
        assertThat(list()).extracting(x -> x.get("key")).doesNotContain(key);
        assertThat(delete(key).getStatusCode().value()).isEqualTo(404);
        assertThat(delete((String) withText.get("key")).getStatusCode().value()).isEqualTo(200);
        assertThat(texts("2026-10")).noneMatch(t -> t.contains("Zoom"));
    }

    @Test void badInputAndUnknownKeys() {
        assertThat(post("", Map.of("matchNames", List.of("X"))).getStatusCode().value()).isEqualTo(400);
        assertThat(post("", Map.of("label", " ", "matchNames", List.of("X"))).getStatusCode().value()).isEqualTo(400);
        assertThat(post("", Map.of("label", "L", "matchNames", List.of())).getStatusCode().value()).isEqualTo(400);
        assertThat(post("", Map.of("label", "L", "matchNames", List.of(""))).getStatusCode().value()).isEqualTo(400);
        assertThat(post("", Map.of("label", "L", "matchNames", List.of("---"))).getStatusCode().value()).isEqualTo(400);
        assertThat(post("", Map.of("label", "L", "matchNames", "X")).getStatusCode().value()).isEqualTo(400);
        assertThat(post("", Map.of("label", "L", "matchNames", List.of(1))).getStatusCode().value()).isEqualTo(400);
        assertThat(post("", Map.of("label", "L", "matchNames", List.of("X"), "hintText", 5)).getStatusCode().value()).isEqualTo(400);
        assertThat(post("/google-cloud/enabled", Map.of("enabled", "no")).getStatusCode().value()).isEqualTo(400);
        assertThat(post("/custom-999999/enabled", Map.of("enabled", true)).getStatusCode().value()).isEqualTo(404);
        assertThat(delete("custom-999999").getStatusCode().value()).isEqualTo(404);
        assertThat(delete("nonsense").getStatusCode().value()).isEqualTo(404);
        assertThat(list()).noneMatch(x -> "L".equals(x.get("label")));
    }
}
