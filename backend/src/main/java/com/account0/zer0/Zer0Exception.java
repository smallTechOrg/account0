package com.account0.zer0;

/** A Zer0 problem with a plain-language reason that may be shown to the person (UI, Slack via MCP). */
public class Zer0Exception extends RuntimeException {
    public Zer0Exception(String reason) { super(reason); }
    public String reason() { return getMessage(); }

    /** A token we received (ID token, X-Zer0-Identity) failed verification. */
    public static class InvalidToken extends Zer0Exception { public InvalidToken(String r) { super(r); } }

    /** Zer0 is not configured, unreachable or answered nonsense. */
    public static class Unavailable extends Zer0Exception { public Unavailable(String r) { super(r); } }

    /** Zer0's token endpoint refused an exchange ({@code error} = OAuth error code, reason = Zer0's error_description or our plain fallback). */
    public static class ExchangeRefused extends Zer0Exception {
        private final String error;
        public ExchangeRefused(String error, String reason) { super(reason); this.error = error; }
        public String error() { return error; }
        /** The subject (delegation/token) is expired, revoked or reused: signing in again (or clicking again) helps. */
        public boolean grantProblem() { return "invalid_grant".equals(error); }
    }
}
