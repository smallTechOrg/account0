package com.account0.zer0;

import com.account0.common.Tenant;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Zer0 mode only (local mode: does nothing — tenant 1, no login, as before P14). Resolves the {@code account0_session}
 * cookie into tenant + person + role for the request and enforces C18 roles on {@code /api/**}: GET/HEAD = viewer,
 * other methods = editor, company profile / settings writes = admin. {@code /health}, {@code /api/auth/*},
 * {@code /auth/zer0/*} and {@code /mcp} (own bearer + identity checks) are open; {@code /api/ca/**} (P16 CA share links)
 * is public and never reads the session cookie.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 50)
public class SessionFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(SessionFilter.class);
    static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final Zer0Properties props;
    private final WebSessions sessions;

    public SessionFilter(Zer0Properties props, WebSessions sessions) { this.props = props; this.sessions = sessions; }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        if (!props.enabled()) { chain.doFilter(req, res); return; }
        String path = req.getRequestURI().substring(req.getContextPath().length());
        // P16 (C20): the public CA share-link API needs no session; any cookie is ignored there and the tenant comes
        // from the link (CaController runs as the link's tenant).
        if (path.equals("/api/ca") || path.startsWith("/api/ca/")) { chain.doFilter(req, res); return; }
        WebSessions.Session s = sessions.find(WebSessions.cookieValue(req, WebSessions.COOKIE));
        try {
            if (s != null) {
                Tenant.set(s.tenantId());
                req.setAttribute(WebSessions.REQUEST_ATTR, s);
            }
            if (path.startsWith("/api/") && !path.startsWith("/api/auth/")) {
                if (s == null) { deny(res, 401, "Sign in required"); return; }
                String needed = neededRole(req.getMethod(), path);
                if (!Zer0Tokens.atLeast(s.role(), needed)) {
                    log.info("zer0.session sub={} tenant={} path={} decision=forbidden role={} needed={}", s.sub(), s.tenantSlug(), path, s.role(), needed);
                    deny(res, 403, "You need the " + needed + " role in account0 for this (you are " + s.role() + "). Ask a Zer0 admin.");
                    return;
                }
            }
            chain.doFilter(req, res);
        } finally {
            Tenant.clear();
        }
    }

    /** C18: GET = viewer; company profile and settings writes = admin; any other change = editor. */
    static String neededRole(String method, String path) {
        if (READ_METHODS.contains(method)) return "viewer";
        if (path.equals("/api/company") || path.startsWith("/api/company/") || path.startsWith("/api/settings")) return "admin";
        return "editor";
    }

    private static void deny(HttpServletResponse res, int status, String msg) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.setCharacterEncoding("UTF-8");
        res.getOutputStream().write(("{\"error\":" + jsonString(msg) + "}").getBytes(StandardCharsets.UTF_8));
    }

    static String jsonString(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                default -> { if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c); }
            }
        }
        return b.append('"').toString();
    }
}
