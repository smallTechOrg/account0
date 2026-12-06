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
  hints: unknown[];
  stubs?: Partial<Record<"collect" | "share" | "hints", Stub>>;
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
  const s = v?.stubs?.[key];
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
