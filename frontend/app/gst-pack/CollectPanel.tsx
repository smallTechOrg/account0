"use client";
import { useCallback, useEffect, useRef, useState } from "react";
import { api } from "@/lib/api";
import { useMe } from "@/lib/useMe";
import {
  COLLECT_POLL_MS, adoptLatest, collectBlockedReason, collectUrl, counterParts, extraCounterLine, isRunning,
  parseRun, runUiState, shouldKeepPolling, shouldReloadView, upgradedLine,
} from "@/lib/collect";
import type { CollectionRun } from "@/lib/collect";

/**
 * Collect month from Gmail via inbox0 (C17): button + live progress, polled every 1.5 s.
 * reload(quiet) re-reads the month view; it is called every 2nd poll while running and once when the run ends.
 */
export function CollectPanel({ period, latest, reload }: { period: string; latest: CollectionRun | null; reload: (quiet: boolean) => void }) {
  const me = useMe();
  const [run, setRun] = useState<CollectionRun | null>(null);
  const [error, setError] = useState("");
  const [starting, setStarting] = useState(false);
  const runRef = useRef<CollectionRun | null>(null);
  runRef.current = run;
  const reloadRef = useRef(reload);
  reloadRef.current = reload;

  // New month: forget the shown run.
  useEffect(() => { setRun(null); setError(""); }, [period]);

  // Resume / pick up the month view's latestCollection (running on load, started from Slack, or ended).
  useEffect(() => {
    setRun((cur) => adoptLatest(cur, latest, period));
  }, [latest, period]);

  // Poll while RUNNING. Keyed by run id so a new run restarts the loop.
  const runningId = isRunning(run) ? run!.id : null;
  useEffect(() => {
    if (runningId == null) return;
    let mounted = true;
    let errors = 0;
    let pollNo = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const tick = async () => {
      if (!mounted) return;
      pollNo += 1;
      const prev = runRef.current;
      let next: CollectionRun | null = prev;
      try {
        next = parseRun(await api(collectUrl.run(runningId), undefined, { quiet: true }));
        if (!next) throw new Error("The server sent an unreadable progress update");
        errors = 0;
        if (!mounted) return;
        setError("");
        setRun(next);
        if (shouldReloadView(prev, next, pollNo)) reloadRef.current(true);
      } catch (e: any) {
        errors += 1;
        if (mounted) setError(`Could not read progress: ${e?.message || "unknown error"}${shouldKeepPolling(prev, errors, true) ? " — retrying" : ""}`);
      }
      if (shouldKeepPolling(next, errors, mounted)) timer = setTimeout(tick, COLLECT_POLL_MS);
    };
    timer = setTimeout(tick, COLLECT_POLL_MS);
    return () => { mounted = false; if (timer) clearTimeout(timer); };
  }, [runningId]);

  const start = useCallback(async () => {
    setStarting(true);
    setError("");
    try {
      const r = await api<{ runId: number }>(collectUrl.start(period), { method: "POST" }, { quiet: true });
      if (typeof r?.runId !== "number") throw new Error("The server did not return a run id");
      const first = parseRun(await api(collectUrl.run(r.runId), undefined, { quiet: true }));
      setRun(first ?? { ...emptyRun(period), id: r.runId });
    } catch (e: any) {
      setError(e?.message || "Could not start the collection");
    } finally {
      setStarting(false);
    }
  }, [period]);

  const blocked = collectBlockedReason(me);
  const ui = runUiState(run);
  const disabled = !!blocked || starting || ui.running;
  const extra = run ? extraCounterLine(run) : "";
  const upgraded = run ? upgradedLine(run) : "";

  return (
    <div className="collect" data-testid="collect-panel">
      <div className="row collect-bar">
        <button data-testid="collect-button" disabled={disabled} onClick={start} title={blocked ?? undefined}>
          {starting ? "Starting…" : ui.running ? "Collecting…" : "Collect month"}
        </button>
        <span className="muted pack-small">from the Gmail mailboxes you connected in inbox0</span>
        {blocked && <span className="muted collect-reason" data-testid="collect-disabled-reason">{blocked}</span>}
      </div>

      {run && (
        <div className={`collect-progress ${ui.tone}`} data-testid="collect-progress" data-status={run.status} data-run-id={run.id}>
          <div className="collect-status">
            <b data-testid="collect-status" data-status={run.status}>{ui.label}</b>
            {ui.running && <span className="collect-spinner" aria-hidden="true" />}
          </div>
          <div className="collect-counters" data-testid="collect-counters">
            {counterParts(run).map((p, i) => (
              <span key={p.key}>
                {i > 0 && " · "}
                <span data-testid={p.testid} data-value={p.value}>{p.text}</span>
              </span>
            ))}
          </div>
          {extra && <div className="muted pack-small" data-testid="collect-extra">{extra}</div>}
          {upgraded && <div className="pack-small" data-testid="collect-upgraded" data-value={run.docsUpgraded}>{upgraded}</div>}
          {run.message && (
            <div className={run.status === "FAILED" || run.status === "INTERRUPTED" ? "err" : ""} data-testid="collect-message">{run.message}</div>
          )}
          {!run.message && (run.status === "FAILED" || run.status === "INTERRUPTED") && (
            <div className="err" data-testid="collect-message">{run.status === "FAILED" ? "The collection failed." : "The server stopped before the collection finished."}</div>
          )}
        </div>
      )}

      {error && <div className="err collect-error" data-testid="collect-error">{error}</div>}
    </div>
  );
}

function emptyRun(period: string): CollectionRun {
  return {
    id: 0, period, trigger: "UI", status: "RUNNING", mailboxesTotal: 0, mailboxesSearched: 0, emailsFound: 0, docsFetched: 0,
    docsSkippedKnown: 0, invoicesExtracted: 0, skippedNonInvoice: 0, duplicates: 0, failed: 0, notFetchedLimit: 0, docsUpgraded: 0,
    message: null, startedAt: null, finishedAt: null,
  };
}
