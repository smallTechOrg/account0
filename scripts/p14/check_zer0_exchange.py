#!/usr/bin/env python3
"""Checks the Zer0 side of the P14 stack WITHOUT account0: plays account0's part by hand against the real local Zer0
and the fake inbox0 started by start-stack.sh (helper for debugging; gate-p14.sh does not need it).

  1. Zer0 sign-in for u_gate (web_session row) -> /oauth2/authorize (PKCE) -> code -> /oauth2/token as client account0
     -> ID token -> token exchange ID token -> delegation (12 h)
  2. delegation -> X-Zer0-Identity for inbox0 (act account0, scope inbox0:invoices.read) -> fake inbox0 find_invoices +
     get_invoice_document
  3. MCP identity (aud account0, minted like Zer0 does for Slack) -> delegation (30 min) -> inbox0 identity; jti reuse
     refused
  4. agent link disabled -> invalid_target with "account0 is not allowed to call inbox0"; re-enabled afterwards

Usage: P14_DIR=... P14_ZER0_URL=... P14_INBOX0_URL=... python3 scripts/p14/check_zer0_exchange.py
"""
import base64, hashlib, json, os, secrets, subprocess, sys, urllib.error, urllib.parse, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
P14 = os.environ["P14_DIR"]
ZER0 = os.environ.get("P14_ZER0_URL", "http://127.0.0.1:8094")
INBOX0 = os.environ.get("P14_INBOX0_URL", "http://127.0.0.1:8097")
UI = os.environ.get("P14_UI_URL", "http://127.0.0.1:3796")
DB = os.environ.get("P14_DB", "zer0_p14")
S = dict(l.strip().split("=", 1) for l in open(os.path.join(P14, "secrets.env")) if "=" in l)
GRANT = "urn:ietf:params:oauth:grant-type:token-exchange"
JWT = "urn:ietf:params:oauth:token-type:jwt"
DELEG = "urn:zer0:params:oauth:token-type:delegation"


def check(cond, msg, detail=None):
    if cond:
        print("PASS: zer0 " + msg, flush=True)
        return
    print("FAIL: zer0 " + msg + ("" if detail is None else "\n  got: " + json.dumps(detail, default=str)[:800]), flush=True)
    sys.exit(1)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


OPENER = urllib.request.build_opener(NoRedirect)


def req(method, url, data=None, headers=None):
    r = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with OPENER.open(r, timeout=20) as resp:
            return resp.status, dict(resp.headers), resp.read()
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read()


def token(form, client="account0"):
    secret = S["P14_OIDC_SECRET_ACCOUNT0"] if client == "account0" else S["P14_OIDC_SECRET_INBOX0"]
    basic = base64.b64encode(f"{urllib.parse.quote(client)}:{urllib.parse.quote(secret)}".encode()).decode()
    s, _, b = req("POST", ZER0 + "/oauth2/token", urllib.parse.urlencode(form).encode(),
                  {"authorization": "Basic " + basic, "content-type": "application/x-www-form-urlencoded"})
    return s, json.loads(b or b"{}")


def claims(jwt):
    p = jwt.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(p + "=" * (-len(p) % 4)))


def psql(sql):
    subprocess.run(["psql", "-X", "-q", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-d", DB, "-c", sql], check=True, capture_output=True)


def inbox0(name, args, identity):
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": args}}).encode()
    s, _, b = req("POST", INBOX0 + "/mcp", body, {"content-type": "application/json", "authorization": "Bearer " + S["P14_INBOX0_TOKEN_ACCOUNT0"],
                                                  "x-zer0-identity": identity})
    return json.loads(b)["result"]


def main():
    s, _, b = req("GET", ZER0 + "/.well-known/openid-configuration")
    disc = json.loads(b)
    check(GRANT in disc.get("grant_types_supported", []) and disc.get("revocation_endpoint") == ZER0 + "/oauth2/revoke",
          "discovery lists token exchange + revocation_endpoint", disc)

    # 1. sign-in
    cookie = secrets.token_urlsafe(32)
    psql(f"INSERT INTO web_session (id_hash, user_id, csrf, expires_at) VALUES (decode('{hashlib.sha256(cookie.encode()).hexdigest()}','hex'), 'u_gate', 'x', now() + interval '1 hour')")
    verifier = secrets.token_urlsafe(48)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    nonce, state = secrets.token_urlsafe(16), secrets.token_urlsafe(16)
    q = urllib.parse.urlencode({"response_type": "code", "client_id": "account0", "redirect_uri": UI + "/auth/zer0/callback",
                                "scope": "openid email profile", "state": state, "nonce": nonce, "code_challenge": challenge,
                                "code_challenge_method": "S256", "tenant": "acme"})
    s, h, b = req("GET", ZER0 + "/oauth2/authorize?" + q, headers={"cookie": "__Host-zer0_session=" + cookie})
    loc = h.get("Location") or h.get("location") or ""
    check(s == 302 and loc.startswith(UI + "/auth/zer0/callback?"), "authorize with the inserted session -> 302 with code", {"status": s, "body": b[:300].decode("utf-8", "replace")})
    code = urllib.parse.parse_qs(urllib.parse.urlsplit(loc).query)["code"][0]
    s, t = token({"grant_type": "authorization_code", "code": code, "redirect_uri": UI + "/auth/zer0/callback", "code_verifier": verifier})
    check(s == 200 and t.get("id_token"), "code -> ID token", {"status": s, "keys": list(t)})
    c = claims(t["id_token"])
    check(c["sub"] == "u_gate" and c["tenant"] == "acme" and c["roles"] == ["admin"] and c.get("nonce") == nonce and c.get("jti"),
          f"ID token claims sub/tenant/roles/nonce/jti (typ={c.get('typ')!r})", {k: c.get(k) for k in ("sub", "tenant", "roles", "typ")})
    s, d = token({"grant_type": GRANT, "subject_token": t["id_token"], "subject_token_type": JWT, "requested_token_type": DELEG})
    check(s == 200 and str(d.get("access_token", "")).startswith("z0d_") and d.get("issued_token_type") == DELEG
          and 43000 <= int(d.get("expires_in", 0)) <= 43200, "ID token -> delegation z0d_ (12 h)", {"status": s, "body": {k: v for k, v in d.items() if k != "access_token"}})
    deleg = d["access_token"]

    # 2. delegation -> inbox0 identity -> fake inbox0
    s, i = token({"grant_type": GRANT, "subject_token": deleg, "subject_token_type": DELEG, "requested_token_type": JWT,
                  "audience": "inbox0", "scope": "inbox0:invoices.read"})
    check(s == 200 and i.get("access_token"), "delegation -> inbox0 identity", {"status": s, "body": {k: v for k, v in i.items() if k != "access_token"}})
    ic = claims(i["access_token"])
    check(ic["aud"] in ("inbox0", ["inbox0"]) and ic["act"] == {"sub": "account0"} and ic["scope"] == "inbox0:invoices.read"
          and ic["roles"] == ["viewer"] and ic["typ"] == "zer0-identity" and ic["exp"] - ic["iat"] <= 300,
          "inbox0 identity claims: aud inbox0, act account0, scope, roles [viewer], typ, <= 300 s", ic)
    r = inbox0("find_invoices", {"month": "2026-11"}, i["access_token"])
    check(not r.get("isError") and len(r["structuredContent"]["candidates"]) == 7, "fake inbox0 accepts the Zer0-issued identity (7 candidates)", r)
    c0 = r["structuredContent"]["candidates"][0]
    r = inbox0("get_invoice_document", {"mailbox": c0["mailbox"], "message_id": c0["message_id"],
                                         **({"body": True} if c0["body_candidate"] else {"attachment_id": c0["attachments"][0]["attachment_id"]})}, i["access_token"])
    check(not r.get("isError") and r["structuredContent"]["size"] > 0, "fake inbox0 get_invoice_document with it", r)

    # 3. MCP identity -> delegation (30 min) -> identity; jti reuse refused
    ident = subprocess.run([sys.executable, os.path.join(HERE, "mint_identity.py"), "--key", os.path.join(P14, "zer0-signing.pem"),
                            "--kid", os.environ.get("P14_KID", "p14-gate"), "--iss", ZER0, "--aud", "account0", "--sub", "u_gate",
                            "--email", "gate@acme.test", "--name", "Gate Person", "--tenant", "acme", "--roles", "editor"],
                           check=True, capture_output=True, text=True).stdout.strip()
    form = {"grant_type": GRANT, "subject_token": ident, "subject_token_type": JWT, "requested_token_type": DELEG}
    s, d2 = token(form)
    check(s == 200 and 1700 <= int(d2.get("expires_in", 0)) <= 1800, "minted MCP identity (aud account0) -> delegation (30 min)", {"status": s, "body": {k: v for k, v in d2.items() if k != "access_token"}})
    s, e = token(form)
    check(s == 400 and e.get("error") == "invalid_grant", f"same subject jti again -> invalid_grant ({e.get('error_description')!r})", e)

    # 4. link disabled
    psql("UPDATE agent_link SET enabled = false WHERE tenant='acme' AND source_agent='account0' AND target_agent='inbox0'")
    try:
        s, e = token({"grant_type": GRANT, "subject_token": d2["access_token"], "subject_token_type": DELEG, "requested_token_type": JWT,
                      "audience": "inbox0", "scope": "inbox0:invoices.read"})
        check(s == 400 and e.get("error") == "invalid_target" and "not allowed to call inbox0" in e.get("error_description", ""),
              f"link disabled -> invalid_target: {e.get('error_description')!r}", {"status": s, "body": e})
    finally:
        psql("UPDATE agent_link SET enabled = true WHERE tenant='acme' AND source_agent='account0' AND target_agent='inbox0'")
    s, _, _ = req("POST", ZER0 + "/oauth2/revoke", urllib.parse.urlencode({"token": deleg}).encode(),
                  {"authorization": "Basic " + base64.b64encode(f"account0:{S['P14_OIDC_SECRET_ACCOUNT0']}".encode()).decode(),
                   "content-type": "application/x-www-form-urlencoded"})
    s2, e = token({"grant_type": GRANT, "subject_token": deleg, "subject_token_type": DELEG, "requested_token_type": JWT,
                   "audience": "inbox0", "scope": "inbox0:invoices.read"})
    check(s == 200 and s2 == 400 and e.get("error") == "invalid_grant", f"revoked delegation -> invalid_grant ({e.get('error_description')!r})", {"revoke": s, "after": e})
    print("ZER0 EXCHANGE CHECK GREEN", flush=True)


if __name__ == "__main__":
    main()
