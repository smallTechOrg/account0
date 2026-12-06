package com.account0.zer0;

import com.account0.TestSupport;
import com.account0.common.Tenant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ACCOUNT0_ZER0_ISSUER / ACCOUNT0_MCP_TOKEN unset: today's local single-tenant mode, no login, /mcp disabled. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestSupport.FakeLlmConfig.class)
class LocalModeTest {
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { TestSupport.freshDb(r); }
    @Autowired TestRestTemplate rest;

    @SuppressWarnings("unchecked")
    @Test void meSaysLocalModeAndApiNeedsNoLogin() {
        Map<String, Object> me = rest.getForObject("/api/auth/me", Map.class);
        assertThat(me).containsEntry("zer0", false).containsEntry("signedIn", false).containsEntry("role", "admin")
                .containsEntry("canCollect", false).containsEntry("collectReason", "Collect month needs Zer0 sign-in (ACCOUNT0_ZER0_ISSUER is not set)")
                .containsKeys("name", "email", "tenant");
        assertThat(rest.getForEntity("/api/gst-pack/months", String.class).getStatusCode().value()).isEqualTo(200);
        assertThat(rest.exchange("/api/company", org.springframework.http.HttpMethod.PUT, new HttpEntity<>(Map.of("legal_name", "Local Co")), Map.class).getStatusCode().value()).isEqualTo(200);
        assertThat(rest.postForEntity("/api/auth/logout", null, Map.class).getBody()).containsEntry("ok", true);
    }

    @Test void collectNeedsZer0AndMcpIsDisabled() {
        ResponseEntity<Map> c = rest.postForEntity("/api/gst-pack/2026-11/collect", null, Map.class);
        assertThat(c.getStatusCode().value()).isEqualTo(401);
        assertThat(c.getBody()).containsEntry("error", "Collect month needs Zer0 sign-in (ACCOUNT0_ZER0_ISSUER is not set)");
        HttpHeaders h = new HttpHeaders(); h.setContentType(MediaType.APPLICATION_JSON); h.setBearerAuth("anything");
        ResponseEntity<String> mcp = rest.postForEntity("/mcp", new HttpEntity<>("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}", h), String.class);
        assertThat(mcp.getStatusCode().value()).isEqualTo(404);
    }

    @org.springframework.boot.test.web.server.LocalServerPort int port;

    @Test void loginExplainsThatZer0IsNotConfigured() throws Exception {
        var http = java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NEVER).build();
        var r = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/auth/zer0/login")).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(r.statusCode()).isEqualTo(302);
        assertThat(java.net.URLDecoder.decode(r.headers().firstValue("Location").orElseThrow(), java.nio.charset.StandardCharsets.UTF_8))
                .isEqualTo("/login?error=Zer0 sign-in is not configured (ACCOUNT0_ZER0_ISSUER is not set)");
    }

    @Test void tenantDefaultsToOneAndRunAsRestores() throws Exception {
        assertThat(Tenant.current()).isEqualTo(1L);
        Tenant.runAs(7, () -> assertThat(Tenant.current()).isEqualTo(7L));
        assertThat(Tenant.current()).isEqualTo(1L);
        assertThat(Tenant.callAs(3, () -> Tenant.callAs(4, Tenant::current) + Tenant.current())).isEqualTo(7L);
        assertThat(Tenant.current()).isEqualTo(1L);
    }
}
