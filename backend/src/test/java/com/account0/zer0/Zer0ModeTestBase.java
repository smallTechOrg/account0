package com.account0.zer0;

import com.account0.TestSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared Spring context in Zer0 mode (one context for every subclass): account0 against {@link FakeZer0} (issuer),
 * {@link FakeInbox0} (Collect month) and the fake LLM transport. Tenant 1 = Zer0 tenant {@code acme}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestSupport.FakeLlmConfig.class)
public abstract class Zer0ModeTestBase {
    public static final FakeZer0 ZER0 = new FakeZer0();
    public static final FakeInbox0 INBOX0 = new FakeInbox0(ZER0);
    public static final String MCP_TOKEN = "mcp-test-token-0123456789";
    public static final String PUBLIC_URL = "http://127.0.0.1:3796";

    @DynamicPropertySource
    static void zer0Props(DynamicPropertyRegistry r) {
        TestSupport.freshDb(r);
        r.add("account0.public-url", () -> PUBLIC_URL);
        r.add("account0.zer0.issuer", () -> ZER0.issuer);
        r.add("account0.zer0.client-id", () -> FakeZer0.CLIENT_ID);
        r.add("account0.zer0.client-secret", () -> FakeZer0.CLIENT_SECRET);
        r.add("account0.zer0.default-tenant", () -> "acme");
        r.add("account0.mcp.token", () -> MCP_TOKEN);
        r.add("account0.inbox0.mcp-url", () -> INBOX0.url);
        r.add("account0.inbox0.mcp-token", () -> FakeInbox0.BEARER);
        r.add("account0.collect.max-docs", () -> "8");
        r.add("account0.collect.concurrency", () -> "3");
    }

    @LocalServerPort protected int port;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected TestSupport.FakeTransport fakeLlm;
    protected final ObjectMapper om = new ObjectMapper();
    protected final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    @BeforeEach void resetFakes() { ZER0.reset(); }

    protected String base() { return "http://127.0.0.1:" + port; }

    /** HTTP call against account0 with an optional session cookie. */
    protected HttpResponse<String> call(String method, String path, String cookie, String jsonBody) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + path));
        if (cookie != null) b.header("Cookie", WebSessions.COOKIE + "=" + cookie);
        if (jsonBody != null) b.header("Content-Type", "application/json");
        b.method(method, jsonBody == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(jsonBody));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected JsonNode json(HttpResponse<String> r) throws Exception { return om.readTree(r.body()); }

    public record SignIn(HttpResponse<String> login, HttpResponse<String> authorize, HttpResponse<String> callback, String session) {}

    /**
     * Browser walk: /auth/zer0/login → fake Zer0 authorize (signs {@code person} in) → account0 callback (on the test
     * port; Zer0 redirects to ACCOUNT0_PUBLIC_URL) carrying the login cookie. {@code tamper} may rewrite the callback query.
     */
    protected SignIn signInRaw(FakeZer0.Person person, String returnTo, java.util.function.UnaryOperator<String> tamper, boolean sendLoginCookie) throws Exception {
        ZER0.nextLogin = person;
        HttpResponse<String> login = http.send(HttpRequest.newBuilder(URI.create(base() + "/auth/zer0/login" + (returnTo == null ? "" : "?return_to=" + returnTo))).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(login.statusCode()).isEqualTo(302);
        String loginCookie = cookie(login, Zer0LoginController.LOGIN_COOKIE);
        HttpResponse<String> auth = http.send(HttpRequest.newBuilder(URI.create(login.headers().firstValue("Location").orElseThrow())).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(auth.statusCode()).isEqualTo(302);
        URI cb = URI.create(auth.headers().firstValue("Location").orElseThrow());
        assertThat(cb.toString()).startsWith(PUBLIC_URL + "/auth/zer0/callback?");
        String query = tamper == null ? cb.getRawQuery() : tamper.apply(cb.getRawQuery());
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + "/auth/zer0/callback?" + query)).GET();
        if (sendLoginCookie && loginCookie != null) b.header("Cookie", Zer0LoginController.LOGIN_COOKIE + "=" + loginCookie);
        HttpResponse<String> callback = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new SignIn(login, auth, callback, cookie(callback, WebSessions.COOKIE));
    }

    /** Signs a person in and returns the account0_session cookie value. */
    protected String signIn(String sub, String tenant, String role) throws Exception {
        SignIn s = signInRaw(new FakeZer0.Person(sub, sub + "@" + tenant + ".test", "Person " + sub, tenant, role), null, null, true);
        assertThat(s.callback().statusCode()).isEqualTo(302);
        assertThat(s.callback().headers().firstValue("Location").orElse("")).isEqualTo("/");
        assertThat(s.session()).as("session cookie").isNotBlank();
        return s.session();
    }

    /** Value of a Set-Cookie with that name (null when absent or being cleared). */
    protected static String cookie(HttpResponse<?> r, String name) {
        for (String h : r.headers().allValues("Set-Cookie")) {
            if (!h.startsWith(name + "=")) continue;
            String v = h.substring(name.length() + 1, h.indexOf(';') < 0 ? h.length() : h.indexOf(';'));
            return v.isEmpty() ? null : v;
        }
        return null;
    }

    protected static List<String> setCookies(HttpResponse<?> r) { return r.headers().allValues("Set-Cookie"); }

    /** JSON-RPC POST /mcp. */
    protected HttpResponse<String> mcp(String bearer, String identity, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + "/mcp")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body instanceof String s ? s : om.writeValueAsString(body)));
        if (bearer != null) b.header("Authorization", "Bearer " + bearer);
        if (identity != null) b.header("X-Zer0-Identity", identity);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** tools/call → the JSON-RPC result node. */
    protected JsonNode tool(String identity, String name, Map<String, Object> args) throws Exception {
        HttpResponse<String> r = mcp(MCP_TOKEN, identity, Map.of("jsonrpc", "2.0", "id", 7, "method", "tools/call", "params", Map.of("name", name, "arguments", args)));
        assertThat(r.statusCode()).isEqualTo(200);
        return json(r).get("result");
    }
}
