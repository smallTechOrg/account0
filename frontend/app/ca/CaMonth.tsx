"use client";
import { useCallback, useEffect, useState } from "react";
import { useParams } from "next/navigation";
import { inr } from "@/lib/format";
import { caDocumentHref, caOutcome, caUrl, docTypeLabel, formatLocalTime, gstPaise, periodLabel } from "@/lib/gstpack";
import type { CaItem, CaOutcome, CaView } from "@/lib/gstpack";

type State = { loading: true } | { loading: false; outcome: CaOutcome; view: CaView | null };

/**
 * Client half of /ca/[token]. Uses its own fetch (not lib/api's api()), so a 401 can never send the CA to /login
 * and errors render in the page instead of toasts.
 */
export function CaMonth() {
  const params = useParams<{ token: string }>();
  const token = typeof params?.token === "string" ? params.token : "";
  const [state, setState] = useState<State>({ loading: true });

  const load = useCallback(async () => {
    setState({ loading: true });
    let status = 0;
    let body: any = null;
    try {
      const res = await fetch(caUrl.view(token), { cache: "no-store", credentials: "omit", referrerPolicy: "no-referrer" });
      status = res.status;
      const text = await res.text();
      try { body = text ? JSON.parse(text) : null; } catch { body = { error: text }; }
    } catch { status = 0; }
    const outcome = caOutcome(status, body);
    setState({ loading: false, outcome, view: outcome.kind === "ok" ? (body as CaView) : null });
  }, [token]);

  useEffect(() => { if (token) load(); }, [token, load]);

  if (!token) return <CaShell><div className="card ca-message" data-testid="ca-invalid">This link is not valid</div></CaShell>;
  if (state.loading) return <CaShell><p className="muted" data-testid="ca-loading">Loading the shared month…</p></CaShell>;
  const { outcome, view } = state;
  if (outcome.kind === "expired") return <CaShell><div className="card ca-message" data-testid="ca-expired">{outcome.message}</div></CaShell>;
  if (outcome.kind === "invalid") return <CaShell><div className="card ca-message" data-testid="ca-invalid">{outcome.message}</div></CaShell>;
  if (outcome.kind === "error" || !view) {
    return (
      <CaShell>
        <div className="card ca-message err" data-testid="ca-error">
          {outcome.kind === "error" ? outcome.message : "Could not read the shared month."} <button className="secondary" onClick={load}>Try again</button>
        </div>
      </CaShell>
    );
  }
  return <CaShell><CaBody token={token} view={view} /></CaShell>;
}

function CaShell({ children }: { children: React.ReactNode }) {
  return (
    <div className="ca">
      <div className="ca-brand">Account0 <span className="muted">· shared GST month pack (read-only)</span></div>
      {children}
    </div>
  );
}

function CaBody({ token, view }: { token: string; view: CaView }) {
  const t = view.totals;
  const g = view.gstSummary;
  const company = view.company;
  return (
    <>
      <div className="card ca-head">
        <div className="ca-company" data-testid="ca-company">
          <b>{company?.legalName || "Company"}</b>
          {company?.gstin && <span className="muted"> · GSTIN {company.gstin}</span>}
        </div>
        <h1 className="ca-month" data-testid="ca-month">GST month pack — {periodLabel(view.period)}</h1>
        <div className="row ca-actions">
          <a className="btn" data-testid="ca-download-zip" href={caUrl.zip(token)} rel="noreferrer">Download ZIP</a>
          <span className="muted pack-small">
            Invoices, summary.xlsx and a README for {periodLabel(view.period)}.
            {view.link?.expiresAt && <> This link expires {formatLocalTime(view.link.expiresAt)}.</>}
          </span>
        </div>
      </div>

      <div className="pack-cards">
        <div className="card pack-card"><div className="muted">In total ({t.in.count})</div><div className="pack-big" data-testid="ca-in-total">{inr(t.in.totalPaise)}</div><div className="muted pack-small">taxable {inr(t.in.taxablePaise)}</div></div>
        <div className="card pack-card"><div className="muted">Out total ({t.out.count})</div><div className="pack-big" data-testid="ca-out-total">{inr(t.out.totalPaise)}</div><div className="muted pack-small">taxable {inr(t.out.taxablePaise)}</div></div>
        <div className="card pack-card"><div className="muted">GST paid (In)</div><div className="pack-big" data-testid="ca-gst-paid">{inr(g.paidPaise)}</div></div>
        <div className="card pack-card"><div className="muted">GST collected (Out)</div><div className="pack-big" data-testid="ca-gst-collected">{inr(g.collectedPaise)}</div></div>
        <div className="card pack-card"><div className="muted">Difference</div><div className="pack-big" data-testid="ca-gst-difference">{inr(g.differencePaise)}</div><div className="muted pack-small">indicative — not a GSTR-3B computation</div></div>
        <div className="card pack-card"><div className="muted">RCM rows</div><div className="pack-big">{g.rcm?.count ?? 0}</div><div className="muted pack-small">{inr(g.rcm?.inrValuePaise ?? 0)} · RCM tax not included</div></div>
        <div className="card pack-card"><div className="muted">INR value missing</div><div className="pack-big">{g.missingInr?.count ?? 0}</div><div className="muted pack-small">foreign-currency rows not in the INR totals</div></div>
      </div>
      <p className="muted pack-small">GST summary is indicative, computed from the invoices in this pack — it is not a return computation.</p>

      <h2>In (purchases) <span className="muted pack-small">({view.in.length})</span></h2>
      <CaTable items={view.in} empty="No purchase invoices this month." testid="ca-in" />
      <h2>Out (sales) <span className="muted pack-small">({view.out.length})</span></h2>
      <CaTable items={view.out} empty="No sales invoices this month." testid="ca-out" />
    </>
  );
}

function CaTable({ items, empty, testid }: { items: CaItem[]; empty: string; testid: string }) {
  if (items.length === 0) return <div className="empty" data-testid={`${testid}-empty`}>{empty}</div>;
  return (
    <table className="pack-table" data-testid={testid}>
      <thead>
        <tr>
          <th>Party</th><th>GSTIN</th><th>Invoice no</th><th>Date</th><th>Type</th>
          <th className="num">Taxable</th><th className="num">GST</th><th className="num">Total (INR)</th><th>Source</th><th></th>
        </tr>
      </thead>
      <tbody>
        {items.map((it) => {
          const pdf = caDocumentHref(it.documentUrl);
          const excluded = it.status === "EXCLUDED";
          return (
            <tr key={it.id} data-testid="ca-row" className={excluded ? "pack-excluded" : ""}>
              <td>{it.party || <span className="muted">—</span>}{excluded && <div className="pack-small">Excluded{it.excludeReason ? `: ${it.excludeReason}` : ""}</div>}{it.rcm && <span className="pill warn pack-badge">RCM</span>}</td>
              <td>{it.gstin || <span className="muted">—</span>}</td>
              <td>{it.invoiceNo || "—"}</td>
              <td>{it.invoiceDate || <span className="muted">undated</span>}</td>
              <td>{docTypeLabel(it.docType)}</td>
              <td className="num">{inr(it.taxablePaise)}</td>
              <td className="num">{inr(gstPaise(it))}</td>
              <td className="num">
                {it.inrKnown ? inr(it.totalPaise) : <span className="muted">—</span>}
                {it.currency && it.currency.toUpperCase() !== "INR" && it.foreignAmount && <div className="muted pack-small">{it.foreignAmount} {it.currency}{it.fxRate ? ` @ ${it.fxRate}` : ""}</div>}
              </td>
              <td>{(it.sources ?? []).map((s) => s.label).filter((v, i, a) => v && a.indexOf(v) === i).join(", ") || "—"}</td>
              <td>{pdf ? <a href={pdf} target="_blank" rel="noreferrer" data-testid="ca-pdf">PDF</a> : <span className="muted">—</span>}</td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}
