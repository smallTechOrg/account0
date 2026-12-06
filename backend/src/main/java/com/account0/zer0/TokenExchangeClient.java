package com.account0.zer0;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Zer0's token endpoint as account0's OIDC client (client_secret_basic): the authorization-code redemption (contract B),
 * the token exchange (v1.1 C.1: ID token / MCP identity → delegation; delegation → identity for inbox0) and revocation
 * (C.2). Zer0's {@code error_description} is a plain sentence meant for people and is passed on as the reason.
 * Tokens are never logged.
 */
@Component
public class TokenExchangeClient {
    private static final Logger log = LoggerFactory.getLogger(TokenExchangeClient.class);
    public static final String GRANT_EXCHANGE = "urn:ietf:params:oauth:grant-type:token-exchange";
    public static final String TYPE_JWT = "urn:ietf:params:oauth:token-type:jwt";
    public static final String TYPE_DELEGATION = "urn:zer0:params:oauth:token-type:delegation";
    public static final String INBOX0 = "inbox0";
    public static final String SCOPE_INVOICES = "inbox0:invoices.read";

    private final Zer0Properties props;
    private final Zer0Issuer issuer;
    private final ObjectMapper om;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();

    public TokenExchangeClient(Zer0Properties props, Zer0Issuer issuer, ObjectMapper om) { this.props = props; this.issuer = issuer; this.om = om; }

    /** An issued token and when it stops working. */
    public record Issued(String token, Instant expiresAt) {}

    /** authorization_code → the ID token (string; the caller verifies it). */
    public String redeemCode(String code, String codeVerifier) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("grant_type", "authorization_code"); f.put("code", code); f.put("redirect_uri", props.redirectUri()); f.put("code_verifier", codeVerifier);
        JsonNode j = post(issuer.discovery().tokenEndpoint(), f, "code");
        JsonNode id = j.get("id_token");
        if (id == null || id.asText().isBlank()) throw new Zer0Exception.Unavailable("Zer0 returned no ID token");
        return id.asText();
    }

    /** v1.1 C.1 exchange 1: a Zer0 jwt for account0 (ID token → 12 h, MCP identity → 30 min) → delegation token. */
    public Issued delegationFromJwt(String jwt) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("grant_type", GRANT_EXCHANGE); f.put("subject_token", jwt); f.put("subject_token_type", TYPE_JWT);
        f.put("requested_token_type", TYPE_DELEGATION);
        return issued(post(issuer.discovery().tokenEndpoint(), f, "delegation"));
    }

    /** v1.1 C.1 exchange 2: delegation → an X-Zer0-Identity for inbox0 with scope inbox0:invoices.read. */
    public Issued inbox0Identity(String delegation) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("grant_type", GRANT_EXCHANGE); f.put("subject_token", delegation); f.put("subject_token_type", TYPE_DELEGATION);
        f.put("requested_token_type", TYPE_JWT); f.put("audience", INBOX0); f.put("scope", SCOPE_INVOICES);
        return issued(post(issuer.discovery().tokenEndpoint(), f, "identity"));
    }

    /** C.2: revoke a delegation. Zer0 answers 200 always; failures are logged and ignored (logout must still work). */
    public void revoke(String delegation) {
        if (delegation == null || !props.enabled()) return;
        try {
            Map<String, String> f = Map.of("token", delegation, "token_type_hint", TYPE_DELEGATION);
            HttpResponse<String> r = send(issuer.discovery().revocationEndpoint(), f);
            log.info("zer0.revoke status={}", r.statusCode());
        } catch (Exception e) { log.warn("zer0.revoke failed: {}", e.getMessage()); }
    }

    private Issued issued(JsonNode j) {
        JsonNode t = j.get("access_token");
        if (t == null || t.asText().isBlank()) throw new Zer0Exception.Unavailable("Zer0 returned no token");
        long in = j.path("expires_in").asLong(300);
        return new Issued(t.asText(), Instant.now().plusSeconds(in));
    }

    private JsonNode post(String url, Map<String, String> form, String what) {
        HttpResponse<String> r;
        try { r = send(url, form); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Zer0Exception.Unavailable("Zer0 is unreachable right now — try again in a minute"); }
        catch (Exception e) { throw new Zer0Exception.Unavailable("Zer0 is unreachable right now — try again in a minute"); }
        JsonNode j;
        try { j = om.readTree(r.body() == null || r.body().isBlank() ? "{}" : r.body()); } catch (Exception e) { j = om.createObjectNode(); }
        if (r.statusCode() == 200) { log.info("zer0.token grant={} decision=ok", what); return j; }
        String err = j.path("error").asText(null), desc = j.path("error_description").asText(null);
        log.info("zer0.token grant={} decision=refused status={} error={}", what, r.statusCode(), err);
        if (r.statusCode() >= 500 || err == null) throw new Zer0Exception.Unavailable("Zer0 could not answer right now (HTTP " + r.statusCode() + ") — try again in a minute");
        throw new Zer0Exception.ExchangeRefused(err, plainReason(err, desc));
    }

    /** Zer0's error_description is a plain sentence ("account0 is not allowed to call inbox0 in acme. Ask a Zer0 admin to enable the agent link."); fallbacks per error code. */
    static String plainReason(String error, String description) {
        if (description != null && !description.isBlank()) return description.trim();
        return switch (error) {
            case "invalid_client" -> "Zer0 does not accept account0's client credentials (check ACCOUNT0_ZER0_CLIENT_ID / ACCOUNT0_ZER0_CLIENT_SECRET)";
            case "invalid_grant" -> "Your Zer0 authorization has expired or was revoked — sign out and in again";
            case "invalid_target" -> "You or account0 have no access to inbox0 in this organisation. Ask a Zer0 admin.";
            case "invalid_scope" -> "account0 is not allowed to read invoices from inbox0. Ask a Zer0 admin to enable the agent link.";
            default -> "Zer0 refused the request (" + error + ")";
        };
    }

    private HttpResponse<String> send(String url, Map<String, String> form) throws Exception {
        String body = form.entrySet().stream().map(e -> enc(e.getKey()) + "=" + enc(e.getValue())).collect(Collectors.joining("&"));
        String basic = Base64.getEncoder().encodeToString((enc(props.clientId()) + ":" + enc(props.clientSecret())).getBytes(StandardCharsets.UTF_8));
        return http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                .header("Authorization", "Basic " + basic).header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String s) { return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8); }
}
