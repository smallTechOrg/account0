package com.account0.zer0;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Web sign-in via Zer0 (contract v1 B + v1.1 C.1). {@code /auth/zer0/login} → Zer0 authorize with state, nonce and
 * PKCE S256, all bound to a short-lived browser cookie ({@value #LOGIN_COOKIE}); {@code /auth/zer0/callback} → code
 * redemption → ID token verification → tenant mapping → app_user → delegation exchange (a failure does not block
 * sign-in) → {@code account0_session} cookie. Errors → 302 {@code /login?error=<plain reason>}.
 */
@RestController
public class Zer0LoginController {
    private static final Logger log = LoggerFactory.getLogger(Zer0LoginController.class);
    static final String LOGIN_COOKIE = "account0_zer0_login";
    static final Duration LOGIN_TTL = Duration.ofMinutes(10);
    private static final SecureRandom RNG = new SecureRandom();

    private final Zer0Properties props;
    private final Zer0Issuer issuer;
    private final Zer0Tokens tokens;
    private final TokenExchangeClient exchange;
    private final Zer0Tenants tenants;
    private final WebSessions sessions;
    private final DelegationStore delegations;

    /** Pending sign-ins keyed by SHA-256 of the login cookie value (single use, 10 min). */
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    record Pending(String state, String nonce, String verifier, String returnTo, Instant createdAt) {}

    public Zer0LoginController(Zer0Properties props, Zer0Issuer issuer, Zer0Tokens tokens, TokenExchangeClient exchange, Zer0Tenants tenants,
                               WebSessions sessions, DelegationStore delegations) {
        this.props = props; this.issuer = issuer; this.tokens = tokens; this.exchange = exchange; this.tenants = tenants;
        this.sessions = sessions; this.delegations = delegations;
    }

    @GetMapping("/auth/zer0/login")
    public ResponseEntity<Void> login(@RequestParam(name = "return_to", required = false) String returnTo) {
        if (!props.enabled()) return toLogin("Zer0 sign-in is not configured (ACCOUNT0_ZER0_ISSUER is not set)");
        String authorize;
        try { authorize = issuer.discovery().authorizationEndpoint(); }
        catch (Zer0Exception e) { return toLogin(e.reason()); }
        purge();
        String cookie = random(), state = random(), nonce = random(), verifier = random() + random();
        pending.put(WebSessions.hash(cookie), new Pending(state, nonce, verifier, safeReturn(returnTo), Instant.now()));
        StringBuilder url = new StringBuilder(authorize).append(authorize.contains("?") ? "&" : "?")
                .append("response_type=code")
                .append("&client_id=").append(enc(props.clientId()))
                .append("&redirect_uri=").append(enc(props.redirectUri()))
                .append("&scope=").append(enc("openid email profile"))
                .append("&state=").append(enc(state))
                .append("&nonce=").append(enc(nonce))
                .append("&code_challenge=").append(enc(s256(verifier)))
                .append("&code_challenge_method=S256");
        if (props.tenant() != null) url.append("&tenant=").append(enc(props.tenant()));
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, url.toString())
                .header(HttpHeaders.SET_COOKIE, WebSessions.cookie(LOGIN_COOKIE, cookie, "/auth/zer0", LOGIN_TTL.toSeconds(), props.secureCookies()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }

    @GetMapping("/auth/zer0/callback")
    public ResponseEntity<Void> callback(@RequestParam(required = false) String code, @RequestParam(required = false) String state,
                                         @RequestParam(required = false) String error, @RequestParam(name = "error_description", required = false) String errorDescription,
                                         HttpServletRequest req) {
        if (!props.enabled()) return toLogin("Zer0 sign-in is not configured (ACCOUNT0_ZER0_ISSUER is not set)");
        String cookie = WebSessions.cookieValue(req, LOGIN_COOKIE);
        Pending p = cookie == null ? null : pending.remove(WebSessions.hash(cookie));
        if (p == null || Instant.now().isAfter(p.createdAt().plus(LOGIN_TTL)))
            return toLogin("Your sign-in took too long or was started in another browser — please sign in again");
        if (state == null || !MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8), p.state().getBytes(StandardCharsets.UTF_8)))
            return toLogin("Sign-in check failed (state mismatch) — please sign in again");
        if (error != null) return toLogin(errorDescription != null && !errorDescription.isBlank() ? errorDescription : "Zer0 refused the sign-in (" + error + ")");
        if (code == null || code.isBlank()) return toLogin("Zer0 sent no sign-in code — please sign in again");
        try {
            String idToken = exchange.redeemCode(code, p.verifier());
            Zer0Tokens.Identity id = tokens.verify(idToken, Zer0Tokens.Kind.ID_TOKEN, p.nonce());
            if (id.role() == null) return toLogin("You don't have access to account0 in " + id.tenant() + ". Ask a Zer0 admin.");
            long tenantId = tenants.forSignIn(id.tenant(), id.role());
            long userId = tenants.upsertUser(tenantId, id);
            String sessionValue = sessions.create(tenantId, userId, id.role());
            TokenExchangeClient.Issued delegation = null;
            try { delegation = exchange.delegationFromJwt(idToken); }
            catch (Zer0Exception e) { log.warn("zer0.signin sub={} tenant={} delegation=failed reason={}", id.sub(), id.tenant(), e.reason()); }
            delegations.put(WebSessions.hash(sessionValue), delegation);
            log.info("zer0.signin sub={} tenant={} role={} delegation={} decision=ok", id.sub(), id.tenant(), id.role(), delegation != null);
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, p.returnTo())
                    .header(HttpHeaders.SET_COOKIE, WebSessions.cookie(WebSessions.COOKIE, sessionValue, "/", WebSessions.ABSOLUTE.toSeconds(), props.secureCookies()))
                    .header(HttpHeaders.SET_COOKIE, WebSessions.cookie(LOGIN_COOKIE, "", "/auth/zer0", 0, props.secureCookies()))
                    .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        } catch (Zer0Exception e) {
            log.info("zer0.signin decision=refused reason={}", e.reason());
            return toLogin(e.reason());
        }
    }

    private ResponseEntity<Void> toLogin(String reason) {
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, "/login?error=" + enc(reason))
                .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }

    /** Only same-site paths ("/x", never "//host" or "/\host"); default "/". */
    static String safeReturn(String r) {
        if (r == null || r.isBlank() || !r.startsWith("/") || r.startsWith("//") || r.startsWith("/\\") || r.contains("\r") || r.contains("\n")) return "/";
        return r;
    }

    private void purge() {
        Instant cut = Instant.now().minus(LOGIN_TTL);
        pending.values().removeIf(x -> x.createdAt().isBefore(cut));
    }

    static String s256(String verifier) {
        try { return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static String random() { byte[] b = new byte[32]; RNG.nextBytes(b); return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
