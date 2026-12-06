package com.account0.zer0;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

/**
 * Verifies Zer0 tokens meant for account0 (contract v1 A + B): RS256 via JWKS, {@code iss}, {@code aud} = our client id,
 * {@code exp}/{@code iat} with 60 s skew, lifetime ({@code exp − iat}) ≤ 300 s (MCP identity) or ≤ 600 s (ID token),
 * {@code typ} = {@code zer0-identity} (ID tokens: absent or {@code zer0-identity}), {@code nonce} for ID tokens, {@code tenant} (= ACCOUNT0_ZER0_TENANT when set).
 * Never logs the token.
 */
@Component
public class Zer0Tokens {
    static final long SKEW_S = 60;
    static final long MAX_IDENTITY_S = 300, MAX_ID_TOKEN_S = 600;
    static final List<String> ROLE_ORDER = List.of("viewer", "editor", "admin");

    private final Zer0Properties props;
    private final Zer0Issuer issuer;

    public Zer0Tokens(Zer0Properties props, Zer0Issuer issuer) { this.props = props; this.issuer = issuer; }

    public enum Kind { ID_TOKEN, IDENTITY }

    /** Verified person. {@code role} = highest of {@code roles}; null when the person has no role for account0. */
    public record Identity(String sub, String email, String name, String tenant, String role, List<String> roles, String jti,
                           Instant issuedAt, Instant expiresAt, Boolean linked, String slackUserId) {}

    public Identity verify(String token, Kind kind, String expectedNonce) {
        if (!props.enabled()) throw new Zer0Exception.Unavailable("account0 cannot verify Zer0 identity (ACCOUNT0_ZER0_ISSUER is not set)");
        if (token == null || token.isBlank()) throw new Zer0Exception.InvalidToken("No Zer0 identity was sent");
        SignedJWT jwt;
        try { jwt = SignedJWT.parse(token.trim()); } catch (Exception e) { throw new Zer0Exception.InvalidToken("The Zer0 identity is not a signed token"); }
        if (!JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm())) throw new Zer0Exception.InvalidToken("The Zer0 identity is not signed with RS256");
        JWK jwk = issuer.key(jwt.getHeader().getKeyID());
        if (!(jwk instanceof RSAKey rsa)) throw new Zer0Exception.InvalidToken("The Zer0 identity is signed with an unknown key");
        try {
            if (!jwt.verify(new RSASSAVerifier(rsa.toRSAPublicKey()))) throw new Zer0Exception.InvalidToken("The Zer0 identity has a bad signature");
        } catch (Zer0Exception e) { throw e; }
        catch (Exception e) { throw new Zer0Exception.InvalidToken("The Zer0 identity has a bad signature"); }

        JWTClaimsSet c;
        try { c = jwt.getJWTClaimsSet(); } catch (Exception e) { throw new Zer0Exception.InvalidToken("The Zer0 identity has unreadable claims"); }
        if (!props.issuer().equals(strip(c.getIssuer()))) throw new Zer0Exception.InvalidToken("The Zer0 identity comes from another issuer");
        if (c.getAudience() == null || !c.getAudience().contains(props.clientId()))
            throw new Zer0Exception.InvalidToken("The Zer0 identity is meant for another agent, not " + props.clientId());
        Instant now = Instant.now();
        if (c.getExpirationTime() == null || c.getIssueTime() == null) throw new Zer0Exception.InvalidToken("The Zer0 identity has no exp/iat");
        Instant exp = c.getExpirationTime().toInstant(), iat = c.getIssueTime().toInstant();
        if (!now.isBefore(exp.plusSeconds(SKEW_S))) throw new Zer0Exception.InvalidToken("The Zer0 identity has expired");
        if (iat.isAfter(now.plusSeconds(SKEW_S))) throw new Zer0Exception.InvalidToken("The Zer0 identity is issued in the future (clock skew)");
        long max = kind == Kind.ID_TOKEN ? MAX_ID_TOKEN_S : MAX_IDENTITY_S;
        if (exp.getEpochSecond() - iat.getEpochSecond() > max) throw new Zer0Exception.InvalidToken("The Zer0 identity lives longer than " + max + " s");
        // Zer0 mints ID tokens without typ (told apart by nonce); identity headers must carry typ = zer0-identity.
        String typ = str(c.getClaim("typ"));
        boolean typOk = kind == Kind.ID_TOKEN ? (typ == null || "zer0-identity".equals(typ)) : "zer0-identity".equals(typ);
        if (!typOk) throw new Zer0Exception.InvalidToken("The token is not a Zer0 identity (typ)");
        if (kind == Kind.ID_TOKEN) {
            String nonce = str(c.getClaim("nonce"));
            if (expectedNonce == null || nonce == null || !java.security.MessageDigest.isEqual(nonce.getBytes(), expectedNonce.getBytes()))
                throw new Zer0Exception.InvalidToken("Sign-in check failed (nonce mismatch) — please sign in again");
        }
        String tenant = str(c.getClaim("tenant"));
        if (tenant == null || !tenant.matches("[a-z0-9][a-z0-9-]{1,30}")) throw new Zer0Exception.InvalidToken("The Zer0 identity names no valid tenant");
        if (props.tenant() != null && !props.tenant().equals(tenant))
            throw new Zer0Exception.InvalidToken("This account0 serves the Zer0 tenant " + props.tenant() + ", not " + tenant);
        if (c.getSubject() == null || c.getSubject().isBlank()) throw new Zer0Exception.InvalidToken("The Zer0 identity names no person (sub)");
        List<String> roles = new ArrayList<>();
        Object r = c.getClaim("roles");
        if (r instanceof Collection<?> col) for (Object o : col) if (o != null) roles.add(o.toString());
        Object linked = c.getClaim("linked");
        return new Identity(c.getSubject(), str(c.getClaim("email")), str(c.getClaim("name")), tenant, highest(roles), List.copyOf(roles),
                c.getJWTID(), iat, exp, linked instanceof Boolean b ? b : null, str(c.getClaim("slack_user_id")));
    }

    /** Highest known role of the list (viewer &lt; editor &lt; admin), or null. */
    public static String highest(Collection<String> roles) {
        int best = -1;
        for (String s : roles) best = Math.max(best, ROLE_ORDER.indexOf(s == null ? "" : s.toLowerCase(Locale.ROOT)));
        return best < 0 ? null : ROLE_ORDER.get(best);
    }

    /** True when {@code role} is at least {@code needed}. */
    public static boolean atLeast(String role, String needed) {
        return role != null && ROLE_ORDER.indexOf(role) >= ROLE_ORDER.indexOf(needed);
    }

    private static String str(Object o) { return o == null ? null : o.toString(); }
    private static String strip(String s) { return s == null ? null : s.endsWith("/") ? s.substring(0, s.length() - 1) : s; }
}
