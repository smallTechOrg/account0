// GST month pack (C16): types, URL builders and pure helpers. No React/JSX here — imported by node:test.
import type { CollectionRun } from "./collect.ts";

export type Direction = "IN" | "OUT";
export type DirectionSource = "GSTIN" | "NAME" | "AI" | "MAILBOX" | "USER";
export type ItemStatus = "PROCESSING" | "INCLUDED" | "EXCLUDED" | "SKIPPED" | "FAILED";
export type PeriodSource = "INVOICE_DATE" | "EMAIL_DATE" | "UPLOAD_MONTH";

export type PackSource = {
  kind: "MANUAL" | "GMAIL";
  mailbox: string | null;
  emailLink: string | null;
  emailDate: string | null;
  subject: string | null;
  uploadedBy: string | null;
  collectedAt: string | null;
  /** Gmail only: where inbox0 got the document (null for manual uploads and older rows). */
  fetchSource?: "attachment" | "hosted_link" | "body_render" | null;
  /** Host of the vendor link when fetchSource is hosted_link, e.g. pay.stripe.com. */
  linkHost?: string | null;
};

export type PackFlag = { field: string | null; code: string; severity?: string | null; message: string | null };

export type PackItem = {
  id: number;
  direction: Direction | null;
  directionSource: DirectionSource | null;
  status: ItemStatus;
  party: string | null;
  gstin: string | null;
  invoiceNo: string | null;
  invoiceDate: string | null;
  docType: string | null;
  currency: string | null;
  foreignAmount: string | null;
  fxRate: string | null;
  inrKnown: boolean;
  taxablePaise: number | null;
  cgstPaise: number | null;
  sgstPaise: number | null;
  igstPaise: number | null;
  cessPaise: number | null;
  totalPaise: number | null;
  rcm: boolean;
  periodSource: PeriodSource | null;
  excludeReason: string | null;
  skipReason: string | null;
  invoiceId: number | null;
  invoiceStatus: string | null;
  documentId: number | null;
  filename: string | null;
  collectedAt: string | null;
  sources: PackSource[];
  flags: PackFlag[];
};

export type Totals = {
  count: number;
  taxablePaise: number;
  cgstPaise: number;
  sgstPaise: number;
  igstPaise: number;
  cessPaise: number;
  totalPaise: number;
};

export type Stub = { stub: boolean; label: string; comingIn: string };

export type PackView = {
  period: string;
  company: { legalName: string | null; gstin: string | null } | null;
  profileSet: boolean;
  in: PackItem[];
  out: PackItem[];
  needsDirection: PackItem[];
  skipped: PackItem[];
  processing: PackItem[];
  failed: PackItem[];
  totals: { in: Totals; out: Totals };
  gstSummary: {
    paidPaise: number;
    collectedPaise: number;
    differencePaise: number;
    rcm: { count: number; inrValuePaise: number };
    missingInr: { count: number };
    needsDirection: { count: number };
  };
  latestCollection: CollectionRun | null;
  /** Gap hints (P16), dismissed ones already removed by the server. */
  hints: Hint[];
  /** How many hints for this month were dismissed (P16). */
  hintsDismissed?: number;
  /** P12–P15: labelled stubs; from P16 the server sends plain `false` for each. */
  stubs?: Partial<Record<"collect" | "share" | "hints", Stub | boolean>>;
};

export type MonthCount = { period: string; in: number; out: number; needsDirection: number; skipped: number; processing: number };

export type UploadResult = { batchId: number; items: { id: number; documentId: number; filename: string; status: string; duplicate?: boolean }[] };

// ---- periods ----------------------------------------------------------------

const PERIOD_RE = /^(\d{4})-(0[1-9]|1[0-2])$/;
export const isPeriod = (s: string | null | undefined): s is string => !!s && PERIOD_RE.test(s);

/** Current month "YYYY-MM" in Asia/Kolkata. */
export function currentPeriod(now: Date = new Date()): string {
  const parts = new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Kolkata", year: "numeric", month: "2-digit" }).formatToParts(now);
  const y = parts.find((p) => p.type === "year")!.value;
  const m = parts.find((p) => p.type === "month")!.value;
  return `${y}-${m}`;
}

/** The period from the URL if valid, else the current Asia/Kolkata month. */
export function resolvePeriod(fromUrl: string | null | undefined, now: Date = new Date()): string {
  return isPeriod(fromUrl) ? fromUrl : currentPeriod(now);
}

export function shiftPeriod(period: string, delta: number): string {
  const m = PERIOD_RE.exec(period);
  if (!m) throw new Error(`Bad period ${period}`);
  const idx = Number(m[1]) * 12 + (Number(m[2]) - 1) + delta;
  const y = Math.floor(idx / 12);
  const mo = (idx % 12) + 1;
  return `${y}-${String(mo).padStart(2, "0")}`;
}

const MONTHS = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];
/** "2026-11" -> "November 2026". */
export function periodLabel(period: string): string {
  const m = PERIOD_RE.exec(period);
  return m ? `${MONTHS[Number(m[2]) - 1]} ${m[1]}` : period;
}
/** "2026-11" -> "Nov 2026". */
export function periodShort(period: string): string {
  const m = PERIOD_RE.exec(period);
  return m ? `${MONTHS[Number(m[2]) - 1].slice(0, 3)} ${m[1]}` : period;
}

/** Options for the month select: months the server knows + the shown month + the current month, newest first. */
export function monthOptions(months: MonthCount[], period: string, now: Date = new Date()): string[] {
  const set = new Set<string>(months.map((m) => m.period).filter(isPeriod));
  set.add(period);
  set.add(currentPeriod(now));
  return [...set].sort().reverse();
}

const countOf = (m: MonthCount) => (m.in || 0) + (m.out || 0) + (m.needsDirection || 0) + (m.skipped || 0) + (m.processing || 0);

/** Months other than the shown one that hold any row, newest first. */
export function otherMonths(months: MonthCount[], period: string): (MonthCount & { total: number })[] {
  return months
    .filter((m) => m.period !== period && countOf(m) > 0)
    .map((m) => ({ ...m, total: countOf(m) }))
    .sort((a, b) => (a.period < b.period ? 1 : -1));
}

export function monthCountText(m: MonthCount): string {
  const parts = [`${m.in || 0} in`, `${m.out || 0} out`];
  if (m.needsDirection) parts.push(`${m.needsDirection} need direction`);
  if (m.skipped) parts.push(`${m.skipped} skipped`);
  if (m.processing) parts.push(`${m.processing} processing`);
  return parts.join(" · ");
}

// ---- labels -------------------------------------------------------------------

const DIRECTION_BASIS: Record<DirectionSource, string> = { GSTIN: "GSTIN", NAME: "name", AI: "AI", MAILBOX: "mailbox", USER: "you" };
export function directionBasisLabel(src: DirectionSource | null | undefined): string | null {
  return src ? DIRECTION_BASIS[src] ?? String(src).toLowerCase() : null;
}

const PERIOD_BASIS: Record<PeriodSource, string> = { INVOICE_DATE: "invoice date", EMAIL_DATE: "email date", UPLOAD_MONTH: "upload month" };
export function periodBasisLabel(src: PeriodSource | null | undefined): string | null {
  return src ? PERIOD_BASIS[src] ?? String(src).toLowerCase() : null;
}

const DOC_TYPES: Record<string, string> = { INVOICE: "Invoice", TAX_INVOICE: "Invoice", CREDIT_NOTE: "Credit note", DEBIT_NOTE: "Debit note", BILL_OF_SUPPLY: "Bill of supply" };
export function docTypeLabel(t: string | null | undefined): string {
  if (!t) return "—";
  return DOC_TYPES[t.toUpperCase()] ?? t.charAt(0).toUpperCase() + t.slice(1).toLowerCase().replace(/_/g, " ");
}

/**
 * One-line source text: "Manual upload · you", "Gmail · admin@acme.in", "Gmail · admin@acme.in · vendor PDF
 * (pay.stripe.com)" (inbox0 followed the email's link) or "Gmail · admin@acme.in · email body" (a PDF rendering of the email).
 */
export function sourceLabel(s: PackSource): string {
  if (s.kind === "GMAIL") {
    const base = `Gmail · ${s.mailbox || "mailbox"}`;
    if (s.fetchSource === "hosted_link") return `${base} · vendor PDF${s.linkHost ? ` (${s.linkHost})` : ""}`;
    if (s.fetchSource === "body_render") return `${base} · email body`;
    return base;
  }
  const who = s.uploadedBy && !["local", "you", "anonymous"].includes(s.uploadedBy.toLowerCase()) ? s.uploadedBy : "you";
  return `Manual upload · ${who}`;
}

/** An email link is shown only when it is an absolute http(s) URL (never javascript: or relative). */
export function safeHttpUrl(u: string | null | undefined): string | null {
  if (!u) return null;
  try {
    const url = new URL(u);
    return url.protocol === "https:" || url.protocol === "http:" ? url.href : null;
  } catch { return null; }
}

/** Tooltip for a Gmail source: subject and email date. */
export function gmailSourceTitle(s: PackSource): string {
  return [s.subject, s.emailDate ? `email ${s.emailDate.slice(0, 16).replace("T", " ")}` : null].filter(Boolean).join(" · ");
}

/** Time shown under a source: the email date for Gmail sources, the collected/upload time for manual uploads. */
export function sourceTimeLabel(s: PackSource): string | null {
  const t = s.kind === "GMAIL" ? s.emailDate : s.collectedAt;
  return t ? t.slice(0, 16).replace("T", " ") : null;
}

/** Summary of a row's sources: one label, or "N sources" when the same invoice arrived more than once. */
export function sourcesSummary(sources: PackSource[] | null | undefined): string {
  const list = sources ?? [];
  if (list.length === 0) return "—";
  if (list.length === 1) return sourceLabel(list[0]);
  return `${list.length} sources`;
}

/** Rows in a non-INR currency with no INR value yet need an FX rate from the user. */
export function needsFx(item: Pick<PackItem, "currency" | "inrKnown">): boolean {
  return !item.inrKnown && !!item.currency && item.currency.toUpperCase() !== "INR";
}

/** "83.25" style positive decimal (Rule 34 rate). */
export function isValidFxRate(s: string): boolean {
  const t = s.trim();
  return /^\d+(\.\d{1,6})?$/.test(t) && Number(t) > 0;
}

export type Badge = { text: string; kind: "ok" | "warn" | "bad" | ""; title?: string };

/** Badges for a row: RCM, INR value needed, direction basis, month basis, flags. */
export function itemBadges(item: PackItem): Badge[] {
  const out: Badge[] = [];
  if (item.rcm) out.push({ text: "RCM", kind: "warn", title: "Reverse charge / import of service — RCM tax is not computed in the pack" });
  if ((item.status === "INCLUDED" || item.status === "EXCLUDED") && needsFx(item)) {
    out.push({ text: "INR value needed", kind: "bad", title: "Enter the FX rate to include this row in the INR totals" });
  }
  const basis = directionBasisLabel(item.directionSource);
  if (basis && item.direction) out.push({ text: `${item.direction === "IN" ? "In" : "Out"} by ${basis}`, kind: "", title: "How In/Out was decided" });
  if (item.periodSource && item.periodSource !== "INVOICE_DATE") out.push({ text: `month by ${periodBasisLabel(item.periodSource)}`, kind: "warn", title: "No invoice date could be read; month taken from this instead" });
  for (const f of item.flags ?? []) {
    const sev = (f.severity || "").toLowerCase();
    out.push({ text: f.code === "AI" || f.code?.startsWith("AI_") ? `AI: ${f.message || f.code}` : f.message || f.code, kind: sev === "info" ? "" : sev === "error" ? "bad" : "warn", title: [f.field, f.code].filter(Boolean).join(" · ") });
  }
  return out;
}

export function uploadSummary(r: UploadResult): string {
  const n = r.items.length;
  const dup = r.items.filter((i) => i.duplicate).length;
  return `Uploaded ${n} file${n === 1 ? "" : "s"}${dup ? ` (${dup} already in the pack)` : ""}`;
}

/** Ids from this session's uploads that are no longer anywhere in the shown month (re-filed to another month, or merged). */
export function movedAway(uploadedIds: number[], view: PackView): number[] {
  const here = new Set<number>();
  for (const k of ["in", "out", "needsDirection", "skipped", "processing", "failed"] as const) for (const i of view[k] ?? []) here.add(i.id);
  return uploadedIds.filter((id) => !here.has(id));
}

export const shouldPoll = (v: PackView | null | undefined): boolean => !!v && (v.processing?.length ?? 0) > 0;

export const STUB_DEFAULTS: Record<"collect" | "share" | "hints", Stub> = {
  collect: { stub: true, label: "Collect month from Gmail", comingIn: "P14" },
  share: { stub: true, label: "Share with CA", comingIn: "P16" },
  hints: { stub: true, label: "Gap hints", comingIn: "P16" },
};
export function stubInfo(v: Pick<PackView, "stubs"> | null | undefined, key: "collect" | "share" | "hints"): Stub {
  const raw = v?.stubs?.[key];
  if (raw === false) return { ...STUB_DEFAULTS[key], stub: false };
  const s = typeof raw === "object" && raw ? raw : undefined;
  return { ...STUB_DEFAULTS[key], ...(s ?? {}), label: s?.label || STUB_DEFAULTS[key].label, comingIn: s?.comingIn || STUB_DEFAULTS[key].comingIn };
}

// ---- URLs ---------------------------------------------------------------------

export const packUrl = {
  months: () => "/api/gst-pack/months",
  view: (period: string) => `/api/gst-pack/${encodeURIComponent(period)}`,
  upload: (period: string) => `/api/gst-pack/${encodeURIComponent(period)}/upload`,
  zip: (period: string) => `/api/gst-pack/${encodeURIComponent(period)}/zip`,
  document: (id: number) => `/api/gst-pack/items/${id}/document`,
  action: (id: number, a: "exclude" | "restore" | "include" | "direction" | "retry" | "fx") => `/api/gst-pack/items/${id}/${a}`,
  page: (period: string) => `/gst-pack?period=${encodeURIComponent(period)}`,
};

export const UPLOAD_ACCEPT = ".pdf,.png,.jpg,.jpeg,.webp";

// ---- P16: CA share links (C20) ---------------------------------------------------

export type LinkStatus = "ACTIVE" | "EXPIRED" | "REVOKED";
export type AccessAction = "VIEW" | "DOWNLOAD" | "DOCUMENT";
export type Access = { at: string; ip: string | null; userAgent: string | null; action: AccessAction | string };
export type ShareLink = {
  id: number;
  label: string | null;
  createdBy: string | null;
  createdAt: string;
  expiresAt: string;
  revokedAt: string | null;
  status: LinkStatus;
  accessCount: number;
  accesses: Access[];
};
/** POST /share-links answer: the only time the full URL (with the token) is ever shown. */
export type CreatedLink = { id: number; label: string | null; url: string; expiresAt: string; status: LinkStatus };

export const SHARE_DAYS_MIN = 1;
export const SHARE_DAYS_MAX = 90;
export const SHARE_DAYS_DEFAULT = 30;

/** Expiry in whole days, 1..90 (the server rejects anything else with 400). */
export function isValidShareDays(text: string | number): boolean {
  const t = String(text).trim();
  if (!/^\d+$/.test(t)) return false;
  const n = Number(t);
  return n >= SHARE_DAYS_MIN && n <= SHARE_DAYS_MAX;
}

/** Request body for creating a link: label only when non-blank (trimmed). */
export function shareCreateBody(label: string, days: string | number): { label?: string; expiresInDays: number } {
  const l = label.trim();
  return { ...(l ? { label: l } : {}), expiresInDays: Number(String(days).trim()) };
}

const STATUS_LABEL: Record<LinkStatus, string> = { ACTIVE: "Active", EXPIRED: "Expired", REVOKED: "Revoked" };
export function linkStatusLabel(s: LinkStatus | string | null | undefined): string {
  if (!s) return "—";
  return STATUS_LABEL[s as LinkStatus] ?? s.charAt(0).toUpperCase() + s.slice(1).toLowerCase();
}
/** Pill colour for a link status. */
export function linkStatusKind(s: LinkStatus | string | null | undefined): "ok" | "warn" | "bad" | "" {
  return s === "ACTIVE" ? "ok" : s === "EXPIRED" ? "warn" : s === "REVOKED" ? "bad" : "";
}

const ACTION_LABEL: Record<string, string> = { VIEW: "Viewed the month", DOWNLOAD: "Downloaded the ZIP", DOCUMENT: "Opened a PDF" };
export function accessActionLabel(a: string | null | undefined): string {
  return a ? ACTION_LABEL[a] ?? a : "—";
}

export function accessCountText(n: number | null | undefined): string {
  const c = n ?? 0;
  return c === 0 ? "Not opened yet" : `${c} access${c === 1 ? "" : "es"}`;
}

/**
 * Timestamp (ISO, from the server) in the viewer's local time, e.g. "6 Dec 2026, 3:04 pm".
 * timeZone is only for tests; the UI uses the browser's zone. Unparseable input is returned as-is.
 */
export function formatLocalTime(iso: string | null | undefined, timeZone?: string): string {
  if (!iso) return "—";
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  return new Intl.DateTimeFormat("en-IN", { day: "numeric", month: "short", year: "numeric", hour: "numeric", minute: "2-digit", ...(timeZone ? { timeZone } : {}) }).format(d);
}

/** Readable browser + OS from a User-Agent string, e.g. "Chrome on macOS". Never echoes the raw string. */
export function browserFromUA(ua: string | null | undefined): string {
  const u = (ua ?? "").trim();
  if (!u) return "Unknown browser";
  let browser: string | null = null;
  if (/\b(bot|crawler|spider|slurp)\b|bot\//i.test(u)) browser = "Bot";
  else if (/^curl\//i.test(u)) browser = "curl";
  else if (/^Wget\//i.test(u)) browser = "Wget";
  else if (/python-requests|python-urllib|aiohttp|httpx/i.test(u)) browser = "Python script";
  else if (/\bEdg(e|A|iOS)?\//.test(u)) browser = "Edge";
  else if (/\bOPR\/|\bOpera\b/.test(u)) browser = "Opera";
  else if (/SamsungBrowser\//.test(u)) browser = "Samsung Internet";
  else if (/\bFirefox\/|\bFxiOS\//.test(u)) browser = "Firefox";
  else if (/\bCriOS\//.test(u)) browser = "Chrome";
  else if (/\bChrom(e|ium)\//.test(u)) browser = "Chrome";
  else if (/\bSafari\//.test(u) && /\bVersion\//.test(u)) browser = "Safari";
  else if (/\bSafari\//.test(u)) browser = "Safari";
  let os: string | null = null;
  if (/iPhone|iPad|iPod/.test(u)) os = "iOS";
  else if (/Android/.test(u)) os = "Android";
  else if (/Windows/.test(u)) os = "Windows";
  else if (/Mac OS X|Macintosh/.test(u)) os = "macOS";
  else if (/CrOS/.test(u)) os = "ChromeOS";
  else if (/Linux/.test(u)) os = "Linux";
  if (!browser && !os) return "Other client";
  if (!browser) return `Browser on ${os}`;
  return os && browser !== "Bot" && browser !== "curl" && browser !== "Wget" && browser !== "Python script" ? `${browser} on ${os}` : browser;
}

export const shareUrl = {
  list: (period: string) => `/api/gst-pack/${encodeURIComponent(period)}/share-links`,
  create: (period: string) => `/api/gst-pack/${encodeURIComponent(period)}/share-links`,
  revoke: (id: number) => `/api/gst-pack/share-links/${id}/revoke`,
};

// ---- P16: gap hints (C21) ---------------------------------------------------------

export type HintKind = "EXPECTED_DOC" | "RECURRING_VENDOR" | "SERIES_GAP" | "BODY_ONLY";
export type Hint = { key: string; kind: HintKind | string; text: string; party: string | null; itemId: number | null };
export type ExpectedDoc = { key: string; label: string; matchNames: string[]; hintText: string | null; builtin: boolean; enabled: boolean };

const HINT_KIND: Record<HintKind, string> = {
  EXPECTED_DOC: "Expected document",
  RECURRING_VENDOR: "Regular vendor",
  SERIES_GAP: "Invoice number gap",
  BODY_ONLY: "Email body only",
};
export function hintKindLabel(kind: string | null | undefined): string {
  return (kind && HINT_KIND[kind as HintKind]) || "Hint";
}

export function dismissedText(n: number | null | undefined): string | null {
  const c = n ?? 0;
  return c > 0 ? `${c} dismissed hint${c === 1 ? "" : "s"} hidden` : null;
}

/** "Google Cloud India, Google Cloud ,," -> ["Google Cloud India", "Google Cloud"] (trimmed, blanks and repeats dropped). */
export function parseMatchNames(text: string): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const raw of text.split(",")) {
    const t = raw.trim();
    if (!t || seen.has(t.toLowerCase())) continue;
    seen.add(t.toLowerCase());
    out.push(t);
  }
  return out;
}

/** Body for a custom expected document; null when the label or names are missing. hintText only when non-blank. */
export function expectedDocBody(label: string, names: string, hintText: string): { label: string; matchNames: string[]; hintText?: string } | null {
  const l = label.trim();
  const m = parseMatchNames(names);
  if (!l || m.length === 0) return null;
  const h = hintText.trim();
  return { label: l, matchNames: m, ...(h ? { hintText: h } : {}) };
}

export const hintUrl = {
  dismiss: (period: string, key: string) => `/api/gst-pack/${encodeURIComponent(period)}/hints/${encodeURIComponent(key)}/dismiss`,
  expectedDocs: () => "/api/gst-pack/expected-docs",
  expectedDocEnabled: (key: string) => `/api/gst-pack/expected-docs/${encodeURIComponent(key)}/enabled`,
  expectedDoc: (key: string) => `/api/gst-pack/expected-docs/${encodeURIComponent(key)}`,
};

// ---- P16: CA's public month view (/ca/[token]) -------------------------------------------

export type CaSource = { kind: "MANUAL" | "GMAIL" | string; label: string; emailDate?: string | null; collectedAt?: string | null; fetchSource?: string | null };
export type CaItem = Omit<PackItem, "invoiceId" | "invoiceStatus" | "documentId" | "filename" | "sources"> & {
  sources: CaSource[];
  documentUrl: string | null;
};
export type CaView = {
  period: string;
  company: { legalName: string | null; gstin: string | null } | null;
  link: { label: string | null; expiresAt: string };
  in: CaItem[];
  out: CaItem[];
  totals: { in: Totals; out: Totals };
  gstSummary: { paidPaise: number; collectedPaise: number; differencePaise: number; rcm: { count: number; inrValuePaise: number }; missingInr: { count: number } };
};

/** Paths under /ca/ are the public CA page: no app nav, no sign-in, never a /login redirect. */
export function isPublicCaPath(pathname: string | null | undefined): boolean {
  return !!pathname && (pathname === "/ca" || pathname.startsWith("/ca/"));
}

export const caUrl = {
  view: (token: string) => `/api/ca/${encodeURIComponent(token)}`,
  zip: (token: string) => `/api/ca/${encodeURIComponent(token)}/zip`,
};

/** A row's PDF link is used only when it is the server's own /api/ca/ path (never an absolute or foreign URL). */
export function caDocumentHref(u: string | null | undefined): string | null {
  return u && u.startsWith("/api/ca/") && !u.startsWith("//") ? u : null;
}

/** Total GST on a row: CGST + SGST + IGST + cess (null when no component is known). */
export function gstPaise(it: Pick<PackItem, "cgstPaise" | "sgstPaise" | "igstPaise" | "cessPaise">): number | null {
  const parts = [it.cgstPaise, it.sgstPaise, it.igstPaise, it.cessPaise];
  if (parts.every((p) => p === null || p === undefined)) return null;
  return parts.reduce<number>((a, p) => a + (p ?? 0), 0);
}

export type CaOutcome =
  | { kind: "ok" }
  | { kind: "expired"; message: string }
  | { kind: "invalid"; message: string }
  | { kind: "error"; message: string };

/** What the CA page shows for a GET /api/ca/{token} answer. */
export function caOutcome(status: number, body: any): CaOutcome {
  if (status >= 200 && status < 300) return { kind: "ok" };
  if (status === 410) {
    const company = typeof body?.company === "string" && body.company.trim() ? body.company.trim() : null;
    return { kind: "expired", message: `This link has expired — ask ${company ?? "the sender"} for a new one` };
  }
  if (status === 404) return { kind: "invalid", message: "This link is not valid" };
  if (status === 429) return { kind: "error", message: "Too many requests — please wait a minute and try again." };
  if (status === 0) return { kind: "error", message: "Cannot reach the server — check your connection and try again." };
  return { kind: "error", message: (typeof body?.error === "string" && body.error) || `Something went wrong (${status}). Please try again.` };
}
