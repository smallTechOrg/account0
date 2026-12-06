package com.account0.llm;

import com.account0.TestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/** router0 provider + request id land in the llm_call ledger; /api/llm/ping uses the cheap model. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestSupport.FakeLlmConfig.class)
class LlmGatewayLedgerTest {
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { TestSupport.freshDb(r); }
    @Autowired LlmGateway gw;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestSupport.FakeTransport fake;
    @Autowired TestRestTemplate rest;
    @Autowired LlmProperties props;
    @Autowired com.account0.common.SettingsService settings;

    @Test void okCallRecordsProviderAndRequestId() throws Exception {
        fake.responder = r -> new LlmResponse("hello", 1000, 20, "end_turn", "anthropic", "req-123");
        gw.call(new LlmRequest("claude-haiku-5-5", "ledger-test", "x:1", null, List.of(Map.of("type", "text", "text", "hi")), 10));
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM llm_call WHERE purpose='ledger-test' ORDER BY id DESC LIMIT 1");
        assertThat(row.get("status")).isEqualTo("OK");
        assertThat(row.get("provider")).isEqualTo("anthropic");
        assertThat(row.get("request_id")).isEqualTo("req-123");
        assertThat(((Number) row.get("input_tokens")).longValue()).isEqualTo(1000);
        assertThat(gw.recent(1).get(0)).containsEntry("request_id", "req-123");
    }

    @Test void fourArgResponseLeavesProviderNull() throws Exception {
        fake.responder = r -> new LlmResponse("hello", 1, 1, "end_turn");
        gw.call(new LlmRequest("claude-haiku-5-5", "ledger-null", null, null, List.of(Map.of("type", "text", "text", "hi")), 10));
        Map<String, Object> row = jdbc.queryForMap("SELECT provider, request_id FROM llm_call WHERE purpose='ledger-null'");
        assertThat(row.get("provider")).isNull();
        assertThat(row.get("request_id")).isNull();
    }

    @Test void transportErrorIsLedgeredWithMessage() {
        LlmGateway g = new LlmGateway(req -> { throw new LlmException("router0 budget/credits exhausted"); }, props, jdbc, settings);
        assertThatThrownBy(() -> g.call(new LlmRequest("claude-haiku-5-5", "ledger-err", null, null, List.of(), 10)))
                .hasMessage("router0 budget/credits exhausted");
        Map<String, Object> row = jdbc.queryForMap("SELECT status, error, provider FROM llm_call WHERE purpose='ledger-err'");
        assertThat(row.get("status")).isEqualTo("ERROR");
        assertThat(row.get("error")).isEqualTo("router0 budget/credits exhausted");
        assertThat(row.get("provider")).isNull();
    }

    @Test void pingUsesCheapModel() {
        fake.responder = r -> new LlmResponse("OK", 12, 1, "end_turn", "anthropic", "req-ping");
        Map<?, ?> m = rest.postForObject("/api/llm/ping", null, Map.class);
        assertThat(m.get("ok")).isEqualTo(true);
        assertThat(m.get("reply")).isEqualTo("OK");
        assertThat(m.get("model")).isEqualTo("claude-haiku-5-5");
        assertThat(m.get("requestId")).isEqualTo("req-ping");
        assertThat(fake.requests.get(fake.requests.size() - 1).model()).isEqualTo("claude-haiku-5-5");
    }
}
