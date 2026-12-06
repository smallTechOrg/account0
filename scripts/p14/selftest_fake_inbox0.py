#!/usr/bin/env python3
"""Self-test of scripts/p14/fake_inbox0.mjs against a throwaway Zer0-like issuer (discovery + JWKS served here) and
tokens minted by mint_identity.py. No Zer0, no account0, no LLM. Prints PASS lines; exits 1 on the first failure.

Usage: python3 scripts/p14/selftest_fake_inbox0.py
"""
import base64, hashlib, http.server, json, os, secrets, socket, subprocess, sys, tempfile, threading, time, urllib.error, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
GMAIL = os.path.join(ROOT, "fixtures", "gst-pack", "gmail")
EXP = json.load(open(os.path.join(GMAIL, "expected.json")))


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def check(cond, msg, detail=None):
    if cond:
        print("PASS: fake inbox0 " + msg, flush=True)
        return
    print("FAIL: fake inbox0 " + msg + ("" if detail is None else f"\n  got: {json.dumps(detail, default=str)[:800]}"), flush=True)
    sys.exit(1)


def main():
    tmp = tempfile.mkdtemp()
    key = os.path.join(tmp, "k.pem")
    subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", key],
                   check=True, capture_output=True)
    other = os.path.join(tmp, "other.pem")
    subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", other],
                   check=True, capture_output=True)
    jwks = subprocess.run([sys.executable, os.path.join(HERE, "mint_identity.py"), "jwks", "--key", key, "--kid", "t1"],
                          check=True, capture_output=True, text=True).stdout
    ip, fp = free_port(), free_port()
    iss = f"http://127.0.0.1:{ip}"

    class H(http.server.BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def do_GET(self):
            if self.path == "/.well-known/openid-configuration":
                body = json.dumps({"issuer": iss, "jwks_uri": iss + "/.well-known/jwks.json"}).encode()
            elif self.path == "/.well-known/jwks.json":
                body = jwks.encode()
            else:
                self.send_response(404)
                self.end_headers()
                return
            self.send_response(200)
            self.send_header("content-type", "application/json")
            self.end_headers()
            self.wfile.write(body)

    srv = http.server.ThreadingHTTPServer(("127.0.0.1", ip), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    tok_a, tok_z = secrets.token_hex(16), secrets.token_hex(16)
    env = dict(os.environ, FAKE_INBOX0_ZER0_ISSUER=iss, FAKE_INBOX0_TOKEN_ACCOUNT0=tok_a, FAKE_INBOX0_TOKEN_ZER0=tok_z,
               FAKE_INBOX0_USERS="acme:u_gate", FAKE_INBOX0_TENANTS="acme", FAKE_INBOX0_PAGE_SIZE="4")
    logf = open(os.path.join(tmp, "fake.log"), "w")
    proc = subprocess.Popen(["node", os.path.join(HERE, "fake_inbox0.mjs"), str(fp)], env=env, stdout=logf, stderr=logf)
    base = f"http://127.0.0.1:{fp}"
    try:
        for _ in range(50):
            try:
                urllib.request.urlopen(base + "/health", timeout=1)
                break
            except Exception:
                time.sleep(0.1)

        def mint(**kw):
            a = {"key": key, "kid": "t1", "iss": iss, "aud": "inbox0", "sub": "u_gate", "email": "gate@acme.test",
                 "name": "Gate", "tenant": "acme", "roles": "viewer", "act": "account0", "scope": "inbox0:invoices.read"}
            a.update(kw)
            args = [sys.executable, os.path.join(HERE, "mint_identity.py")]
            for k, v in a.items():
                args += ["--" + k.replace("_", "-"), str(v)]
            return subprocess.run(args, check=True, capture_output=True, text=True).stdout.strip()

        def rpc(method, params=None, bearer=tok_a, ident=None, rid=1):
            body = json.dumps({"jsonrpc": "2.0", "id": rid, "method": method, "params": params or {}}).encode()
            h = {"content-type": "application/json"}
            if bearer:
                h["authorization"] = "Bearer " + bearer
            if ident:
                h["x-zer0-identity"] = ident
            req = urllib.request.Request(base + "/mcp", data=body, headers=h, method="POST")
            try:
                with urllib.request.urlopen(req, timeout=10) as r:
                    return r.status, json.loads(r.read() or b"null")
            except urllib.error.HTTPError as e:
                return e.code, json.loads(e.read() or b"null")

        def tool(name, args, **kw):
            s, j = rpc("tools/call", {"name": name, "arguments": args}, **kw)
            return j["result"]

        def stats():
            return json.loads(urllib.request.urlopen(base + "/_fake/stats").read())

        s, j = rpc("initialize", {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "t"}})
        check(s == 200 and j["result"]["protocolVersion"] == "2025-06-18", "initialize echoes 2025-06-18", j)
        s, j = rpc("tools/list")
        check(sorted(t["name"] for t in j["result"]["tools"]) == ["find_invoices", "get_invoice_document", "list_mailboxes"], "tools/list", j)
        s, j = rpc("tools/list", bearer=None)
        check(s == 401 and "error" in j, "no bearer -> 401 JSON-RPC error", j)
        s, j = rpc("tools/list", bearer="wrong")
        check(s == 401, "unknown bearer -> 401", j)
        try:
            urllib.request.urlopen(base + "/mcp", timeout=5)
            check(False, "GET /mcp -> 405")
        except urllib.error.HTTPError as e:
            check(e.code == 405, "GET /mcp -> 405", e.code)

        good = mint()
        r = tool("list_mailboxes", {}, ident=good)
        check(not r.get("isError") and [m["address"] for m in r["structuredContent"]["mailboxes"]] == ["admin@acme.test", "tools@acme.test"],
              "list_mailboxes = admin@, tools@", r)

        # find with paging (page size 4 here)
        r = tool("find_invoices", {"month": "2026-11", "days_before": 5, "days_after": 15, "timezone": "Asia/Kolkata"}, ident=good)
        check(not r.get("isError"), "find_invoices ok", r)
        sc = r["structuredContent"]
        cands = list(sc["candidates"])
        pages = 1
        while sc.get("next_page_token"):
            sc = tool("find_invoices", {"month": "2026-11", "page_token": sc["next_page_token"]}, ident=good)["structuredContent"]
            cands += sc["candidates"]
            pages += 1
        check(pages == 2, f"find_invoices pages (4 per page) = 2", pages)
        check(sc["window"]["from"] == "2026-10-27" and sc["window"]["to"] == "2026-12-15", "window 2026-10-27..2026-12-15", sc["window"])
        want = {(m["mailbox"], m["message_id"]) for m in EXP["messages"] if m["candidate"]}
        got = {(c["mailbox"], c["message_id"]) for c in cands}
        check(got == want, f"candidates = expected.json ({len(want)}), newsletter not returned", sorted(got ^ want))
        by = {(c["mailbox"], c["message_id"]): c for c in cands}
        for m in EXP["messages"]:
            c = by.get((m["mailbox"], m["message_id"]))
            if not c:
                continue
            check(c["direction_hint"] == m["direction_hint"] and c["body_candidate"] == m["body_candidate"] and c["email_link"] == m["email_link"],
                  f"{m['role']} {m['message_id']}: direction_hint={m['direction_hint']} body_candidate={m['body_candidate']} email_link", c)
        check({x["address"]: x["candidates"] for x in sc["mailboxes"]} == {"admin@acme.test": 2, "tools@acme.test": 5}, "per-mailbox stats", sc["mailboxes"])

        # documents
        n0 = stats()["document_fetches"]
        for m in EXP["messages"]:
            c = by.get((m["mailbox"], m["message_id"]))
            if not c:
                continue
            args = {"mailbox": c["mailbox"], "message_id": c["message_id"]}
            if c["body_candidate"]:
                args["body"] = True
            else:
                args["attachment_id"] = c["attachments"][0]["attachment_id"]
            d = tool("get_invoice_document", args, ident=good)
            check(not d.get("isError"), f"get_invoice_document {m['role']}", d)
            dc = d["structuredContent"]
            raw = base64.b64decode(dc["data_base64"])
            check(hashlib.sha256(raw).hexdigest() == dc["sha256"] and raw[:5] == b"%PDF-" and dc["rendered_from_body"] == c["body_candidate"],
                  f"{m['role']}: bytes, sha256, rendered_from_body")
            check(dc.get("source") == ("body_render" if c["body_candidate"] else "attachment") and dc.get("link_host") is None,
                  f"{m['role']}: source {dc.get('source')}, no link_host")
            if m.get("sha256"):
                check(dc["sha256"] == m["sha256"], f"{m['role']}: sha256 equals the fixture file")
        check(stats()["document_fetches"] - n0 == len(want), f"document_fetches += {len(want)}", stats())

        # vendor PDF behind the receipt's link (hosted_link), switched on per email, then off again
        hr = EXP["hostedReceipt"]
        def hosted(on):
            req = urllib.request.Request(base + "/_fake/hosted", data=json.dumps({"mailbox": hr["mailbox"], "message_id": hr["message_id"], "on": on}).encode(),
                                         headers={"content-type": "application/json"}, method="POST")
            return json.loads(urllib.request.urlopen(req, timeout=5).read())
        hosted(True)
        d = tool("get_invoice_document", {"mailbox": hr["mailbox"], "message_id": hr["message_id"], "body": True}, ident=good)["structuredContent"]
        check(d["source"] == "hosted_link" and d["link_host"] == hr["link_host"] and d["sha256"] == hr["sha256"] and d["rendered_from_body"] is False,
              "hosted receipt: source hosted_link, link_host, vendor PDF sha256", {k: d.get(k) for k in ("source", "link_host", "sha256")})
        hosted(False)
        d = tool("get_invoice_document", {"mailbox": hr["mailbox"], "message_id": hr["message_id"], "body": True}, ident=good)["structuredContent"]
        check(d["source"] == "body_render", "hosted switched off: body_render again", d.get("source"))

        # refusals
        news = next(m for m in EXP["messages"] if m["role"] == "newsletter")
        r = tool("get_invoice_document", {"mailbox": news["mailbox"], "message_id": news["message_id"], "attachment_id": "2"}, ident=good)
        check(r.get("isError") and "not an invoice candidate" in r["content"][0]["text"], "non-candidate document refused", r)
        r = tool("get_invoice_document", {"mailbox": "tools@acme.test", "message_id": "19a4c0de11a20401", "attachment_id": "2", "body": True}, ident=good)
        check(r.get("isError"), "attachment_id AND body refused", r)
        cases = [
            ("no identity header", dict(ident=None)),
            ("wrong aud", dict(ident=mint(aud="account0"))),
            ("wrong iss", dict(ident=mint(iss="http://evil.example"))),
            ("expired", dict(ident=mint(iat_offset=-1000))),
            ("bad signature (other key)", dict(ident=mint(key=other))),
            ("unknown kid", dict(ident=mint(kid="nope"))),
            ("wrong typ", dict(ident=mint(typ="id"))),
            ("tenant not allowed", dict(ident=mint(tenant="other"))),
            ("no role", dict(ident=mint(roles=""))),
            ("act.sub != bearer caller", dict(ident=mint(act="tools0"))),
            ("missing scope", dict(ident=mint(scope="inbox0:mail.read"))),
            ("account0 bearer without act", dict(ident=mint(act="", scope=""))),
            ("unlinked subject", dict(ident=mint(linked="false"))),
            ("lifetime > 300 s", dict(ident=mint(ttl=900))),
        ]
        for label, kw in cases:
            r = tool("find_invoices", {"month": "2026-11"}, **kw)
            check(r.get("isError") is True and r["content"][0]["text"], f"refuses {label}: {r['content'][0]['text']!r}", r)
        zer0_plain = mint(act="", scope="")
        r = tool("find_invoices", {"month": "2026-11"}, bearer=tok_z, ident=zer0_plain)
        check(not r.get("isError") and len(r["structuredContent"]["candidates"]) == 4, "zer0 bearer + plain identity can find (metadata)", r)
        r = tool("get_invoice_document", {"mailbox": "tools@acme.test", "message_id": "19a4c0de11a20401", "attachment_id": "2"}, bearer=tok_z, ident=zer0_plain)
        check(r.get("isError") and "Only account0" in r["content"][0]["text"], "zer0 without act cannot get_invoice_document", r)
        r = tool("find_invoices", {"month": "2026-11"}, ident=mint(sub="u_stranger"))
        check(not r.get("isError") and r["structuredContent"]["candidates"] == [] and "connect your mailboxes" in r["structuredContent"].get("message", ""),
              "unknown person -> 0 mailboxes + connect hint", r)
        st = stats()
        check(st["refusals"] >= len(cases) + 3 and st["find_calls"] >= 3, f"stats {st}")
        print("FAKE INBOX0 SELFTEST GREEN", flush=True)
    finally:
        proc.terminate()
        proc.wait(timeout=5)
        srv.shutdown()


if __name__ == "__main__":
    main()
