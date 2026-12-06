"""P14 gate body: Zer0 sign-in, account0 MCP collect_month through Zer0 token exchange to the (fake) inbox0, with REAL
router0 extraction.

Usage: python3 gate_p14.py flow|link     (env from scripts/p14/start-stack.sh: P14_DIR, P14_ZER0_URL, P14_INBOX0_URL,
                                 P14_ACCOUNT0_URL, P14_DB, P14_PG_HOST, P14_PG_PORT, P14_KID; optional P14_UI_URL_LIVE)
Python 3 standard library only. Every assertion prints a PASS line; the first failure prints expected vs actual and
exits 1. Secrets (OIDC/MCP tokens, cookies, identity JWTs) are read from $P14_DIR/secrets.env and never printed.
The session cookie is written to $P14_DIR/session.cookie (mode 600) for ui_p14.mjs.
"""
import hashlib, http.client, json, os, re, secrets, subprocess, sys, time, urllib.parse

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
P14 = os.environ["P14_DIR"]
ZER0 = os.environ["P14_ZER0_URL"]
INBOX0 = os.environ["P14_INBOX0_URL"]
A0 = os.environ["P14_ACCOUNT0_URL"]
UI = os.environ.get("P14_UI_URL", "http://127.0.0.1:3796")
KID = os.environ.get("P14_KID", "p14-gate")
GMAIL = os.path.join(ROOT, "fixtures", "gst-pack", "gmail")
EXP = json.load(open(os.path.join(GMAIL, "expected.json")))
P12 = json.load(open(os.path.join(ROOT, "fixtures", "gst-pack", "expected.json")))
FX = {str(f["id"]): f for f in P12["fixtures"]}
FX["R"] = dict(EXP["htmlReceipt"], file=None)
PERIOD = EXP["period"]
MONEY = ("taxablePaise", "cgstPaise", "sgstPaise", "igstPaise", "cessPaise", "totalPaise")
COUNTERS = ("mailboxesTotal", "mailboxesSearched", "emailsFound", "docsFetched", "docsSkippedKnown", "invoicesExtracted",
            "skippedNonInvoice", "duplicates", "failed", "notFetchedLimit", "docsUpgraded")
LINK_REASON = "not allowed to call inbox0"
SECRETS = {}
for line in open(os.path.join(P14, "secrets.env")):
    k, _, v = line.strip().partition("=")
    if k:
        SECRETS[k] = v
KEY = os.path.join(P14, "zer0-signing.pem")
COOKIES = {}  # account0 cookies (name -> value)


# ------------------------------------------------------------------ assertions
def ok(msg):
    print("PASS: " + msg, flush=True)


def check(cond, msg, expected=None, actual=None):
    if cond:
        ok(msg)
        return
    print("FAIL: " + msg, flush=True)
    if expected is not None or actual is not None:
        print("  expected: " + json.dumps(expected, default=str)[:1500], flush=True)
        print("  actual:   " + json.dumps(actual, default=str)[:1500], flush=True)
    sys.exit(1)


def eq(actual, expected, msg):
    check(actual == expected, f"{msg} = {json.dumps(expected, default=str)}", expected, actual)


# ------------------------------------------------------------------ http (no automatic redirects, manual cookies)
def raw(method, url, body=None, headers=None, timeout=120):
    u = urllib.parse.urlsplit(url)
    conn = http.client.HTTPConnection(u.hostname, u.port, timeout=timeout)
    path = u.path + ("?" + u.query if u.query else "")
    h = dict(headers or {})
    data = None
    if body is not None:
        data = body if isinstance(body, bytes) else json.dumps(body).encode()
        h.setdefault("content-type", "application/json")
    try:
        conn.request(method, path or "/", body=data, headers=h)
        r = conn.getresponse()
        return r.status, r.getheaders(), r.read()
    except OSError as e:
        return 0, [], str(e).encode()
    finally:
        conn.close()


def take_cookies(headers):
    for k, v in headers:
        if k.lower() == "set-cookie":
            name, _, rest = v.partition("=")
            value = rest.split(";", 1)[0]
            if re.search(r"(?i)max-age=0|expires=thu, 01 jan 1970", v) or value == "":
                COOKIES.pop(name.strip(), None)
            else:
                COOKIES[name.strip()] = value


def cookie_header():
    return "; ".join(f"{k}={v}" for k, v in COOKIES.items())


def a0(method, path, body=None, auth=True, timeout=120):
    h = {"cookie": cookie_header()} if auth and COOKIES else {}
    s, hd, b = raw(method, A0 + path, body, h, timeout)
    take_cookies(hd)
    try:
        j = json.loads(b or b"null")
    except ValueError:
        j = {"_raw": b[:300].decode("utf-8", "replace")}
    return s, j


def header(hd, name):
    for k, v in hd:
        if k.lower() == name:
            return v
    return None


def fake_stats():
    s, _, b = raw("GET", INBOX0 + "/_fake/stats")
    check(s == 200, "fake inbox0 /_fake/stats readable", 200, s)
    return json.loads(b)


def psql(sql):
    p = subprocess.run(["psql", "-X", "-q", "-At", "-v", "ON_ERROR_STOP=1", "-h", os.environ.get("P14_PG_HOST", "127.0.0.1"),
                        "-p", os.environ.get("P14_PG_PORT", "5432"), "-d", os.environ.get("P14_DB", "zer0_p14"), "-c", sql],
                       capture_output=True, text=True)
    check(p.returncode == 0, f"psql on {os.environ.get('P14_DB')}: {sql[:70]}…", "exit 0", p.stderr[:400])
    return p.stdout.strip()


def mint(aud="account0", roles="editor", **kw):
    args = [sys.executable, os.path.join(HERE, "p14", "mint_identity.py"), "--key", KEY, "--kid", KID, "--iss", ZER0,
            "--aud", aud, "--sub", "u_gate", "--email", "gate@acme.test", "--name", "Gate Person", "--tenant", "acme",
            "--roles", roles, "--slack-user-id", "UGATE01"]
    for k, v in kw.items():
        args += ["--" + k.replace("_", "-"), str(v)]
    return subprocess.run(args, check=True, capture_output=True, text=True).stdout.strip()


# ------------------------------------------------------------------ MCP (account0 /mcp, as Zer0 calls it for Slack)
_rid = [0]


def mcp(method, params=None, identity=None, timeout=150):
    _rid[0] += 1
    h = {"authorization": "Bearer " + SECRETS["P14_ACCOUNT0_MCP_TOKEN"], "accept": "application/json, text/event-stream",
         "mcp-protocol-version": "2025-06-18"}
    if identity:
        h["x-zer0-identity"] = identity
    s, _, b = raw("POST", A0 + "/mcp", {"jsonrpc": "2.0", "id": _rid[0], "method": method, "params": params or {}}, h, timeout)
    try:
        j = json.loads(b or b"null")
    except ValueError:
        j = {"_raw": b[:300].decode("utf-8", "replace")}
    return s, j


def tool(name, args, identity, timeout=150):
    s, j = mcp("tools/call", {"name": name, "arguments": args}, identity, timeout)
    check(s == 200 and isinstance(j, dict) and "result" in j, f"MCP tools/call {name} -> 200 with a result", 200, {"status": s, "body": j})
    return j["result"]


def structured(r):
    sc = r.get("structuredContent")
    if sc is None:
        try:
            sc = json.loads(r["content"][0]["text"])
        except Exception:
            sc = None
    return sc


# ------------------------------------------------------------------ matching
def norm_no(s):
    return re.sub(r"[^A-Z0-9]", "", (s or "").upper())


def find(rows, fid):
    f = FX[str(fid)]
    hits = [r for r in rows if norm_no(r.get("invoiceNo")) == norm_no(f["invoiceNo"])]
    return hits[0] if hits else None


def brief(rows):
    return [{k: r.get(k) for k in ("id", "status", "direction", "party", "invoiceNo", "invoiceDate", "filename", "skipReason")} for r in rows]


def view():
    s, v = a0("GET", f"/api/gst-pack/{PERIOD}")
    check(s == 200 and isinstance(v, dict), f"GET /api/gst-pack/{PERIOD} -> {s}", 200, s if s != 200 else v)
    return v


def usage():
    s, u = a0("GET", "/api/llm/usage")
    if s != 200 or not isinstance(u, dict):
        return None, None
    months = u.get("months") or []
    return int(sum(int(m.get("calls") or 0) for m in months)), float(sum(float(m.get("cost_usd") or 0) for m in months))


def counters_of(obj):
    c = obj.get("counters") if isinstance(obj.get("counters"), dict) else obj
    return {k: c.get(k) for k in COUNTERS}


def wait_run(run_id, label, limit=360):
    t0, last = time.time(), None
    while True:
        s, run = a0("GET", f"/api/gst-pack/collections/{run_id}")
        check(s == 200, f"GET /api/gst-pack/collections/{run_id} -> 200", 200, {"status": s, "body": run})
        state = (run.get("status"),) + tuple(run.get(k) for k in COUNTERS)
        if state != last:
            print(f"  {label} {int(time.time() - t0)}s: {run.get('status')} " + " ".join(f"{k}={run.get(k)}" for k in COUNTERS), flush=True)
            last = state
        if run.get("status") != "RUNNING" or time.time() - t0 > limit:
            return run
        time.sleep(1.5)


# ------------------------------------------------------------------ the flow
def sign_in():
    # A Zer0 browser session for u_gate (Google is not available in a gate): cookie value -> SHA-256 in web_session,
    # exactly as zer0 WebSessions.create stores it.
    value = secrets.token_urlsafe(32)
    psql("INSERT INTO web_session (id_hash, user_id, csrf, expires_at) VALUES "
         f"(decode('{hashlib.sha256(value.encode()).hexdigest()}', 'hex'), 'u_gate', '{secrets.token_urlsafe(24)}', now() + interval '1 hour')")
    ok("Zer0 web session for u_gate inserted (hash only)")
    zer0_cookie = "__Host-zer0_session=" + value

    s, hd, b = raw("GET", A0 + "/auth/zer0/login?return_to=/gst-pack")
    take_cookies(hd)
    loc = header(hd, "location") or ""
    check(s in (302, 303) and loc.startswith(ZER0 + "/oauth2/authorize"), "account0 /auth/zer0/login -> 302 to Zer0 authorize",
          ZER0 + "/oauth2/authorize?…", {"status": s, "location": loc[:120]})
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(loc).query)
    check(q.get("client_id") == ["account0"] and q.get("code_challenge_method") == ["S256"] and q.get("state") and q.get("nonce")
          and q.get("redirect_uri") == [UI + "/auth/zer0/callback"],
          "authorize request has client_id account0, PKCE S256, state, nonce, redirect_uri = ACCOUNT0_PUBLIC_URL/auth/zer0/callback",
          None, {k: (v if k not in ("state", "nonce", "code_challenge") else "…") for k, v in q.items()})

    s, hd, b = raw("GET", loc, headers={"cookie": zer0_cookie})
    loc2 = header(hd, "location") or ""
    check(s in (302, 303) and loc2.startswith(UI + "/auth/zer0/callback?") and "code=" in loc2,
          "Zer0 /oauth2/authorize (signed-in u_gate) -> 302 to account0 callback with a code", "302 → …/auth/zer0/callback?code=…",
          {"status": s, "location": re.sub(r"code=[^&]+", "code=…", loc2)[:160], "body": b[:300].decode("utf-8", "replace")})

    # The callback is served by the backend (the UI only proxies /auth/*); call it there so the gate does not need the UI.
    cb = A0 + loc2[len(UI):]
    s, hd, b = raw("GET", cb, headers={"cookie": cookie_header()})
    take_cookies(hd)
    loc3 = header(hd, "location") or ""
    check(s in (302, 303) and "account0_session" in COOKIES and "/login?error" not in loc3,
          "account0 /auth/zer0/callback -> account0_session cookie + 302 to return_to", "302 + account0_session",
          {"status": s, "location": loc3, "cookies": sorted(COOKIES), "body": b[:300].decode("utf-8", "replace")})
    sc = [v for k, v in hd if k.lower() == "set-cookie" and v.startswith("account0_session=")][0]
    check("httponly" in sc.lower() and "samesite=lax" in sc.lower() and "secure" not in sc.lower(),
          "account0_session is HttpOnly, SameSite=Lax, not Secure on http")
    with open(os.path.join(P14, "session.cookie"), "w") as f:
        os.chmod(f.name, 0o600)
        f.write(COOKIES["account0_session"])

    s, me = a0("GET", "/api/auth/me")
    check(s == 200 and me.get("zer0") is True and me.get("signedIn") is True and me.get("tenant") == "acme"
          and me.get("role") == "admin" and me.get("email") == "gate@acme.test" and me.get("canCollect") is True,
          "/api/auth/me: signed in via Zer0 as gate@acme.test, tenant acme, role admin, canCollect",
          {"zer0": True, "signedIn": True, "tenant": "acme", "role": "admin", "canCollect": True}, me)

    s, anon = raw("GET", A0 + f"/api/gst-pack/{PERIOD}")[0:2]
    eq(s, 401, "month view without a session")


def main():
    sign_in()

    # company profile = Acme (admin)
    s, co = a0("PUT", "/api/company", EXP["company"])
    check(s == 200 and co.get("gstin") == EXP["company"]["gstin"], "Acme company profile saved through the Zer0 session", EXP["company"], co)

    calls0, _ = usage()
    check(calls0 is not None, f"LLM usage readable ({calls0} calls so far)")
    st0 = fake_stats()

    # ---- MCP collect_month as Zer0 would call it for Slack
    s, init = mcp("initialize", {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "zer0-gate"}})
    check(s == 200 and (init.get("result") or {}).get("protocolVersion"), "account0 MCP initialize", "result", init)
    s, tl = mcp("tools/list")
    names = sorted(t.get("name") for t in (tl.get("result") or {}).get("tools", []))
    check({"collect_month", "month_summary"} <= set(names), "account0 MCP tools/list has collect_month + month_summary", None, names)
    s, j = raw("POST", A0 + "/mcp", {"jsonrpc": "2.0", "id": 1, "method": "tools/list"})[0:2]
    eq(s, 401, "account0 /mcp without bearer")

    t0 = time.time()
    r = tool("collect_month", {"month": PERIOD, "wait_seconds": 60}, mint())
    sc = structured(r) or {}
    check(not r.get("isError") and sc.get("runId"), "collect_month (identity aud account0, sub u_gate, editor) started a run",
          "runId", r)
    run_id = sc["runId"]
    check(str(sc.get("url") or "").endswith(f"/gst-pack?period={PERIOD}") or PERIOD in str(sc.get("url")), f"collect_month url points at the month ({sc.get('url')})")
    run = wait_run(run_id, "run 1") if sc.get("status") == "RUNNING" else a0("GET", f"/api/gst-pack/collections/{run_id}")[1]
    eq(run.get("status"), "DONE", f"run {run_id} status after {int(time.time() - t0)}s")
    eq(run.get("trigger"), "MCP", "run trigger")
    eq(counters_of(run), {k: EXP["counters"][k] for k in COUNTERS}, "run 1 counters (fixtures/gst-pack/gmail/expected.json)")
    print(f"  run 1 message: {run.get('message')}", flush=True)
    st1 = fake_stats()
    eq(st1["document_fetches"] - st0["document_fetches"], EXP["counters"]["docsFetched"], "fake inbox0 document fetches in run 1")
    calls1, _ = usage()
    extracted_docs = EXP["counters"]["docsFetched"] - EXP["counters"]["duplicates"]
    check(calls1 - calls0 >= extracted_docs, f"run 1 made {calls1 - calls0} LLM calls (>= {extracted_docs}: one per new document; the SHA-256 resend made none)",
          extracted_docs, calls1 - calls0)

    # ---- month view rows
    v = view()
    eq(brief(v.get("processing") or []), [], "no rows processing")
    eq(brief(v.get("failed") or []), [], "no FAILED rows")
    eq(brief(v.get("needsDirection") or []), [], "Needs direction is empty")
    rows = {}
    for key, ids in (("in", EXP["rows"]["in"]), ("out", EXP["rows"]["out"]), ("skipped", EXP["rows"]["skipped"])):
        lst = v.get(key) or []
        for fid in ids:
            r = find(lst, fid)
            check(r is not None, f"{FX[str(fid)]['invoiceNo']} ({FX[str(fid)]['party']}) is in {key}", FX[str(fid)]["invoiceNo"], brief(lst))
            rows[str(fid)] = r
        eq(len(lst), len(ids), f"{key} has exactly {len(ids)} rows")
    for fid in EXP["rows"]["in"] + EXP["rows"]["out"]:
        r, f = rows[str(fid)], FX[str(fid)]
        eq(r.get("status"), "INCLUDED", f"{f['invoiceNo']} status")
        eq(r.get("direction"), f["direction"], f"{f['invoiceNo']} direction")
        eq(r.get("invoiceDate"), f["invoiceDate"], f"{f['invoiceNo']} invoice date")
        if f.get("inrKnown", True):
            act = {k: (r.get(k) or 0) if k == "cessPaise" else r.get(k) for k in MONEY}
            eq(act, {k: f[k] for k in MONEY}, f"{f['invoiceNo']} paise")
        srcs = r.get("sources") or []
        want = EXP["rows"]["sources"][str(fid)]
        eq(sorted(x.get("mailbox") for x in srcs), sorted(want), f"{f['invoiceNo']} source mailboxes")
        for x in srcs:
            eq(x.get("kind"), "GMAIL", f"{f['invoiceNo']} source kind")
            msg = [m for m in EXP["messages"] if m["mailbox"] == x.get("mailbox") and (
                (fid == "R" and m["role"] == "html_receipt") or (m.get("fixture") == fid))]
            check(x.get("emailLink") in [m["email_link"] for m in msg], f"{f['invoiceNo']} source {x.get('mailbox')} links to the email",
                  [m["email_link"] for m in msg], x.get("emailLink"))
            check(bool(x.get("subject")) and bool(x.get("emailDate")), f"{f['invoiceNo']} source has subject + email date", None, x)
    sk = rows["8"]
    check(re.search(r"pro\s*-?\s*forma", sk.get("skipReason") or "", re.I) is not None, f"proforma skipped with reason {sk.get('skipReason')!r}")
    eq(rows["6"].get("directionSource") in ("GSTIN", "NAME", "AI", "MAILBOX"), True, f"Sent invoice direction basis {rows['6'].get('directionSource')}")
    # HTML receipt: a PDF row
    rr = rows["R"]
    s, _, pdf = raw("GET", A0 + f"/api/gst-pack/items/{rr['id']}/document", headers={"cookie": cookie_header()})
    check(s == 200 and pdf[:5] == b"%PDF-", f"HTML receipt row {rr['id']} document is a PDF ({len(pdf)} bytes)", "%PDF-", pdf[:20])
    # totals
    tot = lambda t: {k: t.get(k) for k in ("count",) + MONEY}
    eq(tot(v["totals"]["in"]), EXP["totals"]["in"], "In totals (1, 2, receipt; 4 has no INR value)")
    eq(tot(v["totals"]["out"]), EXP["totals"]["out"], "Out totals (6)")
    gs = v.get("gstSummary") or {}
    eq({k: gs.get(k) for k in ("paidPaise", "collectedPaise", "differencePaise")}, EXP["gstSummary"], "GST summary")
    lc = v.get("latestCollection") or {}
    eq((lc.get("id"), lc.get("status")), (run_id, "DONE"), "month view latestCollection")
    st = v.get("stubs") or {}
    eq({k: st.get(k) for k in ("collect", "share", "hints")}, {"collect": False, "share": False, "hints": False}, "stubs are all false (collect P14, share/hints P16)")

    # ---- month_summary == month view
    r = tool("month_summary", {"month": PERIOD}, mint(roles="viewer"))
    ms = structured(r) or {}
    check(not r.get("isError"), "month_summary (viewer) ok", None, r)
    for side in ("in", "out"):
        part = ms.get(side) or {}
        t = part.get("totals") if isinstance(part.get("totals"), dict) else part
        eq({k: t.get(k) for k in MONEY}, {k: v["totals"][side][k] for k in MONEY}, f"month_summary {side} totals = month view")
        check(part.get("count") in (v["totals"][side]["count"], len(v.get(side) or [])),
              f"month_summary {side} count {part.get('count')} = month view", [v["totals"][side]["count"], len(v.get(side) or [])], part.get("count"))
    mg = ms.get("gstSummary") or {}
    eq({k: mg.get(k) for k in ("paidPaise", "collectedPaise", "differencePaise")}, EXP["gstSummary"], "month_summary gstSummary = month view")

    # ---- re-run: nothing fetched, no LLM call
    st2 = fake_stats()
    r = tool("collect_month", {"month": PERIOD, "wait_seconds": 60}, mint())
    sc = structured(r) or {}
    check(not r.get("isError") and sc.get("runId") and sc["runId"] != run_id, "second collect_month started a new run", None, r)
    run2 = wait_run(sc["runId"], "run 2") if sc.get("status") == "RUNNING" else a0("GET", f"/api/gst-pack/collections/{sc['runId']}")[1]
    eq(run2.get("status"), "DONE", "run 2 status")
    eq(counters_of(run2), {k: EXP["countersRerun"][k] for k in COUNTERS}, "run 2 counters (everything already collected)")
    bodies = sum(1 for m in EXP["messages"] if m["candidate"] and m["body_candidate"])
    eq(fake_stats()["document_fetches"] - st2["document_fetches"], bodies,
       f"run 2 fetched only the {bodies} email-body rendering(s) again (re-asked for a vendor PDF; still a rendering)")
    calls2, _ = usage()
    eq(calls2, calls1, "run 2 made 0 LLM calls (usage count unchanged)")
    v2 = view()
    eq((len(v2.get("in") or []), len(v2.get("out") or []), len(v2.get("skipped") or [])), (len(v.get("in")), len(v.get("out")), len(v.get("skipped"))),
       "run 2 added no rows")

    # ---- inbox0 now offers the HTML receipt's vendor PDF (hosted_link, pay.stripe.com)
    hr = EXP["hostedReceipt"]
    s, _, b = raw("POST", INBOX0 + "/_fake/hosted", {"mailbox": hr["mailbox"], "message_id": hr["message_id"], "on": True})
    check(s == 200, "fake inbox0 serves the receipt's vendor PDF from now on (POST /_fake/hosted)", 200, s)
    before_r = find(v2.get("in") or [], "R")

    # ---- UI path: collect via the signed-in session (delegation from the ID token at sign-in) → upgrades the receipt
    st3 = fake_stats()
    s, j = a0("POST", f"/api/gst-pack/{PERIOD}/collect")
    check(s == 200 and isinstance(j.get("runId"), int), "POST /api/gst-pack/2026-11/collect (session) -> runId", 200, {"status": s, "body": j})
    run3 = wait_run(j["runId"], "run 3 (UI)")
    eq((run3.get("status"), run3.get("trigger")), ("DONE", "UI"), "UI-triggered run status + trigger")
    eq(counters_of(run3), {k: EXP["countersUpgrade"][k] for k in COUNTERS}, "UI run counters (receipt upgraded to the vendor PDF)")
    print(f"  run 3 message: {run3.get('message')}", flush=True)
    st3b = fake_stats()
    check(st3b["find_calls"] > st3["find_calls"] and st3b["document_fetches"] - st3["document_fetches"] == bodies,
          "UI run searched inbox0 with the session delegation and only re-asked the email body", None, {"before": st3, "after": st3b})
    calls3, _ = usage()
    eq(calls3 - calls2, 1, "the upgrade made exactly 1 LLM call (the vendor PDF's extraction)")
    v3 = view()
    rr3 = find(v3.get("in") or [], "R")
    f = FX["R"]
    check(rr3 is not None, "the receipt row is still in In after the upgrade", f["invoiceNo"], brief(v3.get("in") or []))
    eq(rr3.get("id"), before_r.get("id"), "same pack row id (upgraded in place)")
    eq((rr3.get("status"), rr3.get("direction"), rr3.get("invoiceDate")), ("INCLUDED", f["direction"], f["invoiceDate"]), "receipt row status/direction/date after the upgrade")
    eq({k: (rr3.get(k) or 0) if k == "cessPaise" else rr3.get(k) for k in MONEY}, {k: f[k] for k in MONEY}, "receipt row paise read from the vendor PDF")
    check(norm_no(rr3.get("invoiceNo")) == norm_no(f["invoiceNo"]) and "UPGRADED_DOCUMENT" not in json.dumps(rr3.get("flags")),
          f"vendor PDF invoice number {rr3.get('invoiceNo')} = the email body's (no UPGRADED_DOCUMENT flag)", f["invoiceNo"], rr3.get("invoiceNo"))
    srcs = rr3.get("sources") or []
    eq([(x.get("kind"), x.get("mailbox"), x.get("fetchSource"), x.get("linkHost")) for x in srcs], [("GMAIL", hr["mailbox"], "hosted_link", hr["link_host"])],
       "receipt source = Gmail · vendor PDF (pay.stripe.com)")
    check(rr3.get("documentId") != before_r.get("documentId"), f"receipt row document {before_r.get('documentId')} -> {rr3.get('documentId')}")
    s, _, pdf = raw("GET", A0 + f"/api/gst-pack/items/{rr3['id']}/document", headers={"cookie": cookie_header()})
    eq((s, hashlib.sha256(pdf).hexdigest()), (200, hr["sha256"]), "receipt row's document is the vendor PDF (sha256)")
    tot3 = lambda t: {k: t.get(k) for k in ("count",) + MONEY}
    eq(tot3(v3["totals"]["in"]), EXP["totals"]["in"], "In totals unchanged by the upgrade")
    with open(os.path.join(P14, "ui_run.json"), "w") as f:
        json.dump(run3, f)



def disable_link_checks():
    with open(os.path.join(P14, "session.cookie")) as f:
        COOKIES["account0_session"] = f.read().strip()
    # ---- agent link disabled in Zer0 -> Zer0's reason, no inbox0 call
    psql("UPDATE agent_link SET enabled = false, updated_at = now() WHERE tenant = 'acme' AND source_agent = 'account0' AND target_agent = 'inbox0'")
    ok("agent link account0 -> inbox0 disabled in Zer0 (SQL)")
    st = fake_stats()
    r = tool("collect_month", {"month": PERIOD, "wait_seconds": 30}, mint())
    text = " ".join(c.get("text", "") for c in r.get("content") or [] if isinstance(c, dict))
    check(r.get("isError") is True and LINK_REASON in text, f"collect_month with the link disabled -> isError with Zer0's link reason: {text[:160]!r}",
          f"isError + …{LINK_REASON}…", r)
    st2 = fake_stats()
    eq(st2["document_fetches"], st["document_fetches"], "fake inbox0 document_fetches unchanged")
    eq((st2["find_calls"], st2["tool_calls"]), (st["find_calls"], st["tool_calls"]), "no inbox0 call at all (find/tool calls unchanged)")
    s, j = a0("POST", f"/api/gst-pack/{PERIOD}/collect")
    if s == 200 and isinstance(j.get("runId"), int):
        run = wait_run(j["runId"], "run (UI, link disabled)", limit=60)
        check(run.get("status") == "FAILED" and LINK_REASON in (run.get("message") or ""), f"UI collect with the link disabled -> FAILED: {run.get('message')!r}",
              f"FAILED …{LINK_REASON}…", run)
    else:
        check(LINK_REASON in json.dumps(j), f"UI collect with the link disabled refused ({s}) with the link reason", LINK_REASON, j)
    eq(fake_stats()["tool_calls"], st["tool_calls"], "still no inbox0 call")
    psql("UPDATE agent_link SET enabled = true, updated_at = now() WHERE tenant = 'acme' AND source_agent = 'account0' AND target_agent = 'inbox0'")
    ok("agent link re-enabled")

    # ---- after the upgrade: nothing left to re-ask → 0 documents fetched, 0 LLM calls
    calls0, _ = usage()
    st = fake_stats()
    r = tool("collect_month", {"month": PERIOD, "wait_seconds": 60}, mint())
    sc = structured(r) or {}
    check(not r.get("isError") and sc.get("runId"), "collect_month after the upgrade started a run", None, r)
    run = wait_run(sc["runId"], "run (after upgrade)") if sc.get("status") == "RUNNING" else a0("GET", f"/api/gst-pack/collections/{sc['runId']}")[1]
    eq(run.get("status"), "DONE", "run after the upgrade status")
    eq(counters_of(run), {k: EXP["countersRerun"][k] for k in COUNTERS}, "run after the upgrade counters (all known, nothing upgraded)")
    eq(fake_stats()["document_fetches"] - st["document_fetches"], 0, "run after the upgrade fetched 0 documents (vendor PDF is not re-asked)")
    calls1, _ = usage()
    eq(calls1, calls0, "run after the upgrade made 0 LLM calls")


def spend():
    try:
        n, cost = usage()
    except Exception:
        n = None
    if n is not None:
        print(f"LLM spend this gate: ${cost:.4f} ({n} calls)", flush=True)


if __name__ == "__main__":
    stage = sys.argv[1] if len(sys.argv) > 1 else "flow"
    try:
        main() if stage == "flow" else disable_link_checks()
    finally:
        spend()
