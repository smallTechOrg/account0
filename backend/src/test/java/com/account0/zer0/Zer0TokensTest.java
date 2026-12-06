package com.account0.zer0;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jwt.JWTClaimsSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Contract v1 A/B verifier checks against a fake issuer (own FakeZer0 so key rotation does not disturb other tests). */
class Zer0TokensTest {
    static final FakeZer0 Z = new FakeZer0();
    static final FakeZer0.Person EDITOR = new FakeZer0.Person("u_1", "a@acme.test", "A", "acme", "editor");
    Zer0Issuer issuer;
    Zer0Tokens tokens;

    Zer0Tokens tokens(String servedTenant) {
        Zer0Properties p = new Zer0Properties("http://127.0.0.1:3710", Z.issuer + "/", "account0", "x", servedTenant, "acme");
        issuer = new Zer0Issuer(p, new ObjectMapper());
        issuer.minRefetch = Duration.ZERO;
        return new Zer0Tokens(p, issuer);
    }

    @BeforeEach void setUp() { tokens = tokens(null); }

    Zer0Tokens.Identity ok(String jwt) { return tokens.verify(jwt, Zer0Tokens.Kind.IDENTITY, null); }
    void refused(String jwt, String reasonPart) {
        assertThatThrownBy(() -> ok(jwt)).isInstanceOf(Zer0Exception.InvalidToken.class).hasMessageContaining(reasonPart);
    }

    @Test void validIdentity() {
        Zer0Tokens.Identity id = ok(Z.identity(EDITOR));
        assertThat(id.sub()).isEqualTo("u_1");
        assertThat(id.tenant()).isEqualTo("acme");
        assertThat(id.role()).isEqualTo("editor");
        assertThat(id.email()).isEqualTo("a@acme.test");
        assertThat(id.linked()).isTrue();
    }

    @Test void wrongAudience() { refused(Z.sign(Z.claims("sales0", EDITOR, 300).build()), "meant for another agent"); }

    @Test void wrongIssuer() { refused(Z.sign(Z.claims("account0", EDITOR, 300).issuer("https://evil.example").build()), "another issuer"); }

    @Test void expiredBeyondSkew() {
        Instant now = Instant.now();
        refused(Z.sign(Z.claims("account0", EDITOR, 300).issueTime(Date.from(now.minusSeconds(400))).expirationTime(Date.from(now.minusSeconds(100))).build()), "expired");
    }

    @Test void expiredWithinSkewStillAccepted() {
        Instant now = Instant.now();
        assertThat(ok(Z.sign(Z.claims("account0", EDITOR, 300).issueTime(Date.from(now.minusSeconds(320))).expirationTime(Date.from(now.minusSeconds(20))).build())).sub()).isEqualTo("u_1");
    }

    @Test void issuedInTheFuture() {
        Instant now = Instant.now();
        refused(Z.sign(Z.claims("account0", EDITOR, 300).issueTime(Date.from(now.plusSeconds(120))).expirationTime(Date.from(now.plusSeconds(300))).build()), "future");
    }

    @Test void lifetimeLimits() {
        refused(Z.sign(Z.claims("account0", EDITOR, 301).build()), "longer than 300");
        // an ID token may live up to 600 s (contract B: ≤ 10 min), with the nonce
        String id = Z.sign(Z.claims("account0", EDITOR, 600).claim("nonce", "n1").build());
        assertThat(tokens.verify(id, Zer0Tokens.Kind.ID_TOKEN, "n1").sub()).isEqualTo("u_1");
        String tooLong = Z.sign(Z.claims("account0", EDITOR, 601).claim("nonce", "n1").build());
        assertThatThrownBy(() -> tokens.verify(tooLong, Zer0Tokens.Kind.ID_TOKEN, "n1")).hasMessageContaining("longer than 600");
    }

    @Test void nonceMismatchOrMissing() {
        String id = Z.sign(Z.claims("account0", EDITOR, 300).claim("nonce", "n1").build());
        assertThatThrownBy(() -> tokens.verify(id, Zer0Tokens.Kind.ID_TOKEN, "n2")).hasMessageContaining("nonce");
        String noNonce = Z.sign(Z.claims("account0", EDITOR, 300).build());
        assertThatThrownBy(() -> tokens.verify(noNonce, Zer0Tokens.Kind.ID_TOKEN, "n1")).hasMessageContaining("nonce");
    }

    @Test void wrongTyp() { refused(Z.sign(Z.claims("account0", EDITOR, 300).claim("typ", "id_token").build()), "typ"); }

    @Test void identityWithoutTypRefused() { refused(Z.sign(Z.claims("account0", EDITOR, 300).claim("typ", null).build()), "typ"); }

    @Test void idTokenWithoutTypAccepted() {   // the real Zer0 mints ID tokens with no typ claim
        String id = Z.sign(Z.claims("account0", EDITOR, 300).claim("typ", null).claim("nonce", "n1").build());
        assertThat(tokens.verify(id, Zer0Tokens.Kind.ID_TOKEN, "n1").sub()).isEqualTo("u_1");
        String withTyp = Z.sign(Z.claims("account0", EDITOR, 300).claim("nonce", "n1").build());
        assertThat(tokens.verify(withTyp, Zer0Tokens.Kind.ID_TOKEN, "n1").sub()).isEqualTo("u_1");
    }

    @Test void idTokenWithWrongTypRefused() {
        String id = Z.sign(Z.claims("account0", EDITOR, 300).claim("typ", "id_token").claim("nonce", "n1").build());
        assertThatThrownBy(() -> tokens.verify(id, Zer0Tokens.Kind.ID_TOKEN, "n1")).isInstanceOf(Zer0Exception.InvalidToken.class).hasMessageContaining("typ");
    }

    @Test void badSignature() {
        // signed by an attacker key that claims the issuer's kid
        String forged = FakeZer0.sign(Z.claims("account0", EDITOR, 300).build(), FakeZer0.newKey(Z.key.getKeyID()));
        refused(forged, "bad signature");
    }

    @Test void unknownKidRefetchesOnce() {
        ok(Z.identity(EDITOR));                       // warms the JWKS cache
        int before = Z.jwksFetches.get();
        Z.rotate("k-rotated-" + System.nanoTime());   // Zer0 rotated its key
        assertThat(ok(Z.identity(EDITOR)).sub()).isEqualTo("u_1");
        assertThat(Z.jwksFetches.get() - before).isEqualTo(1);
        // a kid Zer0 does not publish at all: one more refetch, then refused
        int b2 = Z.jwksFetches.get();
        refused(FakeZer0.sign(Z.claims("account0", EDITOR, 300).build(), FakeZer0.newKey("nobody-knows")), "unknown key");
        assertThat(Z.jwksFetches.get() - b2).isEqualTo(1);
    }

    @Test void wrongTenantWhenDeploymentServesOne() {
        Zer0Tokens only = tokens("smalltech");
        assertThatThrownBy(() -> only.verify(Z.identity(EDITOR), Zer0Tokens.Kind.IDENTITY, null))
                .hasMessageContaining("serves the Zer0 tenant smalltech, not acme");
        refused(Z.sign(Z.claims("account0", EDITOR, 300).claim("tenant", "Not A Slug").build()), "no valid tenant");
    }

    @Test void garbageAndMissing() {
        refused("not-a-jwt", "not a signed token");
        assertThatThrownBy(() -> ok(null)).hasMessageContaining("No Zer0 identity");
    }

    @Test void rolesHighestWins() {
        assertThat(Zer0Tokens.highest(List.of("viewer", "admin", "editor"))).isEqualTo("admin");
        assertThat(Zer0Tokens.highest(List.of("owner"))).isNull();
        assertThat(Zer0Tokens.atLeast("editor", "viewer")).isTrue();
        assertThat(Zer0Tokens.atLeast("viewer", "editor")).isFalse();
        assertThat(Zer0Tokens.atLeast(null, "viewer")).isFalse();
        JWTClaimsSet noRole = Z.claims("account0", new FakeZer0.Person("u_2", null, null, "acme", null), 300).build();
        assertThat(ok(Z.sign(noRole)).role()).isNull();
    }

    @Test void plainReasonsFromZer0Errors() {
        assertThat(TokenExchangeClient.plainReason("invalid_target", "account0 is not allowed to call inbox0 in acme. Ask a Zer0 admin to enable the agent link."))
                .isEqualTo("account0 is not allowed to call inbox0 in acme. Ask a Zer0 admin to enable the agent link.");
        assertThat(TokenExchangeClient.plainReason("invalid_grant", null)).contains("sign out and in again");
        assertThat(TokenExchangeClient.plainReason("invalid_scope", "")).contains("enable the agent link");
        assertThat(TokenExchangeClient.plainReason("invalid_client", null)).contains("ACCOUNT0_ZER0_CLIENT_SECRET");
        assertThat(TokenExchangeClient.plainReason("invalid_target", null)).contains("Ask a Zer0 admin");
    }
}
