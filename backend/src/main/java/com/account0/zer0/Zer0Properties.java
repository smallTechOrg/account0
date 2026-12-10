package com.account0.zer0;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Zer0 settings (architecture.md › Settings, P14). {@code ACCOUNT0_ZER0_ISSUER} unset = local single-tenant mode
 * without login — allowed ONLY on a developer machine (smallTech agent standard § Sign-in, SMA-176): the public URL is
 * plain http on localhost / 127.0.0.1 / [::1] AND the process is not on Cloud Run ({@code K_SERVICE} unset). Anywhere
 * else startup fails with {@link #NO_ISSUER_REFUSAL}, so a deploy that loses the issuer never serves data without login.
 */
@Component
public class Zer0Properties {
    public static final String NO_ISSUER_REFUSAL = "ACCOUNT0_ZER0_ISSUER is not set: account0 runs without sign-in only on a developer "
            + "machine (ACCOUNT0_PUBLIC_URL on http://localhost, 127.0.0.1 or [::1], and not on Cloud Run). Set ACCOUNT0_ZER0_ISSUER "
            + "(e.g. https://zer0.smalltech.in) and start again.";

    private final String publicUrl, issuer, clientId, clientSecret, tenant, defaultTenant;

    public Zer0Properties(@Value("${account0.public-url:http://127.0.0.1:3710}") String publicUrl,
                          @Value("${account0.zer0.issuer:}") String issuer,
                          @Value("${account0.zer0.client-id:account0}") String clientId,
                          @Value("${account0.zer0.client-secret:}") String clientSecret,
                          @Value("${account0.zer0.tenant:}") String tenant,
                          @Value("${account0.zer0.default-tenant:smalltech}") String defaultTenant) {
        this.publicUrl = strip(publicUrl == null || publicUrl.isBlank() ? "http://127.0.0.1:3710" : publicUrl.trim());
        this.issuer = issuer == null || issuer.isBlank() ? null : strip(issuer.trim());
        this.clientId = clientId == null || clientId.isBlank() ? "account0" : clientId.trim();
        this.clientSecret = clientSecret == null ? "" : clientSecret.trim();
        this.tenant = tenant == null || tenant.isBlank() ? null : tenant.trim();
        this.defaultTenant = defaultTenant == null || defaultTenant.isBlank() ? "smalltech" : defaultTenant.trim();
        if (this.issuer == null && !isDeveloperMachine(this.publicUrl, System.getenv("K_SERVICE"))) {
            throw new IllegalStateException(NO_ISSUER_REFUSAL);
        }
    }

    /** Plain http on a loopback host, and not on Cloud Run (which always sets {@code K_SERVICE}). */
    public static boolean isDeveloperMachine(String publicUrl, String kService) {
        if (kService != null && !kService.isBlank()) return false;
        try {
            java.net.URI u = java.net.URI.create(publicUrl == null ? "" : publicUrl.trim());
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(java.util.Locale.ROOT);
            return "http".equalsIgnoreCase(u.getScheme())
                    && (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]") || host.equals("::1"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String strip(String s) { return s.endsWith("/") ? s.substring(0, s.length() - 1) : s; }

    /** Zer0 mode (sign-in required, multi-tenant) when an issuer is configured. */
    public boolean enabled() { return issuer != null; }
    public String publicUrl() { return publicUrl; }
    public String issuer() { return issuer; }
    /** Our OIDC client id = our agent name = the {@code aud} of every Zer0 token meant for us. */
    public String clientId() { return clientId; }
    public String clientSecret() { return clientSecret; }
    /** Optional: the only Zer0 tenant this deployment serves (sent as {@code tenant=} on authorize). */
    public String tenant() { return tenant; }
    /** The Zer0 tenant that owns account0 tenant 1 (the pre-P14 local data). */
    public String defaultTenant() { return defaultTenant; }
    public String redirectUri() { return publicUrl + "/auth/zer0/callback"; }
    public boolean secureCookies() { return publicUrl.startsWith("https://"); }
}
