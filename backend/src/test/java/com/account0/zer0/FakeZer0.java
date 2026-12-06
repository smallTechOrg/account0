package com.account0.zer0;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-process fake Zer0 issuer (contract v1 + v1.1) for tests: RSA key + discovery + JWKS, an authorize endpoint that
 * signs the configured person in at once (302 to redirect_uri with code + state), the token endpoint
 * (authorization_code with PKCE S256 + client_secret_basic, token exchange jwt→delegation and delegation→identity with
 * agent-link / scope checks) and revocation. Also mints arbitrary tokens for verifier tests.
 */
public class FakeZer0 {
    public static final String CLIENT_ID = "account0", CLIENT_SECRET = "fake-zer0-secret";
    public static final String LINK_REASON_FMT = "account0 is not allowed to call inbox0 in %s. Ask a Zer0 admin to enable the agent link.";

    private final HttpServer server;
    private final ObjectMapper om = new ObjectMapper();
    private final SecureRandom rng = new SecureRandom();
    public final String issuer;
    public volatile RSAKey key;

    // ---- knobs (tests set these; reset() restores defaults)
    public volatile Person nextLogin = new Person("u_gate", "gate@acme.test", "Gate Person", "acme", "editor");
    public volatile String nonceOverride, idTokenAud;
    public volatile boolean failCodeRedemption, refuseDelegation, linkEnabled = true;
    public volatile String delegationRefusalDescription;
    /** Identity lifetime (s) for delegation → identity exchanges, and after how many such exchanges delegations "expire" (-1 = never). */
    public volatile long identityLifetime = 300;
    public volatile int expireDelegationsAfter = -1;

    // ---- observations
    public final AtomicInteger jwksFetches = new AtomicInteger(), delegationExchanges = new AtomicInteger(), identityExchanges = new AtomicInteger();
    public final List<String> revoked = new CopyOnWriteArrayList<>();
    public volatile Map<String, String> lastAuthorize = Map.of();
    public final Map<String, Delegation> delegations = new ConcurrentHashMap<>();
    private final Map<String, Code> codes = new ConcurrentHashMap<>();
    private final Set<String> usedJti = ConcurrentHashMap.newKeySet();

    public record Person(String sub, String email, String name, String tenant, String role) {}
    public record Delegation(Person person, Instant expiresAt, boolean fromIdToken) {}
    record Code(Person person, String nonce, String challenge, String redirectUri) {}

    public FakeZer0() {
        try {
            key = newKey("k1");
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            issuer = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/.well-known/openid-configuration", ex -> json(ex, 200, Map.of(
                    "issuer", issuer, "authorization_endpoint", issuer + "/oauth2/authorize", "token_endpoint", issuer + "/oauth2/token",
                    "jwks_uri", issuer + "/.well-known/jwks.json", "revocation_endpoint", issuer + "/oauth2/revoke",
                    "grant_types_supported", List.of("authorization_code", "urn:ietf:params:oauth:grant-type:token-exchange"),
                    "token_endpoint_auth_methods_supported", List.of("client_secret_basic"))));
            server.createContext("/.well-known/jwks.json", ex -> { jwksFetches.incrementAndGet(); send(ex, 200, new JWKSet(key.toPublicJWK()).toString()); });
            server.createContext("/oauth2/authorize", this::authorize);
            server.createContext("/oauth2/token", this::token);
            server.createContext("/oauth2/revoke", this::revoke);
            server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "fake-zer0"); t.setDaemon(true); return t; }));
            server.start();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    public void reset() {
        nextLogin = new Person("u_gate", "gate@acme.test", "Gate Person", "acme", "editor");
        nonceOverride = null; idTokenAud = null; failCodeRedemption = false; refuseDelegation = false; linkEnabled = true;
        delegationRefusalDescription = null; identityLifetime = 300; expireDelegationsAfter = -1;
    }

    public static RSAKey newKey(String kid) {
        try { return new RSAKeyGenerator(2048).keyID(kid).generate(); } catch (Exception e) { throw new RuntimeException(e); }
    }

    /** Key rotation: new active key with a new kid (the old one disappears from the JWKS). */
    public void rotate(String kid) { key = newKey(kid); }

    // ------------------------------------------------------------------ minting
    public JWTClaimsSet.Builder claims(String aud, Person p, long lifetimeS) {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder().issuer(issuer).audience(aud).subject(p.sub()).claim("email", p.email()).claim("name", p.name())
                .claim("tenant", p.tenant()).claim("roles", p.role() == null ? List.of() : List.of(p.role())).claim("typ", "zer0-identity")
                .claim("linked", true).issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(lifetimeS))).jwtID(UUID.randomUUID().toString());
    }

    public String sign(JWTClaimsSet c) { return sign(c, key); }

    public static String sign(JWTClaimsSet c, RSAKey k) {
        try {
            SignedJWT j = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(k.getKeyID()).type(JOSEObjectType.JWT).build(), c);
            j.sign(new RSASSASigner(k));
            return j.serialize();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    /** An X-Zer0-Identity as Zer0 sends it to account0 on MCP calls (aud account0, 300 s). */
    public String identity(Person p) { return sign(claims(CLIENT_ID, p, 300).build()); }

    // ------------------------------------------------------------------ endpoints
    private void authorize(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex.getRequestURI().getRawQuery());
        lastAuthorize = q;
        if (!CLIENT_ID.equals(q.get("client_id")) || q.get("redirect_uri") == null) { send(ex, 400, "unknown client"); return; }
        if (!"S256".equals(q.get("code_challenge_method")) || q.get("code_challenge") == null || !"code".equals(q.get("response_type"))) {
            redirect(ex, q.get("redirect_uri") + "?error=invalid_request&state=" + enc(q.get("state"))); return;
        }
        String code = random();
        codes.put(code, new Code(nextLogin, q.get("nonce"), q.get("code_challenge"), q.get("redirect_uri")));
        redirect(ex, q.get("redirect_uri") + "?code=" + enc(code) + "&state=" + enc(q.get("state")));
    }

    private void token(HttpExchange ex) throws IOException {
        if (!clientOk(ex)) { json(ex, 401, Map.of("error", "invalid_client", "error_description", "Unknown client or wrong secret")); return; }
        Map<String, String> f = query(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        String grant = f.get("grant_type");
        if ("authorization_code".equals(grant)) { codeGrant(ex, f); return; }
        if ("urn:ietf:params:oauth:grant-type:token-exchange".equals(grant)) { exchange(ex, f); return; }
        json(ex, 400, Map.of("error", "unsupported_grant_type"));
    }

    private void codeGrant(HttpExchange ex, Map<String, String> f) throws IOException {
        Code c = codes.remove(f.getOrDefault("code", ""));
        if (failCodeRedemption || c == null) { json(ex, 400, Map.of("error", "invalid_grant", "error_description", "The sign-in code is invalid or expired")); return; }
        if (!c.redirectUri().equals(f.get("redirect_uri")) || !c.challenge().equals(s256(f.getOrDefault("code_verifier", "")))) {
            json(ex, 400, Map.of("error", "invalid_grant", "error_description", "PKCE verification failed")); return;
        }
        JWTClaimsSet.Builder b = claims(idTokenAud != null ? idTokenAud : CLIENT_ID, c.person(), 300)
                .claim("nonce", nonceOverride != null ? nonceOverride : c.nonce()).claim("email_verified", true)
                .claim("typ", null);   // like the real Zer0: ID tokens carry no typ (told apart by nonce)
        json(ex, 200, Map.of("access_token", random(), "token_type", "Bearer", "expires_in", 300, "scope", "openid email profile", "id_token", sign(b.build())));
    }

    private void exchange(HttpExchange ex, Map<String, String> f) throws IOException {
        String type = f.get("subject_token_type"), requested = f.getOrDefault("requested_token_type", "urn:ietf:params:oauth:token-type:jwt");
        if ("urn:ietf:params:oauth:token-type:jwt".equals(type) && "urn:zer0:params:oauth:token-type:delegation".equals(requested)) {
            delegationExchanges.incrementAndGet();
            if (refuseDelegation) { json(ex, 400, Map.of("error", "invalid_grant", "error_description", Objects.requireNonNullElse(delegationRefusalDescription, "The sign-in token was already used"))); return; }
            JWTClaimsSet c;
            try {
                SignedJWT j = SignedJWT.parse(f.get("subject_token"));
                if (!j.verify(new RSASSAVerifier(key.toRSAPublicKey()))) throw new IllegalStateException("sig");
                c = j.getJWTClaimsSet();
            } catch (Exception e) { json(ex, 400, Map.of("error", "invalid_grant", "error_description", "The subject token is not valid")); return; }
            if (!c.getAudience().contains(CLIENT_ID) || c.getExpirationTime().toInstant().isBefore(Instant.now()) || !usedJti.add(c.getJWTID())) {
                json(ex, 400, Map.of("error", "invalid_grant", "error_description", "The subject token is expired or was already exchanged")); return;
            }
            boolean fromId = c.getClaim("nonce") != null;
            @SuppressWarnings("unchecked") List<String> roles = (List<String>) c.getClaim("roles");
            Person p = new Person(c.getSubject(), (String) c.getClaim("email"), (String) c.getClaim("name"), (String) c.getClaim("tenant"), roles.isEmpty() ? null : roles.get(0));
            String token = "z0d_" + random();
            long ttl = fromId ? 12 * 3600 : 1800;
            delegations.put(token, new Delegation(p, Instant.now().plusSeconds(ttl), fromId));
            json(ex, 200, Map.of("access_token", token, "issued_token_type", "urn:zer0:params:oauth:token-type:delegation", "token_type", "N_A", "expires_in", ttl));
            return;
        }
        if ("urn:zer0:params:oauth:token-type:delegation".equals(type)) {
            int n = identityExchanges.incrementAndGet();
            if (expireDelegationsAfter >= 0 && n > expireDelegationsAfter) {
                json(ex, 400, Map.of("error", "invalid_grant", "error_description", "The delegation is expired or revoked")); return;
            }
            Delegation d = delegations.get(f.getOrDefault("subject_token", ""));
            if (d == null || revoked.contains(f.get("subject_token")) || d.expiresAt().isBefore(Instant.now())) {
                json(ex, 400, Map.of("error", "invalid_grant", "error_description", "The delegation is expired or revoked")); return;
            }
            if (!"inbox0".equals(f.get("audience"))) { json(ex, 400, Map.of("error", "invalid_target", "error_description", "Unknown agent " + f.get("audience"))); return; }
            if (!linkEnabled) { json(ex, 400, Map.of("error", "invalid_target", "error_description", String.format(LINK_REASON_FMT, d.person().tenant()))); return; }
            if (!"inbox0:invoices.read".equals(f.get("scope"))) { json(ex, 400, Map.of("error", "invalid_scope", "error_description", "Scope " + f.get("scope") + " is not allowed for account0 → inbox0")); return; }
            long life = Math.min(identityLifetime, Math.max(1, d.expiresAt().getEpochSecond() - Instant.now().getEpochSecond()));
            JWTClaimsSet c = claims("inbox0", new Person(d.person().sub(), d.person().email(), d.person().name(), d.person().tenant(), "viewer"), life)
                    .claim("act", Map.of("sub", CLIENT_ID)).claim("scope", "inbox0:invoices.read").build();
            json(ex, 200, Map.of("access_token", sign(c), "issued_token_type", "urn:ietf:params:oauth:token-type:jwt", "token_type", "N_A", "expires_in", life, "scope", "inbox0:invoices.read"));
            return;
        }
        json(ex, 400, Map.of("error", "invalid_request", "error_description", "Unsupported token type combination"));
    }

    private void revoke(HttpExchange ex) throws IOException {
        if (!clientOk(ex)) { json(ex, 401, Map.of("error", "invalid_client")); return; }
        Map<String, String> f = query(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        if (f.get("token") != null) revoked.add(f.get("token"));
        send(ex, 200, "");
    }

    // ------------------------------------------------------------------ helpers
    private boolean clientOk(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h == null || !h.startsWith("Basic ")) return false;
        String[] idSecret = new String(Base64.getDecoder().decode(h.substring(6)), StandardCharsets.UTF_8).split(":", 2);
        return idSecret.length == 2 && CLIENT_ID.equals(URLDecoder.decode(idSecret[0], StandardCharsets.UTF_8))
                && CLIENT_SECRET.equals(URLDecoder.decode(idSecret[1], StandardCharsets.UTF_8));
    }

    public static String s256(String v) {
        try { return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.US_ASCII))); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    public static Map<String, String> query(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            if (i < 0) continue;
            m.put(URLDecoder.decode(kv.substring(0, i), StandardCharsets.UTF_8), URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    private String random() { byte[] b = new byte[32]; rng.nextBytes(b); return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
    private static String enc(String s) { return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8); }

    private void redirect(HttpExchange ex, String location) throws IOException {
        ex.getResponseHeaders().add("Location", location);
        ex.sendResponseHeaders(302, -1);
        ex.close();
    }

    private void json(HttpExchange ex, int status, Object body) throws IOException {
        ex.getResponseHeaders().add("Content-Type", "application/json");
        send(ex, status, om.writeValueAsString(body));
    }

    static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        if (b.length > 0) ex.getResponseBody().write(b);
        ex.close();
    }

    public URI uri(String path) { return URI.create(issuer + path); }
}
