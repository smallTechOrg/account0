import { test } from "node:test";
import assert from "node:assert/strict";
import {
  COLLECT_POLL_MS, collectUrl, counterParts, counterLine, extraCounterLine, upgradedLine, runUiState, isRunning, isTerminal,
  shouldKeepPolling, shouldReloadView, collectBlockedReason, adoptLatest, parseRun,
} from "../lib/collect.ts";
import type { CollectionRun } from "../lib/collect.ts";
import type { Me } from "../lib/auth.ts";

const run = (o: Partial<CollectionRun> = {}): CollectionRun => ({
  id: 7, period: "2026-11", trigger: "UI", status: "RUNNING", mailboxesTotal: 2, mailboxesSearched: 2, emailsFound: 37,
  docsFetched: 21, docsSkippedKnown: 0, invoicesExtracted: 18, skippedNonInvoice: 1, duplicates: 1, failed: 0,
  notFetchedLimit: 0, message: null, startedAt: "2026-12-06T10:00:00Z", finishedAt: null, ...o,
});
const me = (o: Partial<Me> = {}): Me => ({
  zer0: true, signedIn: true, name: "Gate", email: "gate@acme.test", tenant: "acme", role: "editor", canCollect: true, collectReason: null, ...o,
});

test("poll interval is 1.5 s and URLs are encoded", () => {
  assert.equal(COLLECT_POLL_MS, 1500);
  assert.equal(collectUrl.start("2026-11"), "/api/gst-pack/2026-11/collect");
  assert.equal(collectUrl.run(42), "/api/gst-pack/collections/42");
});

test("counter line matches the roadmap wording", () => {
  assert.equal(counterLine(run()), "Mailboxes 2/2 · Emails 37 · Fetched 21 · Invoices 18 · Skipped 1 · Duplicates 1 · Failed 0");
  const parts = counterParts(run());
  assert.deepEqual(parts.map((p) => p.testid), [
    "collect-mailboxes", "collect-emails", "collect-fetched", "collect-invoices", "collect-skipped", "collect-duplicates", "collect-failed",
  ]);
  assert.equal(parts[0].text, "Mailboxes 2/2");
});

test("counters treat missing/null numbers as 0 (edge: run just created)", () => {
  const fresh = run({ mailboxesTotal: null as unknown as number, mailboxesSearched: undefined as unknown as number, emailsFound: NaN });
  assert.equal(counterLine(fresh).startsWith("Mailboxes 0/0 · Emails 0 ·"), true);
});

test("extra counters only when non-zero", () => {
  assert.equal(extraCounterLine(run()), "");
  assert.equal(extraCounterLine(run({ docsSkippedKnown: 3, notFetchedLimit: 12 })), "Already collected 3 · Not fetched (limit) 12");
  assert.equal(extraCounterLine(run({ notFetchedLimit: 1 })), "Not fetched (limit) 1");
  assert.equal(upgradedLine(run()), "");
  assert.equal(upgradedLine(run({ docsUpgraded: 0 })), "");
  assert.equal(upgradedLine(run({ docsUpgraded: 2 })), "Upgraded to vendor PDF: 2");
});

test("run status maps to UI state", () => {
  assert.deepEqual(runUiState(null), { kind: "idle", tone: "", label: "", running: false });
  assert.equal(runUiState(run()).kind, "running");
  assert.equal(runUiState(run()).running, true);
  assert.equal(runUiState(run()).label, "Collecting November 2026…");
  assert.equal(runUiState(run({ status: "DONE" })).tone, "ok");
  assert.equal(runUiState(run({ status: "DONE" })).label, "Collection finished");
  assert.equal(runUiState(run({ status: "FAILED" })).tone, "bad");
  assert.equal(runUiState(run({ status: "INTERRUPTED" })).kind, "interrupted");
  assert.match(runUiState(run({ status: "INTERRUPTED" })).label, /interrupted/i);
  // unknown status from a newer server: not running, shown neutrally
  assert.equal(runUiState(run({ status: "WEIRD" as CollectionRun["status"] })).running, false);
});

test("terminal / running predicates", () => {
  assert.equal(isRunning(run()), true);
  assert.equal(isRunning(null), false);
  for (const s of ["DONE", "FAILED", "INTERRUPTED"] as const) assert.equal(isTerminal(run({ status: s })), true);
  assert.equal(isTerminal(run()), false);
  assert.equal(isTerminal(null), false);
});

test("polling stops on terminal status, unmount, or repeated errors", () => {
  assert.equal(shouldKeepPolling(run(), 0, true), true);
  assert.equal(shouldKeepPolling(run({ status: "DONE" }), 0, true), false);
  assert.equal(shouldKeepPolling(run({ status: "FAILED" }), 0, true), false);
  assert.equal(shouldKeepPolling(null, 0, true), false);
  assert.equal(shouldKeepPolling(run(), 0, false), false, "stops after unmount");
  assert.equal(shouldKeepPolling(run(), 4, true), true);
  assert.equal(shouldKeepPolling(run(), 5, true), false, "gives up after 5 consecutive errors");
});

test("month view reloads every 2nd poll while running and when the run ends", () => {
  assert.equal(shouldReloadView(run(), run(), 1), false);
  assert.equal(shouldReloadView(run(), run(), 2), true);
  assert.equal(shouldReloadView(run(), run({ status: "DONE" }), 1), true, "ended");
  assert.equal(shouldReloadView(null, run({ status: "DONE" }), 1), false, "already-terminal run on load: no reload loop");
  assert.equal(shouldReloadView(run({ status: "DONE" }), run({ status: "DONE" }), 2), false);
});

test("collect is blocked with a plain reason", () => {
  assert.equal(collectBlockedReason(me()), null);
  assert.equal(collectBlockedReason(undefined), "Checking sign-in…");
  assert.equal(collectBlockedReason(null), "Could not check sign-in — reload the page");
  assert.equal(collectBlockedReason(me({ zer0: false, signedIn: false, role: "admin", canCollect: false, collectReason: "Collect month needs Zer0 sign-in (ACCOUNT0_ZER0_ISSUER is not set)" })),
    "Collect month needs Zer0 sign-in (ACCOUNT0_ZER0_ISSUER is not set)");
  assert.equal(collectBlockedReason(me({ canCollect: false, collectReason: null })), "Collect month is not available");
  assert.equal(collectBlockedReason(me({ role: "viewer", canCollect: true })), "Viewers cannot collect — ask your Zer0 admin for account0 editor access");
});

test("adoptLatest resumes a running run from the month view and never goes backwards", () => {
  const latest = run({ id: 9 });
  assert.equal(adoptLatest(null, latest, "2026-11"), latest, "resume on load");
  assert.equal(adoptLatest(null, run({ period: "2026-10" }), "2026-11"), null, "other month ignored");
  assert.equal(adoptLatest(null, null, "2026-11"), null);
  const mine = run({ id: 9, emailsFound: 40 });
  assert.equal(adoptLatest(mine, run({ id: 9, emailsFound: 30 }), "2026-11"), mine, "keep the fresher poll result");
  const done = run({ id: 9, status: "DONE" });
  assert.equal(adoptLatest(mine, done, "2026-11"), done, "terminal state from the view wins");
  const newer = run({ id: 10 });
  assert.equal(adoptLatest(mine, newer, "2026-11"), newer, "a newer run (e.g. from Slack) replaces ours");
});

test("parseRun rejects malformed payloads (error path)", () => {
  assert.equal(parseRun(null), null);
  assert.equal(parseRun({}), null);
  assert.equal(parseRun({ id: "x", status: "RUNNING" }), null);
  assert.equal(parseRun({ id: 3, status: "RUNNING", period: "2026-11" })?.id, 3);
});
