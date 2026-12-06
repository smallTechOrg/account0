"use client";
import { useCallback, useEffect, useState } from "react";
import { api, jsonBody, toast } from "@/lib/api";
import { dismissedText, expectedDocBody, hintKindLabel, hintUrl, periodLabel } from "@/lib/gstpack";
import type { ExpectedDoc, Hint } from "@/lib/gstpack";

/**
 * Gap hints (C21): what looks missing from the month. Each hint can be dismissed (for this month);
 * the "Expected documents" editor manages the per-company list behind the EXPECTED_DOC hints.
 */
export function HintsPanel({ period, hints, dismissed, reload }: { period: string; hints: Hint[]; dismissed: number; reload: (quiet: boolean) => void | Promise<void> }) {
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const note = dismissedText(dismissed);

  const dismiss = async (h: Hint) => {
    setBusyKey(h.key);
    try {
      await api(hintUrl.dismiss(period, h.key), jsonBody("POST", {}));
      await reload(true);
    } catch { /* toasted */ } finally { setBusyKey(null); }
  };

  return (
    <section className="card hints" data-testid="hints-panel">
      <h2 className="hints-title">Gap hints <span className="muted pack-small">({hints.length})</span></h2>
      {hints.length === 0
        ? <p className="muted" data-testid="hints-empty">Nothing looks missing for {periodLabel(period)}.</p>
        : (
          <ul className="hints-list">
            {hints.map((h) => (
              <li key={h.key} data-testid="hint" data-kind={h.kind} data-key={h.key}>
                <span className="pill warn hint-kind">{hintKindLabel(h.kind)}</span>
                <span className="hint-text">{h.text}</span>
                <button className="secondary hint-dismiss" data-testid="hint-dismiss" disabled={busyKey === h.key} onClick={() => dismiss(h)}>
                  {busyKey === h.key ? "Dismissing…" : "Dismiss"}
                </button>
              </li>
            ))}
          </ul>
        )}
      {note && <div className="muted pack-small" data-testid="hints-dismissed">{note}</div>}
      <ExpectedDocs onChanged={() => reload(true)} />
    </section>
  );
}

function ExpectedDocs({ onChanged }: { onChanged: () => void }) {
  const [open, setOpen] = useState(false);
  const [docs, setDocs] = useState<ExpectedDoc[] | null>(null);
  const [loadError, setLoadError] = useState("");
  const [busy, setBusy] = useState<string | null>(null);
  const [label, setLabel] = useState("");
  const [names, setNames] = useState("");
  const [text, setText] = useState("");

  const load = useCallback(async () => {
    try {
      const d = await api<ExpectedDoc[]>(hintUrl.expectedDocs(), undefined, { quiet: true });
      setDocs(d ?? []); setLoadError("");
    } catch (e: any) { setLoadError(e?.message || "Could not load the expected documents"); }
  }, []);

  useEffect(() => { if (open && docs === null) load(); }, [open, docs, load]);

  const run = async (key: string, fn: () => Promise<unknown>) => {
    setBusy(key);
    try { await fn(); await load(); onChanged(); } catch { /* toasted */ } finally { setBusy(null); }
  };

  const toggle = (d: ExpectedDoc) => run(d.key, () => api(hintUrl.expectedDocEnabled(d.key), jsonBody("POST", { enabled: !d.enabled })));
  const remove = (d: ExpectedDoc) => {
    if (!window.confirm(`Delete the expected document "${d.label}"?`)) return;
    run(d.key, () => api(hintUrl.expectedDoc(d.key), { method: "DELETE" }));
  };
  const body = expectedDocBody(label, names, text);
  const add = () => {
    if (!body) { toast("Enter a label and at least one vendor name"); return; }
    run("__add", async () => {
      await api(hintUrl.expectedDocs(), jsonBody("POST", body));
      setLabel(""); setNames(""); setText("");
    });
  };

  return (
    <details className="expected" data-testid="expected-docs" onToggle={(e) => setOpen((e.currentTarget as HTMLDetailsElement).open)}>
      <summary>Expected documents</summary>
      <p className="muted pack-small">Documents you expect every month. After a month ends, a hint appears when no purchase invoice from a matching vendor is in the pack.</p>
      {loadError && <div className="err pack-small">Could not load: {loadError} <button className="secondary" onClick={load}>Try again</button></div>}
      {!loadError && docs === null && <p className="muted pack-small">Loading…</p>}
      {docs && docs.length === 0 && <p className="muted pack-small">No expected documents.</p>}
      {docs && docs.length > 0 && (
        <table className="pack-table expected-table">
          <thead><tr><th>Document</th><th>Vendor names matched</th><th>On</th><th></th></tr></thead>
          <tbody>
            {docs.map((d) => (
              <tr key={d.key} data-testid="expected-doc" data-key={d.key} className={d.enabled ? "" : "expected-off"}>
                <td>{d.label}{d.builtin && <span className="pill expected-builtin">built-in</span>}
                  {d.hintText && <div className="muted pack-small">{d.hintText}</div>}</td>
                <td>{d.matchNames.join(", ")}</td>
                <td>
                  <label className="expected-toggle">
                    <input type="checkbox" data-testid="expected-doc-enabled" checked={d.enabled} disabled={busy === d.key} onChange={() => toggle(d)} />
                    {d.enabled ? "Enabled" : "Disabled"}
                  </label>
                </td>
                <td className="pack-actions">
                  {!d.builtin && <button className="secondary" data-testid="expected-doc-delete" disabled={busy === d.key} onClick={() => remove(d)}>Delete</button>}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      <div className="row expected-add">
        <div>
          <label htmlFor="exp-label">Label</label>
          <input id="exp-label" data-testid="expected-doc-label" placeholder="e.g. AWS tax invoice" value={label} onChange={(e) => setLabel(e.target.value)} maxLength={120} />
        </div>
        <div>
          <label htmlFor="exp-names">Vendor names (comma-separated)</label>
          <input id="exp-names" data-testid="expected-doc-names" placeholder="Amazon Web Services, AWS India" value={names} onChange={(e) => setNames(e.target.value)} style={{ width: 260 }} />
        </div>
        <div>
          <label htmlFor="exp-text">Hint text (optional, {"{month}"} = the month)</label>
          <input id="exp-text" data-testid="expected-doc-text" placeholder="AWS invoice for {month} not found" value={text} onChange={(e) => setText(e.target.value)} style={{ width: 300 }} />
        </div>
        <button data-testid="expected-doc-add" disabled={!body || busy === "__add"} onClick={add}>Add</button>
      </div>
    </details>
  );
}
