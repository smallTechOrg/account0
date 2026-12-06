"""P12 gate body: GST month pack via manual upload with REAL router0 extraction.

Usage: python3 gate_p12.py <backendBase> <fixturesDir>
Python 3 standard library only (urllib, zipfile, xml.etree). Every assertion prints a PASS line; the first failure prints
expected vs actual and exits 1. The LLM spend of the run is printed at the end (also on failure).
"""
import io, json, os, re, sys, time, unicodedata, urllib.error, urllib.request, uuid, zipfile
import xml.etree.ElementTree as ET

BASE = sys.argv[1].rstrip("/")
FIX = sys.argv[2]
EXP = json.load(open(os.path.join(FIX, "expected.json")))
FX = {f["id"]: f for f in EXP["fixtures"]}
E = EXP["expect"]
PERIOD = EXP["uploadPeriod"]
MONEY = ("taxablePaise", "cgstPaise", "sgstPaise", "igstPaise", "cessPaise", "totalPaise")


# ------------------------------------------------------------------ http
def http(method, path, body=None, raw=None, ctype="application/json", timeout=120):
    data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
    headers = {"content-type": ctype} if data is not None else {}
    req = urllib.request.Request(BASE + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()
    except urllib.error.URLError as e:
        return 0, str(e).encode()


def call(method, path, body=None, **kw):
    status, raw = http(method, path, body, **kw)
    try:
        j = json.loads(raw or b"null")
    except ValueError:
        j = {"_raw": raw[:300].decode("utf-8", "replace")}
    return status, j


def multipart(files):
    boundary = uuid.uuid4().hex
    out = b""
    for name in files:
        ctype = "image/png" if name.lower().endswith(".png") else "application/pdf"
        out += (f"--{boundary}\r\nContent-Disposition: form-data; name=\"files\"; filename=\"{name}\"\r\n"
                f"Content-Type: {ctype}\r\n\r\n").encode()
        out += open(os.path.join(FIX, name), "rb").read() + b"\r\n"
    out += f"--{boundary}--\r\n".encode()
    return out, f"multipart/form-data; boundary={boundary}"


# ------------------------------------------------------------------ assertions
def ok(msg):
    print("PASS: " + msg, flush=True)


def check(cond, msg, expected=None, actual=None):
    if cond:
        ok(msg)
        return
    print("FAIL: " + msg, flush=True)
    if expected is not None or actual is not None:
        print("  expected: " + json.dumps(expected, default=str), flush=True)
        print("  actual:   " + json.dumps(actual, default=str), flush=True)
    sys.exit(1)


def eq(actual, expected, msg):
    check(actual == expected, f"{msg} = {json.dumps(expected, default=str)}", expected, actual)


# ------------------------------------------------------------------ matching
def norm_no(s):
    return re.sub(r"[^A-Z0-9]", "", (s or "").upper())


SUFFIXES = ("private limited", "pvt ltd", "pvt limited", "private ltd", "limited", "ltd", "inc", "llp", "llc")


def norm_party(s):
    s = re.sub(r"[^a-z0-9 ]", " ", (s or "").lower().replace(".", ""))
    s = re.sub(r"\s+", " ", s).strip()
    changed = True
    while changed:
        changed = False
        for suf in SUFFIXES:
            if s.endswith(" " + suf):
                s = s[: -len(suf) - 1].strip()
                changed = True
    return s


def party_eq(a, b):
    return norm_party(a) == norm_party(b)


def find(rows, fid):
    """Row of fixture `fid` among `rows`: normalised invoice no first, party as tie-breaker, filename as fallback."""
    f = FX[fid]
    hits = [r for r in rows if norm_no(r.get("invoiceNo")) == norm_no(f["invoiceNo"])]
    if len(hits) > 1:
        hits = [r for r in hits if party_eq(r.get("party"), f["party"])] or hits
    if not hits:
        hits = [r for r in rows if r.get("filename") == f["file"]]
    return hits[0] if hits else None


def brief(rows):
    return [{k: r.get(k) for k in ("id", "status", "party", "invoiceNo", "invoiceDate", "filename", "skipReason")} for r in rows]


# ------------------------------------------------------------------ ZIP naming rule (mirrors PackZipService exactly)
def zip_party(s):
    """ASCII letters, digits and '-' (spaces -> '-'), <= 40 chars. Mirrors PackZipService.party()."""
    if s is None:
        return ""
    t = "".join(c for c in unicodedata.normalize("NFD", s) if not unicodedata.category(c).startswith("M"))
    t = t.strip("".join(chr(i) for i in range(0x21)))  # Java String.trim(): chars <= U+0020
    t = re.sub(r"[ \t\n\x0b\f\r]+", "-", t)  # Java \s (ASCII whitespace)
    t = re.sub(r"[^A-Za-z0-9-]", "", t)
    t = re.sub(r"-{2,}", "-", t)
    t = re.sub(r"^-|-$", "", t)
    if len(t) > 40:
        t = re.sub(r"-$", "", t[:40])
    return t


def zip_invoice_no(s):
    """Mirrors PackZipService.invoiceNo()."""
    if s is None:
        return ""
    t = s.strip("".join(chr(i) for i in range(0x21))).replace("/", "-").replace("\\", "-")
    return re.sub(r"[^A-Za-z0-9._-]", "", t)


def zip_file_base(it):
    """Mirrors PackZipService.fileBase(): YYYY-MM-DD_<Party>_<InvoiceNo>."""
    d = it.get("invoiceDate")
    date = d if isinstance(d, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}", d) else "undated"
    p = zip_party(it.get("party")) or "unknown"
    n = zip_invoice_no(it.get("invoiceNo")) or "no-number"
    return f"{date}_{p}_{n}"


def zip_names(rows, ext=".pdf"):
    """File names PackZipService gives the INCLUDED rows of one direction, in row order (collisions _2, _3, case-insensitive)."""
    used, out = set(), []
    for it in rows:
        if it.get("status") != "INCLUDED" or it.get("direction") is None:
            continue
        base = zip_file_base(it)
        name, i = base + ext, 2
        while name.lower() in used:
            name, i = f"{base}_{i}{ext}", i + 1
        used.add(name.lower())
        out.append(name)
    return out


def view(period):
    s, v = call("GET", f"/api/gst-pack/{period}")
    check(s == 200 and isinstance(v, dict), f"GET /api/gst-pack/{period} -> {s}", 200, s if s != 200 else v)
    return v


def items(v, key):
    return v.get(key) or []


def usage():
    s, u = call("GET", "/api/llm/usage")
    if s != 200 or not isinstance(u, dict):
        return None, None
    months = u.get("months") or []
    return int(sum(int(m.get("calls") or 0) for m in months)), float(sum(float(m.get("cost_usd") or 0) for m in months))


def sub(a, b, sign=1):
    return {k: a[k] + sign * (b[k] or 0) for k in MONEY}


def tot(t):
    return {k: t.get(k) for k in ("count",) + MONEY}


def money(t):
    return {k: t.get(k) for k in MONEY}


# ------------------------------------------------------------------ xlsx (stdlib)
NS = {"m": "http://schemas.openxmlformats.org/spreadsheetml/2006/main",
      "r": "http://schemas.openxmlformats.org/officeDocument/2006/relationships",
      "pr": "http://schemas.openxmlformats.org/package/2006/relationships"}


def col_index(ref):
    letters = re.match(r"[A-Z]+", ref).group(0)
    n = 0
    for ch in letters:
        n = n * 26 + ord(ch) - 64
    return n - 1


def read_xlsx(data):
    z = zipfile.ZipFile(io.BytesIO(data))
    shared = []
    if "xl/sharedStrings.xml" in z.namelist():
        for si in ET.fromstring(z.read("xl/sharedStrings.xml")).findall("m:si", NS):
            shared.append("".join(t.text or "" for t in si.iter(f"{{{NS['m']}}}t")))
    rels = {r.get("Id"): r.get("Target") for r in ET.fromstring(z.read("xl/_rels/workbook.xml.rels")).findall("pr:Relationship", NS)}
    sheets = {}
    for sh in ET.fromstring(z.read("xl/workbook.xml")).find("m:sheets", NS).findall("m:sheet", NS):
        target = rels[sh.get(f"{{{NS['r']}}}id")]
        path = target.lstrip("/") if target.startswith("/") else "xl/" + target
        rows = []
        for row in ET.fromstring(z.read(path)).find("m:sheetData", NS).findall("m:row", NS):
            cells = {}
            for c in row.findall("m:c", NS):
                t, v = c.get("t"), c.find("m:v", NS)
                if t == "s":
                    val = shared[int(v.text)]
                elif t == "inlineStr":
                    val = "".join(x.text or "" for x in c.iter(f"{{{NS['m']}}}t"))
                elif v is None:
                    val = None
                elif t in ("str", "e"):
                    val = v.text
                elif t == "b":
                    val = v.text == "1"
                else:
                    val = float(v.text)
                cells[col_index(c.get("r"))] = val
            if cells:
                width = max(cells) + 1
                rows.append([cells.get(i) for i in range(width)])
        sheets[sh.get("name")] = rows
    return sheets


def to_paise(v):
    if v is None or v == "":
        return 0
    if isinstance(v, str):
        v = float(v.replace(",", "").replace("₹", "").strip() or 0)
    return int(round(float(v) * 100))


# ------------------------------------------------------------------ the flow
def main():
    # 1. router0 reachable through the backend (cheap model)
    s, p = call("POST", "/api/llm/ping")
    check(s == 200 and p.get("ok") and "OK" in str(p.get("reply", "")).upper(), f"/api/llm/ping OK through router0 (model {p.get('model')})",
          {"ok": True, "reply": "OK"}, p)

    # 2. company profile = Acme (fictional tenant)
    s, co = call("PUT", "/api/company", EXP["company"])
    check(s == 200 and co.get("gstin") == EXP["company"]["gstin"] and co.get("state_code") == "29",
          "Acme company profile saved (GSTIN, state 29)", EXP["company"], co)

    # 3. upload fixtures 1-9 into the month in ONE request
    names = [FX[i]["file"] for i in sorted(FX)]
    raw, ctype = multipart(names)
    s, up = call("POST", f"/api/gst-pack/{PERIOD}/upload", raw=raw, ctype=ctype, timeout=300)
    check(s == 200 and len(up.get("items") or []) == len(names), f"uploaded {len(names)} files in one request (batch {up.get('batchId')})",
          len(names), up)
    upload_by_file = {it.get("filename"): it for it in up["items"]}
    check(set(upload_by_file) == set(names), "upload response lists every file", sorted(names), sorted(upload_by_file))

    # 4. wait for extraction (real Sonnet calls)
    t0, last = time.time(), None
    while True:
        nov, octo = view(PERIOD), view("2026-10")
        busy = len(items(nov, "processing")) + len(items(octo, "processing"))
        state = (len(items(nov, "in")), len(items(nov, "out")), len(items(nov, "skipped")), len(items(nov, "failed")), busy)
        if state != last:
            print(f"  progress {int(time.time() - t0)}s: in={state[0]} out={state[1]} skipped={state[2]} failed={state[3]} processing={busy}", flush=True)
            last = state
        if busy == 0 or time.time() - t0 > 360:
            break
        time.sleep(4)
    check(busy == 0, f"all documents processed in {int(time.time() - t0)}s", 0, brief(items(nov, "processing")))

    # 5. month view assertions
    for v, per in ((nov, PERIOD), (octo, "2026-10")):
        eq(brief(items(v, "failed")), [], f"{per}: no FAILED rows")
    eq(brief(items(nov, "needsDirection")), [], f"{PERIOD}: Needs direction is empty")

    nin, nout = items(nov, "in"), items(nov, "out")
    rows = {}
    for fid in E["novIn"]:
        r = find(nin, fid)
        check(r is not None, f"fixture {fid} ({FX[fid]['party']} {FX[fid]['invoiceNo']}) is in {PERIOD} In", FX[fid]["invoiceNo"], brief(nin))
        rows[fid] = r
    eq(len(nin), len(E["novIn"]), f"{PERIOD} In has exactly the rows of fixtures {E['novIn']}")
    for fid in E["novOut"]:
        r = find(nout, fid)
        check(r is not None, f"fixture {fid} ({FX[fid]['party']} {FX[fid]['invoiceNo']}) is in {PERIOD} Out", FX[fid]["invoiceNo"], brief(nout))
        rows[fid] = r
    eq(len(nout), len(E["novOut"]), f"{PERIOD} Out has exactly the rows of fixtures {E['novOut']}")
    for fid, r in rows.items():
        eq(r.get("status"), "INCLUDED", f"fixture {fid} status")
        eq(r.get("direction"), FX[fid]["direction"], f"fixture {fid} direction")
        check(party_eq(r.get("party"), FX[fid]["party"]), f"fixture {fid} party ~ {FX[fid]['party']!r}", FX[fid]["party"], r.get("party"))
        eq(r.get("invoiceDate"), FX[fid]["invoiceDate"], f"fixture {fid} invoice date")

    # (2)+(3): one row, two sources
    for a, b in E["duplicatePairs"]:
        srcs = rows[a].get("sources") or []
        eq(len(srcs), 2, f"fixture {a} + re-sent copy {b} are ONE row with 2 sources")

    # (8) skipped with a proforma reason
    sk = [r for r in items(nov, "skipped") if r.get("filename") == FX[E["novSkipped"][0]]["file"]] or \
         [r for r in items(nov, "skipped") if norm_no(r.get("invoiceNo")) == norm_no(FX[E["novSkipped"][0]]["invoiceNo"])]
    check(len(sk) == 1, f"fixture {E['novSkipped'][0]} (proforma) listed under Skipped", 1, brief(items(nov, "skipped")))
    reason = sk[0].get("skipReason") or ""
    check(re.search(r"pro\s*-?\s*forma", reason, re.I) is not None, f"skip reason mentions proforma: {reason!r}", "…proforma…", reason)
    proforma_reason = reason

    # (9) filed under October by invoice date, not in November
    o9 = find(items(octo, "in"), 9)
    check(o9 is not None, "fixture 9 (dated 2026-10-28) is in 2026-10 In", FX[9]["invoiceNo"], brief(items(octo, "in")))
    eq(o9.get("periodSource"), "INVOICE_DATE", "fixture 9 period basis")
    check(find(nin + nout, 9) is None and all(norm_no(r.get("invoiceNo")) != norm_no(FX[9]["invoiceNo"]) for r in nin + nout),
          "fixture 9 is not in November", None, brief(nin + nout))
    rows[9] = o9

    # (4) USD SaaS: INR unknown, RCM marked
    r4 = rows[4]
    eq(r4.get("inrKnown"), False, "fixture 4 inrKnown")
    eq(r4.get("rcm"), True, "fixture 4 RCM marked")
    eq((r4.get("currency") or "").upper(), "USD", "fixture 4 currency")
    check(r4.get("foreignAmount") is not None and abs(float(str(r4["foreignAmount"]).replace(",", "")) - float(FX[4]["foreignAmount"])) < 0.005,
          f"fixture 4 foreign amount {FX[4]['foreignAmount']}", FX[4]["foreignAmount"], r4.get("foreignAmount"))
    eq([r4.get(k) for k in MONEY], [None] * len(MONEY), "fixture 4 INR figures are null (INR value needed)")

    # (7) export: INR total = printed value
    eq(rows[7].get("totalPaise"), FX[7]["printedInrTotalPaise"], "fixture 7 INR total = printed 'Total in INR'")

    # per-row paise for INR rows
    for fid, r in rows.items():
        f = FX[fid]
        if not f["inrKnown"]:
            continue
        act = {k: (r.get(k) if k != "cessPaise" else (r.get(k) or 0)) for k in MONEY}
        exp = {k: f[k] for k in MONEY}
        eq(act, exp, f"fixture {fid} paise")

    # totals + GST summary
    eq(tot(nov["totals"]["in"]), E["totals"]["in"], "In totals (fixtures 1, 2, 5; fixture 4 excluded as INR unknown)")
    eq(tot(nov["totals"]["out"]), E["totals"]["out"], "Out totals (fixtures 6, 7)")
    gs = nov.get("gstSummary") or {}
    eq(gs.get("paidPaise"), E["gstSummary"]["paidPaise"], "GST paid")
    eq(gs.get("collectedPaise"), E["gstSummary"]["collectedPaise"], "GST collected")
    eq((gs.get("missingInr") or {}).get("count"), 1, "rows missing an INR value")
    check((gs.get("rcm") or {}).get("count", 0) >= 1, "RCM-marked rows counted", ">=1", gs.get("rcm"))

    # 6. re-upload fixture 1: duplicate, same item, extra MANUAL source, no LLM call
    calls_before, _ = usage()
    check(calls_before is not None, f"LLM usage readable ({calls_before} calls so far)")
    raw, ctype = multipart([FX[1]["file"]])
    s, up2 = call("POST", f"/api/gst-pack/{PERIOD}/upload", raw=raw, ctype=ctype)
    it = (up2.get("items") or [{}])[0] if s == 200 else {}
    eq(it.get("duplicate"), True, "re-upload of fixture 1 flagged duplicate")
    eq(it.get("id"), rows[1]["id"], "re-upload returns the existing item id")
    time.sleep(2)
    nov = view(PERIOD)
    r1 = find(items(nov, "in"), 1)
    srcs = r1.get("sources") or []
    eq([x.get("kind") for x in srcs], ["MANUAL", "MANUAL"], "fixture 1 now has a 2nd MANUAL source")
    calls_after, _ = usage()
    eq(calls_after, calls_before, "no LLM call for the identical re-upload (usage count unchanged)")
    eq(len(items(nov, "in")), len(E["novIn"]), "re-upload added no row")

    # 7. flip fixture 5 to OUT: exactly its amounts move
    fid5 = E["flipToOut"]
    r5 = find(items(nov, "in"), fid5)
    in0, out0 = nov["totals"]["in"], nov["totals"]["out"]
    s, res = call("POST", f"/api/gst-pack/items/{r5['id']}/direction", {"direction": "OUT"})
    check(s == 200, f"flip fixture {fid5} to OUT -> {s}", 200, res)
    nov = view(PERIOD)
    r5b = find(items(nov, "out"), fid5)
    check(r5b is not None and find(items(nov, "in"), fid5) is None, f"fixture {fid5} now in Out", "in out", brief(items(nov, "out")))
    eq(r5b.get("directionSource"), "USER", f"fixture {fid5} direction basis")
    eq(money(nov["totals"]["out"]), sub(money(out0), r5b), f"Out totals grew by exactly fixture {fid5}'s amounts")
    eq(money(nov["totals"]["in"]), sub(money(in0), r5b, -1), f"In totals shrank by exactly fixture {fid5}'s amounts")
    eq(tot(nov["totals"]["in"]), E["totalsAfterFlip"]["in"], "In totals after flip")
    eq(tot(nov["totals"]["out"]), E["totalsAfterFlip"]["out"], "Out totals after flip")

    # 8. exclude / restore fixture 1
    in1 = nov["totals"]["in"]
    r1 = find(items(nov, "in"), 1)
    s, res = call("POST", f"/api/gst-pack/items/{r1['id']}/exclude", {"reason": "Gate check: personal purchase"})
    check(s == 200, f"exclude fixture 1 -> {s}", 200, res)
    nov = view(PERIOD)
    r1x = find(items(nov, "in"), 1)
    check(r1x is not None, "excluded fixture 1 is still listed under In", "listed", brief(items(nov, "in")))
    eq(r1x.get("status"), "EXCLUDED", "fixture 1 status after exclude")
    eq(r1x.get("excludeReason"), "Gate check: personal purchase", "fixture 1 exclude reason")
    eq(money(nov["totals"]["in"]), sub(money(in1), r1x, -1), "In totals dropped by exactly fixture 1's amounts")
    eq(nov["totals"]["in"].get("count"), in1.get("count") - 1, "In count dropped by 1")
    s, res = call("POST", f"/api/gst-pack/items/{r1['id']}/restore")
    check(s == 200, f"restore fixture 1 -> {s}", 200, res)
    nov = view(PERIOD)
    eq(find(items(nov, "in"), 1).get("status"), "INCLUDED", "fixture 1 status after restore")
    eq(tot(nov["totals"]["in"]), tot(in1), "In totals back after restore")

    # 9. ZIP
    s, data = http("GET", f"/api/gst-pack/{PERIOD}/zip", timeout=120)
    check(s == 200 and data[:2] == b"PK", f"GET /api/gst-pack/{PERIOD}/zip -> {s}, {len(data)} bytes", 200, s)
    z = zipfile.ZipFile(io.BytesIO(data))
    names_in_zip = [n for n in z.namelist() if not n.endswith("/")]
    zin = sorted(n[3:] for n in names_in_zip if n.startswith("In/"))
    zout = sorted(n[4:] for n in names_in_zip if n.startswith("Out/"))
    # exact: the spec naming rule applied to the API's INCLUDED rows (party text comes from the model, so case varies per run)
    eq(zin, sorted(zip_names(items(nov, "in"))), "ZIP In/ file names = naming rule applied to the view's INCLUDED In rows")
    eq(zout, sorted(zip_names(items(nov, "out"))), "ZIP Out/ file names = naming rule applied to the view's INCLUDED Out rows")
    # loose: the right fixtures are in the right folder (case-insensitive against expected.json)
    eq([n.lower() for n in zin], sorted(n.lower() for n in E["zipAfterFlip"]["In"]), "ZIP In/ file names (fixtures 1, 2, 4), case-insensitive")
    eq([n.lower() for n in zout], sorted(n.lower() for n in E["zipAfterFlip"]["Out"]), "ZIP Out/ file names (fixtures 6, 7, 5), case-insensitive")
    for n in names_in_zip:
        if n.startswith(("In/", "Out/")):
            check(z.read(n)[:5] == b"%PDF-", f"{n} is a PDF")
    check("summary.xlsx" in z.namelist(), "ZIP has summary.xlsx", "summary.xlsx", z.namelist())
    check("README.txt" in z.namelist() and "DRAFT" in z.read("README.txt").decode("utf-8", "replace"), "README.txt contains DRAFT")

    sheets = read_xlsx(z.read("summary.xlsx"))
    check({"In", "Out", "Summary"} <= set(sheets), "summary.xlsx has sheets In, Out, Summary", ["In", "Out", "Summary"], list(sheets))
    cols = {"taxablePaise": "Taxable", "cgstPaise": "CGST", "sgstPaise": "SGST", "igstPaise": "IGST", "cessPaise": "Cess", "totalPaise": "Total (INR)"}
    for sheet, key in (("In", "in"), ("Out", "out")):
        rws = sheets[sheet]
        header = [str(h).strip() if h is not None else "" for h in rws[0]]
        check(header[:2] == ["Date", "Party"] and all(c in header for c in cols.values()), f"{sheet} sheet header", list(cols.values()), header)
        total_rows = [r for r in rws[1:] if r and str(r[0] or "").strip() == "Total"]
        check(len(total_rows) == 1 and rws[-1] is total_rows[0], f"{sheet} sheet ends with one Total row", 1, len(total_rows))
        data_rows = [r for r in rws[1:-1] if any(c not in (None, "") for c in r)]
        included = [r for r in items(nov, key) if r.get("status") == "INCLUDED"]
        eq(len(data_rows), len(included), f"{sheet} sheet data rows = INCLUDED {key} rows of the view")
        trow = total_rows[0]
        got = {k: to_paise(trow[header.index(c)] if header.index(c) < len(trow) else None) for k, c in cols.items()}
        eq(got, money(nov["totals"][key]), f"{sheet} sheet Total row = view totals")


def spend():
    n, cost = usage()
    if n is not None:
        print(f"LLM spend this gate: ${cost:.4f} ({n} calls)", flush=True)


if __name__ == "__main__":
    try:
        main()
    finally:
        spend()
