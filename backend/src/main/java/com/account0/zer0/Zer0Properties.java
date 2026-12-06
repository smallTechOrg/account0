package com.account0.zer0;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Zer0 settings (architecture.md › Settings, P14). {@code ACCOUNT0_ZER0_ISSUER} unset = local single-tenant mode
 * without login, exactly as before P14.
 */
@Component
public class Zer0Properties {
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
