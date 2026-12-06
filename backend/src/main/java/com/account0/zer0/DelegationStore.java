package com.account0.zer0;

import com.account0.google.TokenCrypto;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The person's Zer0 delegation token (v1.1 C.1), kept server-side only: AES-GCM encrypted ({@link TokenCrypto}) on the
 * {@code web_session} row, never returned by any API, never logged.
 */
@Component
public class DelegationStore {
    private final JdbcTemplate jdbc;
    private final TokenCrypto crypto;

    public DelegationStore(JdbcTemplate jdbc, TokenCrypto crypto) { this.jdbc = jdbc; this.crypto = crypto; }

    public void put(String sessionHash, TokenExchangeClient.Issued d) {
        jdbc.update("UPDATE web_session SET delegation_enc=?, delegation_expires_at=? WHERE id_hash=?",
                d == null ? null : crypto.encrypt(d.token()), d == null ? null : d.expiresAt().toString(), sessionHash);
    }

    /** The usable delegation of a session, or null (none, expired, or undecryptable after a key change). */
    public TokenExchangeClient.Issued get(String sessionHash) {
        List<Map<String, Object>> r = jdbc.queryForList("SELECT delegation_enc, delegation_expires_at FROM web_session WHERE id_hash=?", sessionHash);
        if (r.isEmpty() || r.get(0).get("delegation_enc") == null || r.get(0).get("delegation_expires_at") == null) return null;
        Instant exp = Instant.parse(r.get(0).get("delegation_expires_at").toString());
        if (!Instant.now().isBefore(exp)) return null;
        try { return new TokenExchangeClient.Issued(crypto.decrypt(r.get(0).get("delegation_enc").toString()), exp); }
        catch (Exception e) { return null; }
    }

    /** The stored token even if expired (for revocation at logout). */
    public String raw(String sessionHash) {
        List<String> r = jdbc.queryForList("SELECT delegation_enc FROM web_session WHERE id_hash=?", String.class, sessionHash);
        if (r.isEmpty() || r.get(0) == null) return null;
        try { return crypto.decrypt(r.get(0)); } catch (Exception e) { return null; }
    }
}
