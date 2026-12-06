package com.account0.zer0;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;

/**
 * Zer0 discovery + JWKS (contract v1 › Issuer and keys): both cached ≤ 1 h; an unknown {@code kid} triggers one JWKS
 * refetch (at most every 10 s, so a flood of bad tokens cannot hammer Zer0).
 */
@Component
public class Zer0Issuer {
    private static final Logger log = LoggerFactory.getLogger(Zer0Issuer.class);
    static final Duration CACHE = Duration.ofHours(1);
    static final Duration MIN_REFETCH = Duration.ofSeconds(10);

    private final Zer0Properties props;
    private final ObjectMapper om;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();

    /** Minimum gap between JWKS refetches on an unknown kid (tests set 0). */
    Duration minRefetch = MIN_REFETCH;
    private Discovery discovery;
    private Instant discoveryAt = Instant.EPOCH;
    private JWKSet jwks;
    private Instant jwksAt = Instant.EPOCH;

    public Zer0Issuer(Zer0Properties props, ObjectMapper om) { this.props = props; this.om = om; }

    public record Discovery(String issuer, String authorizationEndpoint, String tokenEndpoint, String jwksUri, String revocationEndpoint) {}

    public synchronized Discovery discovery() {
        if (!props.enabled()) throw new Zer0Exception.Unavailable("Zer0 sign-in is not configured (ACCOUNT0_ZER0_ISSUER is not set)");
        if (discovery != null && Instant.now().isBefore(discoveryAt.plus(CACHE))) return discovery;
        JsonNode j = getJson(props.issuer() + "/.well-known/openid-configuration");
        String iss = text(j, "issuer");
        if (iss == null || !strip(iss).equals(props.issuer()))
            throw new Zer0Exception.Unavailable("Zer0 discovery names issuer '" + iss + "', expected '" + props.issuer() + "' (check ACCOUNT0_ZER0_ISSUER)");
        String revoke = text(j, "revocation_endpoint");
        discovery = new Discovery(props.issuer(), text(j, "authorization_endpoint"), text(j, "token_endpoint"), text(j, "jwks_uri"),
                revoke != null ? revoke : props.issuer() + "/oauth2/revoke");
        if (discovery.authorizationEndpoint() == null || discovery.tokenEndpoint() == null || discovery.jwksUri() == null)
            throw new Zer0Exception.Unavailable("Zer0 discovery is missing an endpoint");
        discoveryAt = Instant.now();
        return discovery;
    }

    /** The public key for {@code kid}; refetches the JWKS once when the kid is unknown (key rotation). Null = unknown. */
    public synchronized JWK key(String kid) {
        if (jwks == null || Instant.now().isAfter(jwksAt.plus(CACHE))) fetchJwks();
        JWK k = find(kid);
        if (k == null && !Instant.now().isBefore(jwksAt.plus(minRefetch))) {
            log.info("zer0.jwks refetch reason=unknown-kid");
            fetchJwks();
            k = find(kid);
        }
        return k;
    }

    private JWK find(String kid) {
        if (jwks == null) return null;
        if (kid == null) return jwks.getKeys().size() == 1 ? jwks.getKeys().get(0) : null;
        return jwks.getKeyByKeyId(kid);
    }

    private void fetchJwks() {
        String body = get(discovery().jwksUri());
        try { jwks = JWKSet.parse(body); }
        catch (Exception e) { throw new Zer0Exception.Unavailable("Zer0 JWKS is not readable"); }
        jwksAt = Instant.now();
    }

    private JsonNode getJson(String url) {
        try { return om.readTree(get(url)); }
        catch (Zer0Exception e) { throw e; }
        catch (Exception e) { throw new Zer0Exception.Unavailable("Zer0 discovery is not readable"); }
    }

    private String get(String url) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new Zer0Exception.Unavailable("Zer0 returned HTTP " + r.statusCode() + " for " + URI.create(url).getPath());
            return r.body();
        } catch (Zer0Exception e) { throw e; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Zer0Exception.Unavailable("Zer0 is unreachable right now — try again in a minute"); }
        catch (Exception e) { throw new Zer0Exception.Unavailable("Zer0 is unreachable right now — try again in a minute"); }
    }

    private static String text(JsonNode j, String f) { JsonNode v = j.get(f); return v == null || v.isNull() ? null : v.asText(); }
    private static String strip(String s) { return s.endsWith("/") ? s.substring(0, s.length() - 1) : s; }
}
