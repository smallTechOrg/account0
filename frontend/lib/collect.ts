// "Collect month" from Gmail via inbox0 (C17): run types and pure helpers. No React/JSX — imported by node:test.
import type { Me } from "./auth.ts";

export type RunStatus = "RUNNING" | "DONE" | "FAILED" | "INTERRUPTED";

/** GET /api/gst-pack/collections/{runId} and month view latestCollection. */
export type CollectionRun = {
  id: number;
  period: string;
  trigger: "UI" | "MCP" | string;
  status: RunStatus;
  mailboxesTotal: number;
  mailboxesSearched: number;
  emailsFound: number;
  docsFetched: number;
  docsSkippedKnown: number;
  invoicesExtracted: number;
  skippedNonInvoice: number;
  duplicates: number;
  failed: number;
  notFetchedLimit: number;
  /** Re-asked email-body renderings whose row switched to the vendor's own PDF (absent from older servers). */
  docsUpgraded?: number;
  message: string | null;
  startedAt: string | null;
  finishedAt: string | null;
};

export const COLLECT_POLL_MS = 1500;
/** Reload the month view every Nth poll while running, so collected rows appear (N × 1.5 s). */
export const VIEW_RELOAD_EVERY = 2;
/** Stop polling after this many consecutive failed polls. */
export const MAX_POLL_ERRORS = 5;

export const collectUrl = {
  start: (period: string) => `/api/gst-pack/${encodeURIComponent(period)}/collect`,
  run: (id: number) => `/api/gst-pack/collections/${encodeURIComponent(String(id))}`,
};

export function parseRun(raw: unknown): CollectionRun | null {
  if (!raw || typeof raw !== "object") return null;
  const o = raw as Partial<CollectionRun>;
  if (typeof o.id !== "number" || typeof o.status !== "string") return null;
  return o as CollectionRun;
}

const n = (v: unknown): number => (typeof v === "number" && Number.isFinite(v) ? v : 0);

export type CounterPart = { key: string; testid: string; text: string; value: number };

/** The live counters, in the order of the roadmap's wording. */
export function counterParts(r: CollectionRun): CounterPart[] {
  const c = (key: string, label: string, value: number, text?: string): CounterPart =>
    ({ key, testid: `collect-${key}`, value, text: text ?? `${label} ${value}` });
  return [
    c("mailboxes", "Mailboxes", n(r.mailboxesSearched), `Mailboxes ${n(r.mailboxesSearched)}/${n(r.mailboxesTotal)}`),
    c("emails", "Emails", n(r.emailsFound)),
    c("fetched", "Fetched", n(r.docsFetched)),
    c("invoices", "Invoices", n(r.invoicesExtracted)),
    c("skipped", "Skipped", n(r.skippedNonInvoice)),
    c("duplicates", "Duplicates", n(r.duplicates)),
    c("failed", "Failed", n(r.failed)),
  ];
}

/** "Mailboxes 2/2 · Emails 37 · Fetched 21 · Invoices 18 · Skipped 1 · Duplicates 1 · Failed 0" */
export function counterLine(r: CollectionRun): string {
  return counterParts(r).map((p) => p.text).join(" · ");
}

/** Secondary counters, shown only when non-zero. */
export function extraCounterLine(r: CollectionRun): string {
  const parts: string[] = [];
  if (n(r.docsSkippedKnown) > 0) parts.push(`Already collected ${n(r.docsSkippedKnown)}`);
  if (n(r.notFetchedLimit) > 0) parts.push(`Not fetched (limit) ${n(r.notFetchedLimit)}`);
  return parts.join(" · ");
}

/** "Upgraded to vendor PDF: N" when a run swapped email-body renderings for the vendor's PDF, else "". */
export function upgradedLine(r: CollectionRun): string {
  return n(r.docsUpgraded) > 0 ? `Upgraded to vendor PDF: ${n(r.docsUpgraded)}` : "";
}

const MONTHS = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];
const monthName = (p: string) => {
  const m = /^(\d{4})-(0[1-9]|1[0-2])$/.exec(p || "");
  return m ? `${MONTHS[Number(m[2]) - 1]} ${m[1]}` : p || "the month";
};

export type RunUi = { kind: "idle" | "running" | "done" | "failed" | "interrupted" | "unknown"; tone: "" | "ok" | "warn" | "bad"; label: string; running: boolean };

export function runUiState(r: CollectionRun | null | undefined): RunUi {
  if (!r) return { kind: "idle", tone: "", label: "", running: false };
  switch (r.status) {
    case "RUNNING": return { kind: "running", tone: "", label: `Collecting ${monthName(r.period)}…`, running: true };
    case "DONE": return { kind: "done", tone: "ok", label: "Collection finished", running: false };
    case "FAILED": return { kind: "failed", tone: "bad", label: "Collection failed", running: false };
    case "INTERRUPTED": return { kind: "interrupted", tone: "warn", label: "Collection interrupted — click Collect month to continue", running: false };
    default: return { kind: "unknown", tone: "", label: `Collection ${String(r.status).toLowerCase()}`, running: false };
  }
}

export const isRunning = (r: CollectionRun | null | undefined): boolean => r?.status === "RUNNING";
export const isTerminal = (r: CollectionRun | null | undefined): boolean =>
  !!r && (r.status === "DONE" || r.status === "FAILED" || r.status === "INTERRUPTED");

/** Keep polling only while the run is RUNNING, the panel is mounted and polls are not failing repeatedly. */
export function shouldKeepPolling(r: CollectionRun | null | undefined, consecutiveErrors: number, mounted: boolean): boolean {
  return mounted && isRunning(r) && consecutiveErrors < MAX_POLL_ERRORS;
}

/** After poll #pollNo (1-based): reload the month view when the run just ended, or every VIEW_RELOAD_EVERY polls while running. */
export function shouldReloadView(prev: CollectionRun | null | undefined, next: CollectionRun, pollNo: number): boolean {
  if (isRunning(prev) && isTerminal(next)) return true;
  return isRunning(next) && pollNo > 0 && pollNo % VIEW_RELOAD_EVERY === 0;
}

/**
 * Why the Collect month button is disabled, or null when it may be clicked.
 * me: undefined = still loading, null = could not be read.
 */
export function collectBlockedReason(me: Me | null | undefined): string | null {
  if (me === undefined) return "Checking sign-in…";
  if (me === null) return "Could not check sign-in — reload the page";
  if (!me.canCollect) return me.collectReason || "Collect month is not available";
  if (me.role === "viewer") return "Viewers cannot collect — ask your Zer0 admin for account0 editor access";
  return null;
}

/**
 * Merge the month view's latestCollection into the panel's run: resume a RUNNING run on load, take a newer run
 * (e.g. started from Slack) or a terminal state, but never replace a fresher poll result with an older snapshot.
 */
export function adoptLatest(current: CollectionRun | null, latest: CollectionRun | null | undefined, period: string): CollectionRun | null {
  if (!latest || latest.period !== period) return current;
  if (!current || current.id !== latest.id) return !current || latest.id > current.id ? latest : current;
  if (isRunning(current) && isTerminal(latest)) return latest;
  return current;
}
