package com.account0.zer0;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.net.URLDecoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** C18 web sign-in via Zer0 (contract B + v1.1 delegation at sign-in), sessions, roles and tenant mapping. */
class Zer0SignInTest extends Zer0ModeTestBase {

    static String loginError(HttpResponse<String> r) {
        assertThat(r.statusCode()).isEqualTo(302);
        String loc = r.headers().firstValue("Location").orElseThrow();
        assertThat(loc).startsWith("/login?error=");
        return URLDecoder.decode(loc.substring("/login?error=".length()), StandardCharsets.UTF_8);
    }

    @Test void loginRedirectCarriesStateNoncePkceAndBindsACookie() throws Exception {
        SignIn s = signInRaw(new FakeZer0.Person("u_a", "a@acme.test", "A", "acme", "editor"), "/gst-pack?period=2026-11", null, true);
        Map<String, String> q = ZER0.lastAuthorize;
        assertThat(q).containsEntry("response_type", "code").containsEntry("client_id", "account0")
                .containsEntry("redirect_uri", PUBLIC_URL + "/auth/zer0/callback").containsEntry("scope", "openid email profile")
                .containsEntry("code_challenge_method", "S256");
        assertThat(q.get("state")).hasSizeGreaterThanOrEqualTo(40);
        assertThat(q.get("nonce")).hasSizeGreaterThanOrEqualTo(40).isNotEqualTo(q.get("state"));
        assertThat(q.get("code_challenge")).matches("[A-Za-z0-9_-]{43}");
        assertThat(q).doesNotContainKey("tenant");   // ACCOUNT0_ZER0_TENANT unset
        String loginCookie = setCookies(s.login()).stream().filter(h -> h.startsWith(Zer0LoginController.LOGIN_COOKIE + "=")).findFirst().orElseThrow();
        assertThat(loginCookie).contains("HttpOnly").contains("SameSite=Lax").contains("Path=/auth/zer0").doesNotContain("Secure");
        // the code redemption sent the PKCE verifier (the fake refuses a wrong one) and the return_to was honoured
        assertThat(s.callback().headers().firstValue("Location")).hasValue("/gst-pack?period=2026-11");
        String sessionCookie = setCookies(s.callback()).stream().filter(h -> h.startsWith(WebSessions.COOKIE + "=")).findFirst().orElseThrow();
        assertThat(sessionCookie).contains("HttpOnly").contains("SameSite=Lax").contains("Path=/").doesNotContain("Secure");
    }

    @Test void signInCreatesSessionUserAndEncryptedDelegation() throws Exception {
        int before = ZER0.delegationExchanges.get();
        String cookie = signIn("u_editor", "acme", "editor");
        assertThat(ZER0.delegationExchanges.get() - before).isEqualTo(1);
        JsonNode me = json(call("GET", "/api/auth/me", cookie, null));
        assertThat(me.get("zer0").asBoolean()).isTrue();
        assertThat(me.get("signedIn").asBoolean()).isTrue();
        assertThat(me.get("tenant").asText()).isEqualTo("acme");
        assertThat(me.get("role").asText()).isEqualTo("editor");
        assertThat(me.get("email").asText()).isEqualTo("u_editor@acme.test");
        assertThat(me.get("canCollect").asBoolean()).isTrue();
        assertThat(me.get("collectReason").isNull()).isTrue();
        // tenant 1 was claimed by ACCOUNT0_ZER0_DEFAULT_TENANT=acme
        assertThat(jdbc.queryForObject("SELECT zer0_slug FROM tenant WHERE id=1", String.class)).isEqualTo("acme");
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM web_session WHERE id_hash=?", WebSessions.hash(cookie));
        assertThat(row.get("tenant_id")).isEqualTo(1L);   // BIGINT column (Postgres) -> Long
        assertThat(String.valueOf(row.get("delegation_enc"))).doesNotContain("z0d_").isNotBlank();
        assertThat(row.get("delegation_expires_at")).isNotNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM web_session WHERE id_hash=?", Integer.class, cookie)).isZero();   // only the hash is stored
        assertThat(jdbc.queryForMap("SELECT role, email FROM app_user WHERE tenant_id=1 AND zer0_sub='u_editor'")).containsEntry("role", "editor");
        // a second sign-in refreshes the role on the same app_user row
        signIn("u_editor", "acme", "viewer");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE zer0_sub='u_editor'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT role FROM app_user WHERE zer0_sub='u_editor'", String.class)).isEqualTo("viewer");
    }

    @Test void stateMismatchIsRefused() throws Exception {
        SignIn s = signInRaw(ZER0.nextLogin, null, q -> q.replaceAll("state=[^&]+", "state=forged"), true);
        assertThat(loginError(s.callback())).contains("state mismatch");
        assertThat(s.session()).isNull();
    }

    @Test void callbackWithoutTheLoginCookieIsRefused() throws Exception {
        SignIn s = signInRaw(ZER0.nextLogin, null, null, false);
        assertThat(loginError(s.callback())).contains("sign in again");
        assertThat(s.session()).isNull();
    }

    @Test void callbackIsSingleUse() throws Exception {
        SignIn s = signInRaw(ZER0.nextLogin, null, null, true);
        assertThat(s.session()).isNotNull();
        String loginCookie = cookie(s.login(), Zer0LoginController.LOGIN_COOKIE);
        String query = s.callback().request().uri().getRawQuery();
        HttpResponse<String> again = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base() + "/auth/zer0/callback?" + query))
                .header("Cookie", Zer0LoginController.LOGIN_COOKIE + "=" + loginCookie).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(loginError(again)).contains("sign in again");
    }

    @Test void nonceMismatchIsRefused() throws Exception {
        ZER0.nonceOverride = "replayed-nonce";
        SignIn s = signInRaw(ZER0.nextLogin, null, null, true);
        assertThat(loginError(s.callback())).contains("nonce");
        assertThat(s.session()).isNull();
    }

    @Test void codeExchangeFailureShowsZer0Reason() throws Exception {
        ZER0.failCodeRedemption = true;
        SignIn s = signInRaw(ZER0.nextLogin, null, null, true);
        assertThat(loginError(s.callback())).isEqualTo("The sign-in code is invalid or expired");
    }

    @Test void idTokenForAnotherAudienceIsRefused() throws Exception {
        ZER0.idTokenAud = "sales0";
        SignIn s = signInRaw(ZER0.nextLogin, null, null, true);
        assertThat(loginError(s.callback())).contains("meant for another agent");
    }

    @Test void zer0ErrorRedirectIsShown() throws Exception {
        SignIn s = signInRaw(ZER0.nextLogin, null, q -> q.replaceAll("code=[^&]+", "error=access_denied&error_description=You+don%27t+have+access+to+account0+in+acme.+Ask+an+admin."), true);
        assertThat(loginError(s.callback())).isEqualTo("You don't have access to account0 in acme. Ask an admin.");
    }

    @Test void signInStillWorksWhenDelegationExchangeFails() throws Exception {
        ZER0.refuseDelegation = true;
        String cookie = signIn("u_nodeleg", "acme", "editor");
        JsonNode me = json(call("GET", "/api/auth/me", cookie, null));
        assertThat(me.get("signedIn").asBoolean()).isTrue();
        assertThat(me.get("canCollect").asBoolean()).isFalse();
        assertThat(me.get("collectReason").asText()).isEqualTo("Sign out and in again to allow collection");
        HttpResponse<String> collect = call("POST", "/api/gst-pack/2026-11/collect", cookie, null);
        assertThat(collect.statusCode()).isEqualTo(409);
        assertThat(json(collect).get("error").asText()).isEqualTo("Sign out and in again to allow collection");
    }

    @Test void logoutRevokesTheDelegationAndEndsTheSession() throws Exception {
        String cookie = signIn("u_logout", "acme", "editor");
        List<String> delegationsOfUser = ZER0.delegations.entrySet().stream().filter(e -> e.getValue().person().sub().equals("u_logout")).map(Map.Entry::getKey).toList();
        assertThat(delegationsOfUser).hasSize(1);
        HttpResponse<String> out = call("POST", "/api/auth/logout", cookie, null);
        assertThat(out.statusCode()).isEqualTo(200);
        assertThat(json(out).get("ok").asBoolean()).isTrue();
        assertThat(setCookies(out)).anyMatch(h -> h.startsWith(WebSessions.COOKIE + "=;") && h.contains("Max-Age=0"));
        assertThat(ZER0.revoked).contains(delegationsOfUser.get(0));
        assertThat(json(call("GET", "/api/auth/me", cookie, null)).get("signedIn").asBoolean()).isFalse();
        HttpResponse<String> after = call("GET", "/api/gst-pack/months", cookie, null);
        assertThat(after.statusCode()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM web_session WHERE id_hash=?", Integer.class, WebSessions.hash(cookie))).isZero();
    }

    @Test void apiNeedsASessionButHealthAndAuthAreOpen() throws Exception {
        HttpResponse<String> r = call("GET", "/api/gst-pack/months", null, null);
        assertThat(r.statusCode()).isEqualTo(401);
        assertThat(r.body()).isEqualTo("{\"error\":\"Sign in required\"}");
        assertThat(call("GET", "/api/gst-pack/months", "made-up-cookie", null).statusCode()).isEqualTo(401);
        assertThat(call("GET", "/health", null, null).statusCode()).isEqualTo(200);
        JsonNode me = json(call("GET", "/api/auth/me", null, null));
        assertThat(me.get("zer0").asBoolean()).isTrue();
        assertThat(me.get("signedIn").asBoolean()).isFalse();
        assertThat(me.get("canCollect").asBoolean()).isFalse();
        assertThat(call("POST", "/api/auth/logout", null, null).statusCode()).isEqualTo(200);
    }

    @Test void rolesGateReadsChangesAndCompanyProfile() throws Exception {
        String viewer = signIn("u_viewer", "acme", "viewer");
        assertThat(call("GET", "/api/gst-pack/months", viewer, null).statusCode()).isEqualTo(200);
        HttpResponse<String> v = call("POST", "/api/gst-pack/2026-11/collect", viewer, null);
        assertThat(v.statusCode()).isEqualTo(403);
        assertThat(json(v).get("error").asText()).contains("editor role").contains("you are viewer");
        JsonNode meV = json(call("GET", "/api/auth/me", viewer, null));
        assertThat(meV.get("canCollect").asBoolean()).isFalse();
        assertThat(meV.get("collectReason").asText()).contains("editor role");

        String editor = signIn("u_ed2", "acme", "editor");
        assertThat(call("PUT", "/api/company", editor, "{\"legal_name\":\"Acme Widgets Pvt Ltd\"}").statusCode()).isEqualTo(403);
        assertThat(call("PUT", "/api/settings/llm.monthly_cap_usd", editor, "{\"value\":\"5\"}").statusCode()).isEqualTo(403);
        String admin = signIn("u_admin", "acme", "admin");
        assertThat(call("PUT", "/api/company", admin, "{\"legal_name\":\"Acme Widgets Pvt Ltd\"}").statusCode()).isEqualTo(200);
        assertThat(json(call("GET", "/api/company", viewer, null)).get("legal_name").asText()).isEqualTo("Acme Widgets Pvt Ltd");
    }

    @Test void newTenantOnlyByAnAdminFirstSignIn() throws Exception {
        SignIn refused = signInRaw(new FakeZer0.Person("u_x", "x@otherco.test", "X", "otherco", "editor"), null, null, true);
        assertThat(loginError(refused.callback())).isEqualTo("account0 is not set up for otherco yet");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tenant WHERE zer0_slug='otherco'", Integer.class)).isZero();

        String admin = signIn("u_newadmin", "newco", "admin");
        Long tid = jdbc.queryForObject("SELECT id FROM tenant WHERE zer0_slug='newco'", Long.class);
        assertThat(tid).isGreaterThan(1L);
        // its own company profile (empty), not tenant 1's
        JsonNode co = json(call("GET", "/api/company", admin, null));
        assertThat(co.get("tenant_id").asLong()).isEqualTo(tid);
        assertThat(co.get("legal_name").isNull()).isTrue();
        // now an editor of newco can sign in to the existing tenant
        String ed = signIn("u_newed", "newco", "editor");
        assertThat(json(call("GET", "/api/auth/me", ed, null)).get("tenant").asText()).isEqualTo("newco");
    }

    @Test void personWithoutAnAccount0RoleIsRefused() throws Exception {
        SignIn s = signInRaw(new FakeZer0.Person("u_none", "n@acme.test", "N", "acme", null), null, null, true);
        assertThat(loginError(s.callback())).isEqualTo("You don't have access to account0 in acme. Ask a Zer0 admin.");
    }

    @Test void expiredSessionIsDropped() throws Exception {
        String cookie = signIn("u_idle", "acme", "editor");
        jdbc.update("UPDATE web_session SET last_seen_at='2020-01-01T00:00:00Z' WHERE id_hash=?", WebSessions.hash(cookie));
        assertThat(call("GET", "/api/gst-pack/months", cookie, null).statusCode()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM web_session WHERE id_hash=?", Integer.class, WebSessions.hash(cookie))).isZero();
    }
}
