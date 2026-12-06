"use client";
import { useState } from "react";
import { inr } from "@/lib/format";
import { docTypeLabel, gmailSourceTitle, isValidFxRate, itemBadges, needsFx, packUrl, periodBasisLabel, safeHttpUrl, sourceLabel, sourceTimeLabel, sourcesSummary } from "@/lib/gstpack";
import type { PackItem, PackSource, Stub } from "@/lib/gstpack";

export type RowActions = {
  exclude: (it: PackItem) => void;
  restore: (it: PackItem) => void;
  include: (it: PackItem) => void;
  direction: (it: PackItem, d: "IN" | "OUT") => void;
  retry: (it: PackItem) => void;
  fx: (it: PackItem, rate: string) => Promise<void>;
};

/** Badge for a labelled, non-functional stub. */
export function ComingBadge({ comingIn }: { comingIn: string }) {
  return <span className="pill warn pack-coming">STUB · Coming in {comingIn}</span>;
}

export function StubButton({ testid, stub }: { testid: string; stub: Stub }) {
  return (
    <span className="pack-stub-btn" data-testid={testid} title="Not built yet">
      <button disabled aria-disabled="true" title="Not built yet">{stub.label}</button>
      <ComingBadge comingIn={stub.comingIn} />
    </span>
  );
}

function Sources({ sources }: { sources: PackSource[] }) {
  const list = sources ?? [];
  const one = (s: PackSource, i: number) => {
    const link = s.kind === "GMAIL" ? safeHttpUrl(s.emailLink) : null;
    const title = s.kind === "GMAIL" ? gmailSourceTitle(s) || undefined : undefined;
    const when = sourceTimeLabel(s);
    return (
    <div key={i} data-testid={s.kind === "GMAIL" ? "source-gmail" : "source-manual"}>
      {link
        ? <a href={link} target="_blank" rel="noopener noreferrer" data-testid="source-gmail-link" title={title ? `${title} — opens the email` : "Opens the email"}>{sourceLabel(s)}</a>
        : <span title={title}>{sourceLabel(s)}</span>}
      {when && <div className="muted pack-small" data-testid="source-time">{when}</div>}
    </div>
    );
  };
  if (list.length <= 1) return list.length ? one(list[0], 0) : <span className="muted">—</span>;
  return (
    <details>
      <summary>{sourcesSummary(list)}</summary>
      {list.map(one)}
    </details>
  );
}

function Badges({ it }: { it: PackItem }) {
  const b = itemBadges(it);
  return <>{b.map((x, i) => <span key={i} className={`pill ${x.kind} pack-badge`} title={x.title}>{x.text}</span>)}</>;
}

function FxEditor({ it, onSave }: { it: PackItem; onSave: (rate: string) => Promise<void> }) {
  const [rate, setRate] = useState(it.fxRate ?? "");
  const [busy, setBusy] = useState(false);
  const ok = isValidFxRate(rate);
  return (
    <div className="pack-fx">
      <span className="muted">{it.foreignAmount ?? "?"} {it.currency} × </span>
      <input aria-label="FX rate" placeholder="FX rate e.g. 83.25" value={rate} onChange={(e) => setRate(e.target.value)} style={{ width: 110 }} />
      <button className="secondary" disabled={!ok || busy} onClick={async () => { setBusy(true); try { await onSave(rate.trim()); } finally { setBusy(false); } }}>Save</button>
    </div>
  );
}

function Party({ it }: { it: PackItem }) {
  return (
    <>
      {it.party || <span className="muted">{it.filename || "—"}</span>}
      {it.gstin && <div className="muted pack-small">{it.gstin}</div>}
    </>
  );
}


function DocLink({ it }: { it: PackItem }) {
  return <a className="btn secondary" href={packUrl.document(it.id)} target="_blank" rel="noreferrer">Open document</a>;
}

/** In / Out / Needs-direction table with full figures. */
export function ItemTable({ items, kind, act }: { items: PackItem[]; kind: "in" | "out" | "needs"; act: RowActions }) {
  return (
    <table className="pack-table">
      <thead>
        <tr>
          <th>Date</th><th>Party</th><th>Invoice no</th><th>Type</th>
          <th className="num">Taxable</th><th className="num">CGST</th><th className="num">SGST</th><th className="num">IGST</th><th className="num">Cess</th><th className="num">Total (INR)</th>
          <th>Badges</th><th>Source</th><th>Actions</th>
        </tr>
      </thead>
      <tbody>
        {items.map((it) => {
          const excluded = it.status === "EXCLUDED";
          return (
            <tr key={it.id} data-testid={`pack-row-${it.id}`} className={excluded ? "pack-excluded" : ""}>
              <td>
                {it.invoiceDate || <span className="muted">undated</span>}
                {it.periodSource && it.periodSource !== "INVOICE_DATE" && <div className="muted pack-small">month by {periodBasisLabel(it.periodSource)}</div>}
              </td>
              <td><Party it={it} /></td>
              <td>{it.invoiceNo || "—"}</td>
              <td>{docTypeLabel(it.docType)}</td>
              <td className="num">{inr(it.taxablePaise)}</td>
              <td className="num">{inr(it.cgstPaise)}</td>
              <td className="num">{inr(it.sgstPaise)}</td>
              <td className="num">{inr(it.igstPaise)}</td>
              <td className="num">{inr(it.cessPaise)}</td>
              <td className="num">
                {it.inrKnown ? inr(it.totalPaise) : <span className="muted">—</span>}
                {it.currency && it.currency.toUpperCase() !== "INR" && it.foreignAmount && <div className="muted pack-small">{it.foreignAmount} {it.currency}{it.fxRate ? ` @ ${it.fxRate}` : ""}</div>}
              </td>
              <td>
                <Badges it={it} />
                {excluded && <div className="pack-small">Excluded{it.excludeReason ? `: ${it.excludeReason}` : ""}</div>}
              </td>
              <td><Sources sources={it.sources} /></td>
              <td className="pack-actions">
                {kind === "needs" && <>
                  <button onClick={() => act.direction(it, "IN")}>Mark In</button>
                  <button onClick={() => act.direction(it, "OUT")}>Mark Out</button>
                </>}
                {excluded
                  ? <button onClick={() => act.restore(it)}>Restore</button>
                  : <>
                    {kind !== "needs" && <button className="secondary" onClick={() => act.direction(it, it.direction === "IN" ? "OUT" : "IN")}>Flip to {it.direction === "IN" ? "Out" : "In"}</button>}
                    {kind !== "needs" && <button className="secondary" onClick={() => act.exclude(it)}>Exclude</button>}
                  </>}
                <DocLink it={it} />
                {!excluded && needsFx(it) && <FxEditor it={it} onSave={(r) => act.fx(it, r)} />}
              </td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

/** Processing / Failed / Skipped: file + reason + actions. */
export function MiscTable({ items, kind, act }: { items: PackItem[]; kind: "processing" | "failed" | "skipped"; act: RowActions }) {
  const reasonHead = kind === "skipped" ? "Why skipped" : kind === "failed" ? "Error" : "Status";
  return (
    <table className="pack-table">
      <thead><tr><th>File</th><th>Party</th><th>Invoice no</th><th>{reasonHead}</th><th>Source</th><th>Actions</th></tr></thead>
      <tbody>
        {items.map((it) => (
          <tr key={it.id} data-testid={`pack-row-${it.id}`}>
            <td>{it.filename || `Document ${it.documentId ?? it.id}`}</td>
            <td><Party it={it} /></td>
            <td>{it.invoiceNo || "—"}</td>
            <td>
              {kind === "processing" && <span className="muted">Reading the document…</span>}
              {kind === "skipped" && <span>{it.skipReason || "Not an invoice"}</span>}
              {kind === "failed" && <span className="err">{it.skipReason || it.excludeReason || it.flags?.map((f) => f.message || f.code).join("; ") || "Extraction failed"}</span>}
            </td>
            <td><Sources sources={it.sources} /></td>
            <td className="pack-actions">
              {kind === "skipped" && <button onClick={() => act.include(it)}>This is an invoice</button>}
              {kind === "failed" && <button onClick={() => act.retry(it)}>Retry</button>}
              <DocLink it={it} />
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}
