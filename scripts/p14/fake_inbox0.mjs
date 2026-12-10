// FAKE inbox0 MCP server for the account0 P14 gate (inbox0's own P13 MCP server is built concurrently; the real
// cross-repo run is scripts/e2e-local.sh). Implements the inbox0 contract account0 calls
// (inbox0 spec/capabilities/mcp-server.md + invoice-finder.md) over the shared fake-Gmail fixture format
// (inbox0 FakeGmailAdapter: <dir>/<mailbox>/<message_id>.json + attachment files relative to the mailbox dir).
//
// Usage: node scripts/p14/fake_inbox0.mjs <port>
// Env:
//   FAKE_INBOX0_GMAIL_DIR        fixture root (default: <repo>/fixtures/gst-pack/gmail)
//   FAKE_INBOX0_ZER0_ISSUER      Zer0 issuer (discovery + JWKS are fetched from it)   [required]
//   FAKE_INBOX0_TOKEN_ACCOUNT0   bearer that identifies the caller "account0"
//   FAKE_INBOX0_TOKEN_ZER0       bearer that identifies the caller "zer0"
//   FAKE_INBOX0_TENANTS          comma list of allowed tenants (empty = any)
//   FAKE_INBOX0_USERS            comma list tenant:sub of people who "connected" every fixture mailbox (default acme:u_gate)
//   FAKE_INBOX0_PAGE_SIZE        candidates per find_invoices page (default 100)
//   FAKE_INBOX0_PUBLIC_URL       dashboard url in results (default http://127.0.0.1:<port>)
// GET /_fake/stats -> {document_fetches, find_calls, refusals, tool_calls}; POST /_fake/reset zeroes them.
// POST /_fake/hosted {mailbox, message_id, on} -> from now on body:true for that email returns the vendor's own PDF
// (<mailbox>/hosted/<id>.pdf) as source "hosted_link", link_host "pay.stripe.com" (inbox0 following the email's link to
// an allowlisted invoice host); until then it is the rendering (source "body_render"). Attachments: source "attachment".
//
// Candidate rule (deterministic stand-in for inbox0's tiers): a message is a candidate when it has a qualifying
// attachment (PDF/image <= 15 MB) AND an invoice keyword in an attachment filename, the subject, the sender or the
// snippet (tier "rule"); or, with no qualifying attachment, when the subject has an invoice keyword and the message has
// html/text (body_candidate, served from <mailbox>/body-renderings/<id>.pdf — the real inbox0 renders the html itself).
// So the newsletter with a brochure PDF (no keyword anywhere) is NOT a candidate here, as the real inbox0's rule/LLM
// tiers are expected to reject it too.
import http from "node:http";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const PORT = Number(process.argv[2] || process.env.FAKE_INBOX0_PORT || 8097);
const DIR = process.env.FAKE_INBOX0_GMAIL_DIR || path.resolve(HERE, "../../fixtures/gst-pack/gmail");
const ISSUER = (process.env.FAKE_INBOX0_ZER0_ISSUER || "").replace(/\/+$/, "");
const PUBLIC_URL = process.env.FAKE_INBOX0_PUBLIC_URL || `http://127.0.0.1:${PORT}`;
const PAGE_SIZE = Math.max(1, Number(process.env.FAKE_INBOX0_PAGE_SIZE || 100));
const TENANTS = (process.env.FAKE_INBOX0_TENANTS || "").split(",").map((s) => s.trim()).filter(Boolean);
const USERS = new Set((process.env.FAKE_INBOX0_USERS || "acme:u_gate").split(",").map((s) => s.trim()).filter(Boolean));
const CALLERS = [
  ["account0", process.env.FAKE_INBOX0_TOKEN_ACCOUNT0 || ""],
  ["zer0", process.env.FAKE_INBOX0_TOKEN_ZER0 || ""],
].filter(([, t]) => t.length > 0);
const SCOPE = "inbox0:invoices.read";
const SKEW = 60;
const PROTOCOLS = ["2025-06-18", "2025-03-26"];
const QUALIFYING = new Set(["application/pdf", "image/png", "image/jpeg", "image/webp", "image/heic", "image/tiff"]);
const MAX_BYTES = 15 * 1024 * 1024;
const KEYWORDS = /\b(invoice|receipt|bill|tax invoice|payment received|proforma)\b/i;
const ROLE_ORDER = { viewer: 1, editor: 2, admin: 3 };

const stats = { document_fetches: 0, find_calls: 0, refusals: 0, tool_calls: 0 };
const finds = new Map(); // find_id -> {person, at, candidates:[...]}
const hosted = new Set(); // "<mailbox>/<message_id>" whose body:true answers with the vendor PDF (POST /_fake/hosted)
const HOSTED_HOST = "pay.stripe.com";

const log = (o) => console.log(JSON.stringify({ at: new Date().toISOString(), ...o }));

// ------------------------------------------------------------------ Zer0 identity (RS256 via discovery/JWKS)
let jwks = { keys: new Map(), at: 0, lastRefetch: 0 };

async function fetchJson(url) {
  const r = await fetch(url, { signal: AbortSignal.timeout(5000) });
  if (!r.ok) throw new Error(`${url} -> ${r.status}`);
  return r.json();
}

async function loadJwks() {
  const disc = await fetchJson(`${ISSUER}/.well-known/openid-configuration`);
  const set = await fetchJson(disc.jwks_uri);
  const keys = new Map();
  for (const k of set.keys || []) {
    if (k.kty === "RSA" && k.kid) keys.set(k.kid, crypto.createPublicKey({ key: k, format: "jwk" }));
  }
  jwks = { keys, at: Date.now(), lastRefetch: Date.now() };
}

async function keyFor(kid) {
  if (!jwks.at || Date.now() - jwks.at > 3600_000) await loadJwks();
  if (!jwks.keys.has(kid) && Date.now() - jwks.lastRefetch > 10_000) await loadJwks();
  return jwks.keys.get(kid);
}

class Refusal extends Error {}

function b64json(part) {
  return JSON.parse(Buffer.from(part, "base64url").toString("utf8"));
}

/** Verifies an X-Zer0-Identity per contract A + v1.1 C.3; returns its claims or throws Refusal(plain reason). */
async function verifyIdentity(token, caller) {
  if (!token) throw new Refusal("X-Zer0-Identity is required");
  if (!ISSUER) throw new Refusal("inbox0 cannot verify Zer0 identity right now");
  const parts = token.split(".");
  if (parts.length !== 3) throw new Refusal("Invalid Zer0 identity");
  let header, claims;
  try { header = b64json(parts[0]); claims = b64json(parts[1]); } catch { throw new Refusal("Invalid Zer0 identity"); }
  if (header.alg !== "RS256") throw new Refusal("Invalid Zer0 identity (alg)");
  let key;
  try { key = await keyFor(header.kid); } catch { throw new Refusal("inbox0 cannot verify Zer0 identity right now"); }
  if (!key) throw new Refusal("Invalid Zer0 identity (unknown key)");
  const ok = crypto.verify("RSA-SHA256", Buffer.from(`${parts[0]}.${parts[1]}`), key, Buffer.from(parts[2], "base64url"));
  if (!ok) throw new Refusal("Invalid Zer0 identity (signature)");
  const now = Math.floor(Date.now() / 1000);
  if (claims.iss !== ISSUER) throw new Refusal("Invalid Zer0 identity (issuer)");
  const aud = Array.isArray(claims.aud) ? claims.aud : [claims.aud];
  if (!aud.includes("inbox0")) throw new Refusal("Invalid Zer0 identity (audience)");
  if (typeof claims.exp !== "number" || claims.exp + SKEW < now) throw new Refusal("Zer0 identity expired");
  if (typeof claims.iat !== "number" || claims.iat - SKEW > now || claims.exp - claims.iat > 300) throw new Refusal("Invalid Zer0 identity (lifetime)");
  if (claims.typ !== "zer0-identity") throw new Refusal("Invalid Zer0 identity (typ)");
  if (TENANTS.length && !TENANTS.includes(claims.tenant)) throw new Refusal(`inbox0 does not serve tenant ${claims.tenant}`);
  if (claims.linked === false) throw new Refusal("Link your Slack account to Zer0 first");
  const best = Math.max(0, ...(claims.roles || []).map((r) => ROLE_ORDER[r] || 0));
  if (best < ROLE_ORDER.viewer) throw new Refusal(`You don't have access to inbox0 in ${claims.tenant}. Ask a Zer0 admin.`);
  if (claims.act) {
    if (!claims.act.sub || claims.act.sub !== caller) throw new Refusal(`Delegated identity is for ${claims.act.sub}, not the calling service`);
    const scopes = String(claims.scope || "").split(/\s+/);
    if (!scopes.includes(SCOPE)) throw new Refusal(`Scope ${SCOPE} is required`);
  } else if (caller !== "zer0") {
    throw new Refusal("Only Zer0 may call without a delegated identity");
  }
  return claims;
}

// ------------------------------------------------------------------ fake Gmail
function mailboxesOnDisk() {
  return fs.readdirSync(DIR, { withFileTypes: true })
    .filter((d) => d.isDirectory() && d.name.includes("@"))
    .map((d) => d.name).sort();
}

function loadMessage(mailbox, id) {
  if (!/^[A-Za-z0-9._-]{1,128}$/.test(id)) return null;
  const p = path.join(DIR, mailbox, `${id}.json`);
  if (!fs.existsSync(p)) return null;
  return JSON.parse(fs.readFileSync(p, "utf8"));
}

function attPath(mailbox, rel) {
  const base = path.resolve(DIR, mailbox);
  const p = path.resolve(base, String(rel || ""));
  if (!rel || !p.startsWith(base + path.sep)) throw new Error("attachment file must live inside the mailbox directory");
  return p;
}

/** Epoch ms of local midnight of y-m-d in an IANA zone. */
function zonedMidnight(y, m, d, tz) {
  const guess = Date.UTC(y, m - 1, d);
  const fmt = new Intl.DateTimeFormat("en-US", { timeZone: tz, hourCycle: "h23", year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit" });
  const parts = Object.fromEntries(fmt.formatToParts(new Date(guess)).map((p) => [p.type, p.value]));
  const asUtc = Date.UTC(+parts.year, +parts.month - 1, +parts.day, +parts.hour, +parts.minute, +parts.second);
  return guess - (asUtc - guess);
}

const ymd = (dt) => dt.toISOString().slice(0, 10);

function personKey(c) { return `${c.tenant}:${c.sub}`; }

function personMailboxes(claims) {
  return USERS.has(personKey(claims)) ? mailboxesOnDisk() : [];
}

function emailLink(mailbox, threadId) {
  return `https://mail.google.com/mail/u/?authuser=${mailbox}#all/${threadId}`;
}

function scanMailbox(mailbox, fromMs, toMs) {
  const dir = path.join(DIR, mailbox);
  const ids = fs.readdirSync(dir).filter((f) => f.endsWith(".json")).map((f) => f.slice(0, -5)).sort();
  let scanned = 0;
  const out = [];
  for (const id of ids) {
    const m = loadMessage(mailbox, id);
    const t = Date.parse(m.date);
    if (!(t >= fromMs && t < toMs)) continue;
    scanned++;
    const atts = (m.attachments || []).map((a) => {
      let size = 0;
      try { size = fs.statSync(attPath(mailbox, a.file)).size; } catch { /* size 0 */ }
      return { attachment_id: String(a.part_id), filename: a.filename, mime: String(a.mime || "").toLowerCase(), size };
    });
    const qualifying = atts.filter((a) => QUALIFYING.has(a.mime) && a.size > 0 && a.size <= MAX_BYTES);
    const fromAddr = (String(m.from).match(/<([^>]+)>/) || [null, m.from])[1].trim().toLowerCase();
    const sent = (m.labels || []).includes("SENT") || fromAddr === mailbox.toLowerCase();
    const keyword = KEYWORDS.test(m.subject || "") || KEYWORDS.test(m.from || "") || KEYWORDS.test(m.snippet || "")
      || qualifying.some((a) => KEYWORDS.test(a.filename || ""));
    let cand = null;
    if (qualifying.length && keyword) {
      cand = { attachments: qualifying, body_candidate: false, tier: "rule" };
    } else if (!qualifying.length && KEYWORDS.test(m.subject || "") && (m.html || m.text)) {
      cand = { attachments: [], body_candidate: true, tier: "rule" };
    }
    if (!cand) continue;
    out.push({
      mailbox, message_id: id, thread_id: m.thread_id || id, date: m.date, from: m.from, to: m.to, subject: m.subject,
      direction_hint: sent ? "sent" : "received", tier: cand.tier, attachments: cand.attachments,
      body_candidate: cand.body_candidate, email_link: emailLink(mailbox, m.thread_id || id),
    });
  }
  return { scanned, candidates: out };
}

// ------------------------------------------------------------------ tools
const TOOLS = [
  {
    name: "list_mailboxes",
    description: "The person's connected Gmail mailboxes in inbox0.",
    inputSchema: { type: "object", properties: {}, additionalProperties: false },
    annotations: { readOnlyHint: true },
  },
  {
    name: "find_invoices",
    description: "Find invoice emails (received and sent) of a month in all connected mailboxes. Metadata only.",
    inputSchema: {
      type: "object",
      properties: {
        from: { type: "string" },
        to: { type: "string" },
        limit: { type: "integer", minimum: 1, maximum: 50 },
        month: { type: "string", pattern: "^\\d{4}-\\d{2}$" },
        days_before: { type: "integer", minimum: 0, maximum: 31 },
        days_after: { type: "integer", minimum: 0, maximum: 31 },
        timezone: { type: "string" },
        mailboxes: { type: "array", items: { type: "string" } },
        page_token: { type: "string" },
      },
    },
    annotations: { readOnlyHint: true },
  },
  {
    name: "get_invoice_document",
    description: "One invoice document (attachment, or a PDF rendering of the email body) of a find_invoices candidate. account0 only.",
    inputSchema: {
      type: "object",
      properties: { mailbox: { type: "string" }, message_id: { type: "string" }, attachment_id: { type: "string" }, body: { type: "boolean" } },
      required: ["mailbox", "message_id"],
    },
    annotations: { readOnlyHint: true },
  },
];

function result(obj) {
  return { content: [{ type: "text", text: JSON.stringify(obj) }], structuredContent: obj };
}

function refusal(text) {
  stats.refusals++;
  return { content: [{ type: "text", text }], isError: true };
}

function listMailboxes(claims) {
  const mbs = personMailboxes(claims).map((address) => ({
    address, purpose: "invoices", status: "connected", connected_at: "2026-11-01T00:00:00Z", last_used_at: null,
  }));
  const out = { mailboxes: mbs, url: `${PUBLIC_URL}/` };
  if (!mbs.length) out.message = `Sign in to inbox0 at ${PUBLIC_URL} and connect your mailboxes`;
  return result(out);
}

function intArg(v, def, name) {
  if (v === undefined || v === null) return def;
  if (!Number.isInteger(v) || v < 0 || v > 31) throw new Refusal(`${name} must be an integer 0-31`);
  return v;
}

function page(find, offset) {
  const slice = find.candidates.slice(offset, offset + PAGE_SIZE);
  const next = offset + PAGE_SIZE < find.candidates.length ? `${find.id}:${offset + PAGE_SIZE}` : null;
  return result({
    find_id: find.id, month: find.month, window: find.window, mailboxes: find.mailboxes, candidates: slice,
    next_page_token: next, url: `${PUBLIC_URL}/invoices?find=${find.id}`,
  });
}

function findInvoices(claims, args) {
  if (args.page_token) {
    const [id, off] = String(args.page_token).split(":");
    const f = finds.get(id);
    if (!f || f.person !== personKey(claims)) throw new Refusal("Unknown or expired page_token");
    return page(f, Number(off) || 0);
  }
  let month, start, endExcl;
  if (args.from !== undefined || args.to !== undefined) {
    // agent standard: from/to (ISO dates, to exclusive), like the real inbox0
    const f = String(args.from || "").match(/^(\d{4})-(\d{2})-(\d{2})$/);
    const t = String(args.to || "").match(/^(\d{4})-(\d{2})-(\d{2})$/);
    if (!f || !t) throw new Refusal("from and to must be YYYY-MM-DD");
    start = new Date(Date.UTC(+f[1], +f[2] - 1, +f[3]));
    endExcl = new Date(Date.UTC(+t[1], +t[2] - 1, +t[3]));
    if (endExcl <= start) throw new Refusal("to must be after from (to is exclusive)");
    month = new Date((start.getTime() + endExcl.getTime()) / 2).toISOString().slice(0, 7);
  } else {
    month = String(args.month || "");
    const mm = month.match(/^(\d{4})-(\d{2})$/);
    if (!mm || +mm[2] < 1 || +mm[2] > 12) throw new Refusal("month must be YYYY-MM");
    const before = intArg(args.days_before, 5, "days_before");
    const after = intArg(args.days_after, 15, "days_after");
    const y = +mm[1], m = +mm[2];
    start = new Date(Date.UTC(y, m - 1, 1 - before));
    endExcl = new Date(Date.UTC(y, m, 1 + after)); // month end + days_after + 1 day
  }
  const tz = args.timezone || "Asia/Kolkata";
  try { new Intl.DateTimeFormat("en-US", { timeZone: tz }); } catch { throw new Refusal(`Unknown timezone ${tz}`); }
  const fromMs = zonedMidnight(start.getUTCFullYear(), start.getUTCMonth() + 1, start.getUTCDate(), tz);
  const toMs = zonedMidnight(endExcl.getUTCFullYear(), endExcl.getUTCMonth() + 1, endExcl.getUTCDate(), tz);
  const lastIncl = new Date(endExcl.getTime() - 86400_000);
  const own = personMailboxes(claims);
  const wanted = Array.isArray(args.mailboxes) && args.mailboxes.length ? args.mailboxes.map(String) : own;
  const mailboxes = [];
  let candidates = [];
  for (const address of wanted) {
    if (!own.includes(address)) {
      mailboxes.push({ address, searched: false, messages_scanned: 0, candidates: 0, error: "not_connected" });
      continue;
    }
    const r = scanMailbox(address, fromMs, toMs);
    mailboxes.push({ address, searched: true, messages_scanned: r.scanned, candidates: r.candidates.length, error: null });
    candidates = candidates.concat(r.candidates);
  }
  stats.find_calls++;
  const find = {
    id: crypto.randomUUID(), person: personKey(claims), at: Date.now(), month,
    window: { from: ymd(start), to: ymd(lastIncl), timezone: tz }, mailboxes, candidates,
  };
  finds.set(find.id, find);
  const out = page(find, 0);
  if (!own.length) {
    out.structuredContent.message = `Sign in to inbox0 at ${PUBLIC_URL} and connect your mailboxes`;
    out.content[0].text = JSON.stringify(out.structuredContent);
  }
  return out;
}

function getInvoiceDocument(claims, args) {
  if (!claims.act) throw new Refusal("Only account0 can fetch invoice documents");
  const mailbox = String(args.mailbox || ""), id = String(args.message_id || "");
  const hasAtt = args.attachment_id !== undefined && args.attachment_id !== null && args.attachment_id !== "";
  const body = args.body === true;
  if (hasAtt === body) throw new Refusal("Give exactly one of attachment_id or body: true");
  const part = body ? "body" : String(args.attachment_id);
  const since = Date.now() - 24 * 3600_000;
  let known = false;
  for (const f of finds.values()) {
    if (f.person !== personKey(claims) || f.at < since) continue;
    if (f.candidates.some((c) => c.mailbox === mailbox && c.message_id === id
      && (body ? c.body_candidate : c.attachments.some((a) => a.attachment_id === part)))) { known = true; break; }
  }
  if (!known) throw new Refusal("That email part is not an invoice candidate of a recent find_invoices for you");
  const m = loadMessage(mailbox, id);
  if (!m) throw new Refusal("Message not found");
  let data, filename, mime, source = "attachment", linkHost = null;
  const hostedPath = path.join(DIR, mailbox, "hosted", `${id}.pdf`);
  if (body && hosted.has(`${mailbox}/${id}`) && fs.existsSync(hostedPath)) {
    data = fs.readFileSync(hostedPath); filename = `Invoice-${id}.pdf`; mime = "application/pdf";
    source = "hosted_link"; linkHost = HOSTED_HOST;
  } else if (body) {
    const p = path.join(DIR, mailbox, "body-renderings", `${id}.pdf`);
    if (!fs.existsSync(p)) throw new Refusal("inbox0 could not render this email to PDF");
    data = fs.readFileSync(p); filename = `email-${id}.pdf`; mime = "application/pdf"; source = "body_render";
  } else {
    const a = (m.attachments || []).find((x) => String(x.part_id) === part);
    if (!a) throw new Refusal("Attachment not found");
    data = fs.readFileSync(attPath(mailbox, a.file)); filename = a.filename; mime = String(a.mime).toLowerCase();
  }
  stats.document_fetches++;
  return result({
    filename, mime, size: data.length, sha256: crypto.createHash("sha256").update(data).digest("hex"),
    data_base64: data.toString("base64"), rendered_from_body: source === "body_render", source, link_host: linkHost,
  });
}

// ------------------------------------------------------------------ transport
function send(res, status, obj, extra = {}) {
  const body = obj === null ? "" : JSON.stringify(obj);
  res.writeHead(status, { "content-type": "application/json", ...extra });
  res.end(body);
}

function callerFor(req) {
  const h = String(req.headers.authorization || "");
  const m = h.match(/^Bearer\s+(.+)$/i);
  if (!m) return null;
  const got = crypto.createHash("sha256").update(m[1]).digest();
  let found = null;
  for (const [name, tok] of CALLERS) {
    if (crypto.timingSafeEqual(got, crypto.createHash("sha256").update(tok).digest())) found = name;
  }
  return found;
}

async function handleRpc(req, msg) {
  const caller = callerFor(req);
  const id = msg.id ?? null;
  if (!caller) return { status: 401, body: { jsonrpc: "2.0", id, error: { code: -32001, message: "Unauthorized" } } };
  const reply = (r) => ({ status: 200, body: { jsonrpc: "2.0", id, result: r } });
  switch (msg.method) {
    case "initialize": {
      const v = PROTOCOLS.includes(msg.params?.protocolVersion) ? msg.params.protocolVersion : PROTOCOLS[0];
      return reply({ protocolVersion: v, capabilities: { tools: { listChanged: false } }, serverInfo: { name: "inbox0 (fake, account0 P14 gate)", version: "0.0.1" } });
    }
    case "notifications/initialized":
      return { status: 202, body: null };
    case "ping":
      return reply({});
    case "tools/list":
      return reply({ tools: TOOLS });
    case "tools/call": {
      const name = msg.params?.name;
      const args = msg.params?.arguments || {};
      stats.tool_calls++;
      const t0 = Date.now();
      let claims = null;
      try {
        if (!TOOLS.some((t) => t.name === name)) throw new Refusal(`Unknown tool ${name}`);
        claims = await verifyIdentity(String(req.headers["x-zer0-identity"] || ""), caller);
        let r;
        if (name === "list_mailboxes") r = listMailboxes(claims);
        else if (name === "find_invoices") r = findInvoices(claims, args);
        else r = getInvoiceDocument(claims, args);
        log({ tool: name, caller, sub: claims.sub, tenant: claims.tenant, act: claims.act?.sub ?? null, decision: "allow", ms: Date.now() - t0,
          ...(name === "get_invoice_document" ? { size: r.structuredContent.size, sha256: r.structuredContent.sha256 } : {}) });
        return reply(r);
      } catch (e) {
        if (!(e instanceof Refusal)) {
          log({ tool: name, caller, decision: "error", error: String(e?.message || e) });
          return reply(refusal("inbox0 failed: " + String(e?.message || e)));
        }
        log({ tool: name, caller, sub: claims?.sub ?? null, tenant: claims?.tenant ?? null, decision: "refuse", reason: e.message });
        return reply(refusal(e.message));
      }
    }
    default:
      if (id === null) return { status: 202, body: null };
      return { status: 200, body: { jsonrpc: "2.0", id, error: { code: -32601, message: `Method not found: ${msg.method}` } } };
  }
}

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url, "http://x");
    if (url.pathname === "/_fake/stats" && req.method === "GET") return send(res, 200, { ...stats });
    if (url.pathname === "/_fake/reset" && req.method === "POST") {
      Object.keys(stats).forEach((k) => { stats[k] = 0; });
      return send(res, 200, { ok: true });
    }
    if (url.pathname === "/_fake/hosted" && req.method === "POST") {
      const chunks = [];
      for await (const c of req) chunks.push(c);
      let b = {};
      try { b = JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}"); } catch { return send(res, 400, { error: "json" }); }
      const key = `${b.mailbox}/${b.message_id}`;
      if (b.on === false) hosted.delete(key); else hosted.add(key);
      return send(res, 200, { ok: true, hosted: [...hosted] });
    }
    if (url.pathname === "/health") return send(res, 200, { status: "ok", fake: true });
    if (url.pathname !== "/mcp") return send(res, 404, { error: "not found" });
    if (req.method !== "POST") return send(res, 405, { error: "method not allowed" }, { allow: "POST" });
    const chunks = [];
    for await (const c of req) chunks.push(c);
    let msg;
    try { msg = JSON.parse(Buffer.concat(chunks).toString("utf8")); } catch {
      return send(res, 400, { jsonrpc: "2.0", id: null, error: { code: -32700, message: "Parse error" } });
    }
    if (Array.isArray(msg)) return send(res, 400, { jsonrpc: "2.0", id: null, error: { code: -32600, message: "Batches are not supported" } });
    const r = await handleRpc(req, msg);
    if (r.body === null) { res.writeHead(r.status); return res.end(); }
    return send(res, r.status, r.body);
  } catch (e) {
    send(res, 500, { jsonrpc: "2.0", id: null, error: { code: -32603, message: String(e?.message || e) } });
  }
});

server.listen(PORT, "127.0.0.1", () => {
  log({ event: "listening", port: PORT, dir: DIR, issuer: ISSUER || null, callers: CALLERS.map(([n]) => n), page_size: PAGE_SIZE });
});
