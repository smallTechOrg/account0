package com.account0.gstpack;

import com.account0.TestSupport;
import com.account0.common.AppClock;
import com.account0.common.Timestamps;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** C20 expiry follows the app clock: with ACCOUNT0_CLOCK_OFFSET_DAYS=31 a link expiring in 30 real days is already gone. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestSupport.FakeLlmConfig.class)
class CaClockOffsetTest {
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        TestSupport.freshDb(r);
        r.add("account0.clock-offset-days", () -> "31");
    }
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired AppClock clock;

    String link(Instant expires) {
        String token = "offset-" + UUID.randomUUID();
        jdbc.update("INSERT INTO ca_share_link(tenant_id, period, token_hash, created_by, created_at, expires_at) VALUES (1,'2026-11',?,'local',?,?)",
                ShareLinkService.hash(token), Timestamps.format(Instant.now()), Timestamps.format(expires));
        return token;
    }

    @SuppressWarnings("rawtypes")
    @Test void expiryUsesTheShiftedClock() {
        assertThat(clock.offsetDays()).isEqualTo(31);
        String soon = link(Instant.now().plus(Duration.ofDays(30)));
        ResponseEntity<Map> gone = rest.getForEntity("/api/ca/" + soon, Map.class);
        assertThat(gone.getStatusCode().value()).isEqualTo(410);
        assertThat(gone.getBody()).containsEntry("error", "expired");
        assertThat(gone.getHeaders().getFirst("Cache-Control")).isEqualTo("no-store");

        String later = link(Instant.now().plus(Duration.ofDays(40)));
        ResponseEntity<Map> ok = rest.getForEntity("/api/ca/" + later, Map.class);
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getBody()).containsEntry("period", "2026-11");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ca_share_access", Integer.class)).isEqualTo(1);

        // a new link's expiry is computed from the shifted clock: 30 days after app-now = ~61 real days
        ResponseEntity<Map> created = rest.postForEntity("/api/gst-pack/2026-11/share-links", Map.of("expiresInDays", 30), Map.class);
        assertThat(created.getStatusCode().value()).isEqualTo(200);
        Instant exp = Instant.parse((String) created.getBody().get("expiresAt"));
        assertThat(Duration.between(Instant.now(), exp).toDays()).isBetween(60L, 61L);
    }
}
