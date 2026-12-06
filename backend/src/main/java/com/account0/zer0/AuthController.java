package com.account0.zer0;

import com.account0.gstpack.CollectionService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** {@code GET /api/auth/me} and {@code POST /api/auth/logout} (always open; shapes fixed by the P14 contract). */
@RestController
public class AuthController {
    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    public static final String LOCAL_COLLECT_REASON = "Collect month needs Zer0 sign-in (ACCOUNT0_ZER0_ISSUER is not set)";

    private final Zer0Properties props;
    private final WebSessions sessions;
    private final DelegationStore delegations;
    private final TokenExchangeClient exchange;
    private final CollectionService collection;

    public AuthController(Zer0Properties props, WebSessions sessions, DelegationStore delegations, TokenExchangeClient exchange, CollectionService collection) {
        this.props = props; this.sessions = sessions; this.delegations = delegations; this.exchange = exchange; this.collection = collection;
    }

    @GetMapping("/api/auth/me")
    public Map<String, Object> me(HttpServletRequest req) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("zer0", props.enabled());
        WebSessions.Session s = (WebSessions.Session) req.getAttribute(WebSessions.REQUEST_ATTR);
        if (!props.enabled()) {
            m.put("signedIn", false); m.put("name", null); m.put("email", null); m.put("tenant", null); m.put("role", "admin");
            m.put("canCollect", false); m.put("collectReason", LOCAL_COLLECT_REASON);
            return m;
        }
        if (s == null) {
            m.put("signedIn", false); m.put("name", null); m.put("email", null); m.put("tenant", null); m.put("role", null);
            m.put("canCollect", false); m.put("collectReason", "Sign in to collect a month from Gmail");
            return m;
        }
        String reason = collection.refusalFor(s.role(), delegations.get(s.hash()) != null);
        m.put("signedIn", true); m.put("name", s.name()); m.put("email", s.email()); m.put("tenant", s.tenantSlug()); m.put("role", s.role());
        m.put("canCollect", reason == null); m.put("collectReason", reason);
        return m;
    }

    @PostMapping("/api/auth/logout")
    public ResponseEntity<Map<String, Object>> logout(HttpServletRequest req) {
        WebSessions.Session s = (WebSessions.Session) req.getAttribute(WebSessions.REQUEST_ATTR);
        if (s != null) {
            exchange.revoke(delegations.raw(s.hash()));
            sessions.delete(s.hash());
            log.info("zer0.logout sub={} tenant={}", s.sub(), s.tenantSlug());
        }
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, WebSessions.cookie(WebSessions.COOKIE, "", "/", 0, props.secureCookies()))
                .body(Map.of("ok", true));
    }
}
