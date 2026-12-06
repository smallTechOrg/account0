"""P16 gate body: CA share link (C20) + gap hints (C21) against the seeded packs (scripts/p16/seed-packs.sql). No LLM spend.

Usage:
  python3 gate_p16.py main   <backendBase> <publicUrl> <tokensFile>   # hints, expected docs, share links; writes tokens
  python3 gate_p16.py expiry <backendBase> <tokensFile>               # after a restart with ACCOUNT0_CLOCK_OFFSET_DAYS=2
Python 3 standard library only. Every assertion prints a PASS line; the first failure prints expected vs actual and exits 1.
The tokens file (JSON) carries the share tokens to the expiry step and to scripts/ui_p16.mjs.
"""
import io, json, re, sys, urllib.error, urllib.parse, urllib.request, zipfile
from datetime import datetime, timedelta, timezone

MODE = sys.argv[1] if len(sys.argv) > 1 else ""
BASE = sys.argv[2].rstrip("/") if len(sys.argv) > 2 else ""

COMPANY = "Acme Analytics Pvt Ltd"
NOV, OCT = "2026-11", "2026-10"
CA_UA = "gate-p16-ca/1.0"
CA_XFF = "203.0.113.7, 10.0.0.1"
CA_IP = "203.0.113.7"
MAILBOX = "tools@acme.test"
EMAIL_FROM = "receipts@notion-billing.test"

CLOUDLY_HINT = "No invoice from Cloudly Software Pvt Ltd this month (seen Aug, Sep, Oct)"
SERIES_HINT = "INV-0043 missing between INV-0042 and INV-0044"
GOOGLE_OCT_HINT = ("Google Cloud tax invoice for October 2026 not found — download it from Cloud Console → Billing → Invoices → "
                   "'All tax and statutory documents' (available by the 5th working day) and upload it here.")
GOOGLE_VENDOR_OCT_HINT = "No invoice from Google Cloud India Pvt Ltd this month (seen Aug, Sep)"
NOTION_HINT = ("Notion Labs Inc NTN-2026-10-118: collected from the email body only — the vendor's receipt link has expired; "
               "download the PDF from the vendor's billing page if your CA needs it.")
RENT_LABEL = "Office rent invoice"
RENT_NOV_HINT = "Office rent invoice for November 2026 not found — upload it here."
KEY_RE = re.compile(r"^[a-z0-9:._-]+$")
CA_ITEM_FORBIDDEN = ("invoiceId", "invoiceStatus", "documentId", "filename")
CA_SOURCE_FORBIDDEN = ("mailbox", "emailLink", "subject", "uploadedBy", "from", "emailFrom")


# ------------------------------------------------------------------ http
def http(method, path, body=None, headers=None, timeout=60):
    """(status, headers{lower-case name: value}, raw bytes). Never sends cookies (urllib keeps no cookie jar)."""
    data = json.dumps(body).encode() if body is not None else None
    h = {"content-type": "application/json"} if data is not None else {}
    h.update(headers or {})
    req = urllib.request.Request(BASE + path, data=data, method=method, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, {k.lower(): v for k, v in r.headers.items()}, r.read()
    except urllib.error.HTTPError as e:
        return e.code, {k.lower(): v for k, v in e.headers.items()}, e.read()
    except urllib.error.URLError as e:
        return 0, {}, str(e).encode()


def js(raw):
    try:
        return json.loads(raw or b"null")
    except ValueError:
        return {"_raw": raw[:300].decode("utf-8", "replace")}


def call(method, path, body=None, headers=None):
    s, _, raw = http(method, path, body, headers)
    return s, js(raw)


CA_HEADERS = {"User-Agent": CA_UA, "X-Forwarded-For": CA_XFF}


def ca(path):
    """A public CA request as a browser without any session would make it."""
    return http("GET", path, headers=CA_HEADERS)


# ------------------------------------------------------------------ assertions
def ok(msg):
    print("PASS: " + msg, flush=True)


def check(cond, msg, expected=None, actual=None):
    if cond:
        ok(msg)
        return
    print("FAIL: " + msg, flush=True)
    if expected is not None or actual is not None:
        print("  expected: " + json.dumps(expected, default=str, ensure_ascii=False), flush=True)
        print("  actual:   " + json.dumps(actual, default=str, ensure_ascii=False)[:3000], flush=True)
    sys.exit(1)


def eq(actual, expected, msg):
    check(actual == expected, f"{msg} = {json.dumps(expected, default=str, ensure_ascii=False)}", expected, actual)


def status(s, want, msg, body=None):
    check(s == want, f"{msg} -> HTTP {want}", want, {"status": s, "body": body})


def ts(s):
    return datetime.fromisoformat(str(s).replace("Z", "+00:00"))


# ------------------------------------------------------------------ owner API
def view(period):
    s, v = call("GET", f"/api/gst-pack/{period}")
    status(s, 200, f"GET /api/gst-pack/{period}", v)
    return v


def hints(period):
    v = view(period)
    check(isinstance(v.get("hints"), list), f"{period}: view.hints is a list", "list", v.get("hints"))
    return v["hints"], v


def texts(hs):
    return [h.get("text") for h in hs]


def kinds(hs):
    return [h.get("kind") for h in hs]


def expected_docs():
    s, d = call("GET", "/api/gst-pack/expected-docs")
    status(s, 200, "GET /api/gst-pack/expected-docs", d)
    return d


def links(period):
    s, d = call("GET", f"/api/gst-pack/{period}/share-links")
    status(s, 200, f"GET /api/gst-pack/{period}/share-links", d)
    return d


def link_by_id(period, lid):
    hit = [l for l in links(period) if l.get("id") == lid]
    check(len(hit) == 1, f"owner list of {period} contains link {lid}", 1, len(hit))
    return hit[0]


def token_of(url):
    return url.rsplit("/ca/", 1)[1]


def walk_keys(o, acc):
    if isinstance(o, dict):
        for k, v in o.items():
            acc.add(k)
            walk_keys(v, acc)
    elif isinstance(o, list):
        for v in o:
            walk_keys(v, acc)
    return acc


def check_ca_headers(h, what):
    eq(h.get("cache-control"), "no-store", f"{what}: Cache-Control")
    eq(h.get("referrer-policy"), "no-referrer", f"{what}: Referrer-Policy")
    eq(h.get("x-robots-tag"), "noindex", f"{what}: X-Robots-Tag")


def zip_entries(raw):
    z = zipfile.ZipFile(io.BytesIO(raw))
    return {n: z.read(n) for n in z.namelist()}


def expired_body(s, h, raw, what):
    status(s, 410, what, js(raw))
    eq(js(raw), {"error": "expired", "company": COMPANY}, f"{what}: body")
    check_ca_headers(h, what)


# ------------------------------------------------------------------ main step
def step_hints():
    # --- November: recurring vendor + series gap, nothing else
    nov, v = hints(NOV)
    eq(texts(nov), [CLOUDLY_HINT, SERIES_HINT], "hints(2026-11) texts (exact, in order)")
    eq(kinds(nov), ["RECURRING_VENDOR", "SERIES_GAP"], "hints(2026-11) kinds")
    eq(v.get("hintsDismissed"), 0, "hints(2026-11) hintsDismissed before any dismissal")
    eq(v.get("stubs"), {"collect": False, "share": False, "hints": False}, "view.stubs (P16: nothing is a stub any more)")
    for h in nov:
        check(isinstance(h.get("key"), str) and KEY_RE.match(h["key"]) is not None, f"hint key {h.get('key')!r} uses [a-z0-9:._-] only",
              "^[a-z0-9:._-]+$", h.get("key"))
        check(set(h) >= {"key", "kind", "text", "party", "itemId"}, f"hint {h.get('key')} has key/kind/text/party/itemId",
              ["key", "kind", "text", "party", "itemId"], sorted(h))
    eq(nov[0]["key"], "vendor:29aahcc5512m1z3", "Cloudly hint key (vendor:<GSTIN>, lower-cased)")
    check(nov[1]["key"].startswith("series:"), "series hint key starts with 'series:'", "series:…", nov[1]["key"])
    again, _ = hints(NOV)
    eq([h["key"] for h in again], [h["key"] for h in nov], "hint keys are stable across requests")

    # --- October: expected Google Cloud document + body-only Notion receipt (Google Cloud recurring hint suppressed)
    octv = view(OCT)
    notion = [r for r in octv["in"] if r.get("party") == "Notion Labs Inc"]
    check(len(notion) == 1, "October In list has the Notion Labs Inc row", 1, len(notion))
    notion_id = notion[0]["id"]
    octh = octv["hints"]
    eq(kinds(octh), ["EXPECTED_DOC", "BODY_ONLY"], "hints(2026-10) kinds (exact, in order)")
    eq(texts(octh), [GOOGLE_OCT_HINT, NOTION_HINT], "hints(2026-10) texts")
    check("for October 2026" in octh[0]["text"], "Google Cloud hint names 'for October 2026'", "for October 2026", octh[0]["text"])
    eq(octh[0]["key"], "expected:google-cloud", "October expected-doc hint key")
    eq(octh[1]["key"], f"body:{notion_id}", "October body-only hint key")
    eq(octh[1].get("itemId"), notion_id, "October body-only hint itemId")
    original_oct = texts(octh)

    # --- dismiss the November series hint -> gone, hintsDismissed 1 (idempotent)
    series_key = nov[1]["key"]
    s, d = call("POST", f"/api/gst-pack/{NOV}/hints/{urllib.parse.quote(series_key, safe=':')}/dismiss")
    status(s, 200, f"POST dismiss {series_key}", d)
    eq(d, {"ok": True}, "dismiss response")
    nov2, v2 = hints(NOV)
    eq(texts(nov2), [CLOUDLY_HINT], "hints(2026-11) after dismissing the series hint")
    eq(v2.get("hintsDismissed"), 1, "hintsDismissed after one dismissal")
    s, d = call("POST", f"/api/gst-pack/{NOV}/hints/{urllib.parse.quote(series_key, safe=':')}/dismiss")
    status(s, 200, "dismiss again (idempotent)", d)
    eq(view(NOV).get("hintsDismissed"), 1, "hintsDismissed still 1 after a repeated dismissal")
    eq(texts(hints(OCT)[0]), original_oct, "dismissal is per month: October hints unchanged")

    # --- expected documents: built-in Google Cloud
    docs = expected_docs()
    check(len(docs) >= 1 and docs[0].get("key") == "google-cloud", "expected docs list starts with built-in 'google-cloud'",
          "google-cloud", [x.get("key") for x in docs])
    g = docs[0]
    eq({k: g.get(k) for k in ("label", "matchNames", "builtin", "enabled")},
       {"label": "Google Cloud tax invoice", "matchNames": ["Google Cloud India", "Google Cloud"], "builtin": True, "enabled": True},
       "built-in google-cloud entry")
    s, d = call("POST", "/api/gst-pack/expected-docs/google-cloud/enabled", {"enabled": False})
    status(s, 200, "disable google-cloud", d)
    eq((d.get("key"), d.get("enabled"), d.get("builtin")), ("google-cloud", False, True), "disable google-cloud response (key, enabled, builtin)")
    octh2, _ = hints(OCT)
    check(all(h.get("key") != "expected:google-cloud" for h in octh2), "google-cloud disabled -> its October hint is gone",
          "no expected:google-cloud", [h.get("key") for h in octh2])
    # no EXPECTED_DOC hint any more, so nothing suppresses the Google Cloud recurring-vendor hint (seen Aug, Sep)
    eq(texts(octh2), [GOOGLE_VENDOR_OCT_HINT, NOTION_HINT], "hints(2026-10) with google-cloud disabled")
    eq(expected_docs()[0].get("enabled"), False, "expected docs list shows google-cloud disabled")
    s, d = call("POST", "/api/gst-pack/expected-docs/google-cloud/enabled", {"enabled": True})
    status(s, 200, "re-enable google-cloud", d)
    eq(d.get("enabled"), True, "re-enable google-cloud response enabled")
    eq(texts(hints(OCT)[0]), original_oct, "google-cloud re-enabled -> October hints back")
    s, d = call("POST", "/api/gst-pack/expected-docs/google-cloud/enabled", {})
    status(s, 400, "enabled without a boolean", d)

    # --- custom expected document
    for bad, what in (({"matchNames": ["Acme Estates"]}, "no label"), ({"label": RENT_LABEL}, "no matchNames"),
                      ({"label": RENT_LABEL, "matchNames": []}, "empty matchNames"),
                      ({"label": RENT_LABEL, "matchNames": [""]}, "blank match name"),
                      ({"label": "   ", "matchNames": ["Acme Estates"]}, "blank label")):
        s, d = call("POST", "/api/gst-pack/expected-docs", bad)
        status(s, 400, f"add expected doc with {what}", d)
    s, rent = call("POST", "/api/gst-pack/expected-docs", {"label": RENT_LABEL, "matchNames": ["Acme Estates"]})
    status(s, 200, "add custom expected doc 'Office rent invoice'", rent)
    check(str(rent.get("key", "")).startswith("custom-"), "custom entry key is custom-<id>", "custom-<id>", rent.get("key"))
    eq({k: rent.get(k) for k in ("label", "matchNames", "builtin", "enabled")},
       {"label": RENT_LABEL, "matchNames": ["Acme Estates"], "builtin": False, "enabled": True}, "custom entry")
    keys = [x.get("key") for x in expected_docs()]
    eq(keys, ["google-cloud", rent["key"]], "expected docs list (built-ins first)")
    nov3, _ = hints(NOV)
    eq(texts(nov3), [RENT_NOV_HINT, CLOUDLY_HINT], "hints(2026-11) with the custom expected doc")
    eq(nov3[0].get("key"), f"expected:{rent['key']}", "custom expected-doc hint key")
    s, d = call("DELETE", f"/api/gst-pack/expected-docs/{rent['key']}")
    status(s, 200, "delete the custom expected doc", d)
    eq(d, {"ok": True}, "delete response")
    eq(texts(hints(NOV)[0]), [CLOUDLY_HINT], "custom expected doc deleted -> its hint is gone")
    s, d = call("DELETE", f"/api/gst-pack/expected-docs/{rent['key']}")
    status(s, 404, "delete the custom entry again (unknown)", d)
    s, d = call("DELETE", "/api/gst-pack/expected-docs/google-cloud")
    status(s, 400, "delete the built-in google-cloud", d)
    eq(d.get("error"), "Built-in entries can be disabled, not deleted", "built-in delete error")
    eq([x.get("key") for x in expected_docs()], ["google-cloud"], "expected docs back to the built-in only")
    return notion_id


def step_share(public_url, tokens_file, notion_id):
    public = public_url.rstrip("/")
    # --- create (default 30 days) and validation
    for days in (0, 91, -1, "x"):
        s, d = call("POST", f"/api/gst-pack/{OCT}/share-links", {"expiresInDays": days})
        status(s, 400, f"create share link with expiresInDays={days!r}", d)
    s, d = call("POST", "/api/gst-pack/2026-13/share-links", {})
    status(s, 400, "create share link for a bad period 2026-13", d)
    t0 = datetime.now(timezone.utc)
    s, link = call("POST", f"/api/gst-pack/{OCT}/share-links", {"label": "Gate CA (October)"})
    status(s, 200, "create share link (no expiresInDays)", link)
    eq(link.get("status"), "ACTIVE", "new link status")
    eq(link.get("label"), "Gate CA (October)", "new link label")
    url = str(link.get("url"))
    check(url.startswith(public + "/ca/"), f"url starts with {public}/ca/", public + "/ca/<token>", url)
    token = token_of(url)
    check(re.fullmatch(r"[A-Za-z0-9_-]{43}", token) is not None, "token = 32 random bytes, base64url without padding (43 chars)",
          "43 base64url chars", token)
    exp = ts(link.get("expiresAt"))
    check(abs((exp - (t0 + timedelta(days=30))).total_seconds()) < 600, "expiresAt ≈ now + 30 days",
          (t0 + timedelta(days=30)).isoformat(), link.get("expiresAt"))
    lid = link["id"]
    row = link_by_id(OCT, lid)
    check("url" not in row and token not in json.dumps(row), "owner list never shows the token/url again", "no url", row)
    eq((row.get("status"), row.get("accessCount"), row.get("accesses")), ("ACTIVE", 0, []), "fresh link: ACTIVE, 0 accesses")

    # --- owner reference figures
    owner = view(OCT)
    s, oh, ozip = http("GET", f"/api/gst-pack/{OCT}/zip")
    status(s, 200, f"owner GET /api/gst-pack/{OCT}/zip")
    owner_zip = zip_entries(ozip)

    # --- public view: no cookie, X-Forwarded-For + User-Agent
    s, h, raw = ca(f"/api/ca/{token}")
    status(s, 200, "GET /api/ca/{token} without any cookie", js(raw))
    check_ca_headers(h, "GET /api/ca/{token}")
    cav = js(raw)
    text = raw.decode("utf-8")
    eq(cav.get("period"), OCT, "CA view period")
    eq(cav.get("company"), {"legalName": COMPANY, "gstin": "29AAJCA4821K1ZF"}, "CA view company")
    eq((cav.get("link") or {}).get("label"), "Gate CA (October)", "CA view link label")
    eq((cav.get("link") or {}).get("expiresAt"), link.get("expiresAt"), "CA view link expiresAt")
    for side in ("in", "out"):
        eq([r.get("id") for r in cav.get(side, [])], [r.get("id") for r in owner[side]], f"CA {side} item ids = owner's")
        for cr, orow in zip(cav[side], owner[side]):
            for k in ("party", "gstin", "invoiceNo", "invoiceDate", "docType", "status", "taxablePaise", "cgstPaise", "sgstPaise",
                      "igstPaise", "cessPaise", "totalPaise"):
                if cr.get(k) != orow.get(k):
                    eq(cr.get(k), orow.get(k), f"CA {side} item {cr.get('id')} {k} = owner's")
    ok("CA In/Out rows carry the owner's party, numbers, dates and figures")
    eq(cav.get("totals"), {"in": owner["totals"]["in"], "out": owner["totals"]["out"]}, "CA totals = owner's")
    want_g = {k: owner["gstSummary"][k] for k in ("paidPaise", "collectedPaise", "differencePaise", "rcm", "missingInr")}
    eq({k: (cav.get("gstSummary") or {}).get(k) for k in want_g}, want_g, "CA gstSummary = owner's")
    # nothing that identifies a mailbox, an email or our internal ids
    links_in_owner = sorted({s_.get("emailLink") for r in owner["in"] + owner["out"] for s_ in r.get("sources", []) if s_.get("emailLink")})
    check(len(links_in_owner) >= 1 and MAILBOX in json.dumps(owner), "owner view (control) does show the Gmail mailbox and email link",
          MAILBOX, links_in_owner)
    for needle in [MAILBOX, EMAIL_FROM] + links_in_owner:
        check(needle not in text, f"CA JSON does not contain {needle!r}", "absent", "present")
    keys = walk_keys(cav, set())
    for k in ("emailLink", "mailbox") + CA_ITEM_FORBIDDEN + CA_SOURCE_FORBIDDEN:
        check(k not in keys, f"CA JSON has no key {k!r}", "absent", sorted(keys))
    for side in ("in", "out"):
        for r in cav[side]:
            want_url = f"/api/ca/{token}/items/{r['id']}/document" if r.get("status") == "INCLUDED" else None
            if r.get("documentUrl") != want_url:
                eq(r.get("documentUrl"), want_url, f"CA {side} item {r['id']} documentUrl")
            labels = [s_.get("label") for s_ in r.get("sources", [])]
            if not labels or any(l not in ("Gmail", "Manual") for l in labels):
                eq(labels, ["Gmail or Manual"], f"CA {side} item {r['id']} source labels")
    ok("every CA row has documentUrl /api/ca/{token}/items/{id}/document and source labels Gmail|Manual")
    notion = [r for r in cav["in"] if r.get("id") == notion_id]
    eq([s_.get("label") for s_ in notion[0].get("sources", [])] if notion else None, ["Gmail"], "Notion row source label")

    # --- public ZIP = owner's ZIP
    s, h, zraw = ca(f"/api/ca/{token}/zip")
    status(s, 200, "GET /api/ca/{token}/zip")
    check_ca_headers(h, "GET /api/ca/{token}/zip")
    eq(h.get("content-disposition"), oh.get("content-disposition"), "CA ZIP filename header = owner's")
    ca_zip = zip_entries(zraw)
    eq(sorted(ca_zip), sorted(owner_zip), "CA ZIP entry names = owner's")
    files = [n for n in owner_zip if n.startswith("In/") or n.startswith("Out/")]
    check(len(files) == len(owner["in"]) + len(owner["out"]), "owner ZIP has one In/Out file per included row",
          len(owner["in"]) + len(owner["out"]), files)
    for n in files:
        if ca_zip[n] != owner_zip[n]:
            eq(len(ca_zip[n]), len(owner_zip[n]), f"CA ZIP {n} bytes = owner's")
    ok(f"CA ZIP In/ and Out/ file bytes = owner's ({len(files)} files)")

    # --- access log: VIEW + DOWNLOAD with the first X-Forwarded-For hop and the UA
    row = link_by_id(OCT, lid)
    eq(row.get("accessCount"), 2, "accessCount after view + zip")
    eq([(a.get("action"), a.get("ip"), a.get("userAgent")) for a in row.get("accesses", [])],
       [("DOWNLOAD", CA_IP, CA_UA), ("VIEW", CA_IP, CA_UA)], "access log (newest first: action, ip, userAgent)")

    # --- single document: included item of this month -> the file; another month's item -> 404 (not logged)
    s, h, doc = ca(f"/api/ca/{token}/items/{notion_id}/document")
    status(s, 200, "CA document of an included October item")
    check(h.get("content-type", "").startswith("application/pdf"), "CA document Content-Type application/pdf", "application/pdf",
          h.get("content-type"))
    check_ca_headers(h, "GET /api/ca/{token}/items/{id}/document")
    s2, _, odoc = http("GET", f"/api/gst-pack/items/{notion_id}/document")
    status(s2, 200, "owner document of the same item")
    check(doc == odoc and doc.startswith(b"%PDF"), "CA document bytes = owner's document bytes", len(odoc), len(doc))
    nov_item = view(NOV)["in"][0]["id"]
    s, h, raw = ca(f"/api/ca/{token}/items/{nov_item}/document")
    status(s, 404, "CA document of a November item through the October link", js(raw))
    s, h, raw = ca(f"/api/ca/{token}/items/99999999/document")
    status(s, 404, "CA document of an unknown item", js(raw))
    row = link_by_id(OCT, lid)
    eq(row.get("accessCount"), 3, "accessCount after one document (404s not logged)")
    eq([a.get("action") for a in row.get("accesses", [])], ["DOCUMENT", "DOWNLOAD", "VIEW"], "access actions (newest first)")
    check(all(a.get("ip") == CA_IP and a.get("userAgent") == CA_UA and a.get("at") for a in row["accesses"]),
          "every access has at, ip 203.0.113.7 and the UA", CA_IP, row["accesses"])
    eq(row.get("createdBy"), "local", "createdBy in local mode")

    # --- revoke -> 410 everywhere, nothing new logged
    s, r = call("POST", f"/api/gst-pack/share-links/{lid}/revoke")
    status(s, 200, "revoke the link", r)
    eq(r.get("status"), "REVOKED", "revoke response status")
    check(bool(r.get("revokedAt")), "revoke response has revokedAt", "timestamp", r.get("revokedAt"))
    s, r2 = call("POST", f"/api/gst-pack/share-links/{lid}/revoke")
    status(s, 200, "revoke again (idempotent)", r2)
    eq(r2.get("revokedAt"), r.get("revokedAt"), "second revoke keeps the first revokedAt")
    s, d = call("POST", "/api/gst-pack/share-links/99999999/revoke")
    status(s, 404, "revoke an unknown link id", d)
    for p, what in ((f"/api/ca/{token}", "view"), (f"/api/ca/{token}/zip", "zip"), (f"/api/ca/{token}/items/{notion_id}/document", "document")):
        s, h, raw = ca(p)
        expired_body(s, h, raw, f"revoked link {what}")
    row = link_by_id(OCT, lid)
    eq((row.get("status"), row.get("accessCount")), ("REVOKED", 3), "revoked link: status REVOKED, access count unchanged")

    # --- unknown token
    s, h, raw = ca("/api/ca/" + "A" * 43)
    status(s, 404, "unknown token", js(raw))
    eq(js(raw), {"error": "not found"}, "unknown token body")
    check_ca_headers(h, "unknown token")

    # --- links for the later steps: a 30-day link (UI + expiry control) and a 1-day link (expiry)
    s, l30 = call("POST", f"/api/gst-pack/{OCT}/share-links", {"label": "Gate CA 30 days"})
    status(s, 200, "create the 30-day link for the later steps", l30)
    s, l1 = call("POST", f"/api/gst-pack/{OCT}/share-links", {"label": "Gate CA 1 day", "expiresInDays": 1})
    status(s, 200, "create a link with expiresInDays=1", l1)
    check(abs((ts(l1["expiresAt"]) - (datetime.now(timezone.utc) + timedelta(days=1))).total_seconds()) < 600,
          "1-day link expiresAt ≈ now + 1 day", "now+1d", l1.get("expiresAt"))
    s, l90 = call("POST", f"/api/gst-pack/{OCT}/share-links", {"label": "Gate CA 90 days", "expiresInDays": 90})
    status(s, 200, "create a link with expiresInDays=90 (upper bound)", l90)
    eq([(l.get("id"), l.get("status")) for l in links(OCT)],
       [(l90["id"], "ACTIVE"), (l1["id"], "ACTIVE"), (l30["id"], "ACTIVE"), (lid, "REVOKED")], "owner list newest first with statuses")
    eq(links(NOV), [], "share links are per month: November has none")
    with open(tokens_file, "w") as f:
        json.dump({"period": OCT, "token30": token_of(l30["url"]), "link30": l30["id"], "token1": token_of(l1["url"]),
                   "link1": l1["id"], "tokenRevoked": token, "linkRevoked": lid}, f)
    ok(f"tokens saved for the expiry and UI steps ({tokens_file})")


def main_step():
    if len(sys.argv) != 5:
        sys.exit("usage: python3 gate_p16.py main <backendBase> <publicUrl> <tokensFile>")
    notion_id = step_hints()
    step_share(sys.argv[3], sys.argv[4], notion_id)
    print("P16 hints + expected docs + share links: all checks passed", flush=True)


def expiry_step():
    if len(sys.argv) != 4:
        sys.exit("usage: python3 gate_p16.py expiry <backendBase> <tokensFile>")
    t = json.load(open(sys.argv[3]))
    for p, what in ((f"/api/ca/{t['token1']}", "view"), (f"/api/ca/{t['token1']}/zip", "zip")):
        s, h, raw = ca(p)
        expired_body(s, h, raw, f"1-day link after +2 days: {what}")
    s, h, raw = ca(f"/api/ca/{t['token30']}")
    status(s, 200, "30-day link after +2 days still opens", js(raw))
    eq(js(raw).get("period"), t["period"], "30-day link view period")
    by_id = {l.get("id"): l for l in links(t["period"])}
    eq(by_id.get(t["link1"], {}).get("status"), "EXPIRED", "owner list: 1-day link EXPIRED")
    eq(by_id.get(t["link1"], {}).get("accessCount"), 0, "owner list: expired requests were not logged")
    eq(by_id.get(t["link30"], {}).get("status"), "ACTIVE", "owner list: 30-day link ACTIVE")
    eq(by_id.get(t["linkRevoked"], {}).get("status"), "REVOKED", "owner list: revoked link stays REVOKED")
    print("P16 expiry with ACCOUNT0_CLOCK_OFFSET_DAYS=2: all checks passed", flush=True)


if __name__ == "__main__":
    if MODE == "main":
        main_step()
    elif MODE == "expiry":
        expiry_step()
    else:
        sys.exit("usage: python3 gate_p16.py main|expiry <backendBase> ...")
