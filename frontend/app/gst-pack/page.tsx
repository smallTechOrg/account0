"use client";
import { Suspense, useCallback, useEffect, useRef, useState } from "react";
import type { ReactNode } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import { api, jsonBody, toast } from "@/lib/api";
import { inr } from "@/lib/format";
import { Empty } from "@/lib/Empty";
import {
  UPLOAD_ACCEPT, monthCountText, monthOptions, movedAway, otherMonths, packUrl, periodLabel, periodShort,
  resolvePeriod, shiftPeriod, shouldPoll, stubInfo, uploadSummary,
} from "@/lib/gstpack";
import type { MonthCount, PackItem, PackView, UploadResult } from "@/lib/gstpack";
import { ComingBadge, ItemTable, MiscTable, StubButton } from "./components";
import { CollectPanel } from "./CollectPanel";
import type { RowActions } from "./components";

export default function GstPackPage() {
  return (
    <Suspense fallback={<p className="muted">Loading GST month pack…</p>}>
      <GstPack />
    </Suspense>
  );
}

function GstPack() {
  const params = useSearchParams();
  const router = useRouter();
  const period = resolvePeriod(params.get("period"));
  const [view, setView] = useState<PackView | null>(null);
  const [months, setMonths] = useState<MonthCount[]>([]);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(true);
  const [uploading, setUploading] = useState(false);
  const [uploaded, setUploaded] = useState<number[]>([]);
  const fileRef = useRef<HTMLInputElement>(null);

  const load = useCallback(async (quiet = false) => {
    if (!quiet) setLoading(true);
    try {
      const [v, m] = await Promise.all([api<PackView>(packUrl.view(period)), api<MonthCount[]>(packUrl.months()).catch(() => [] as MonthCount[])]);
      setView(v); setMonths(m ?? []); setError("");
    } catch (e: any) {
      setError(e.message || "Could not load the month pack");
    } finally { setLoading(false); }
  }, [period]);

  useEffect(() => { setView(null); setUploaded([]); load(); }, [load]);

  // Poll every 2 s while documents are still being read.
  const polling = shouldPoll(view);
  useEffect(() => {
    if (!polling) return;
    const t = setInterval(() => load(true), 2000);
    return () => clearInterval(t);
  }, [polling, load]);

  const go = (p: string) => router.replace(packUrl.page(p));

  const upload = async (files: FileList | null) => {
    if (!files || files.length === 0) return;
    const fd = new FormData();
    for (const f of Array.from(files)) fd.append("files", f);
    setUploading(true);
    try {
      const r = await api<UploadResult>(packUrl.upload(period), { method: "POST", body: fd });
      toast(uploadSummary(r), "info");
      setUploaded((u) => [...u, ...r.items.filter((i) => !i.duplicate).map((i) => i.id)]);
      await load(true);
    } catch { /* api() already toasted */ } finally {
      setUploading(false);
      if (fileRef.current) fileRef.current.value = "";
    }
  };

  const post = async (url: string, init: RequestInit) => {
    try { await api(url, init); } catch { /* toasted by api() */ }
    await load(true);
  };
  const act: RowActions = {
    exclude: (it) => {
      const reason = window.prompt("Exclude this row from the month? Reason (optional):", "");
      if (reason === null) return;
      post(packUrl.action(it.id, "exclude"), jsonBody("POST", reason.trim() ? { reason: reason.trim() } : {}));
    },
    restore: (it) => post(packUrl.action(it.id, "restore"), jsonBody("POST", {})),
    include: (it) => post(packUrl.action(it.id, "include"), jsonBody("POST", {})),
    direction: (it, d) => post(packUrl.action(it.id, "direction"), jsonBody("POST", { direction: d })),
    retry: (it) => post(packUrl.action(it.id, "retry"), jsonBody("POST", {})),
    fx: async (it, rate) => {
      try { await api(packUrl.action(it.id, "fx"), jsonBody("PATCH", { fxRate: rate })); toast(`FX rate ${rate} saved`, "info"); } catch { /* toasted */ }
      await load(true);
    },
  };

  const share = stubInfo(view, "share");
  const hints = stubInfo(view, "hints");
  const others = otherMonths(months, period);
  const moved = view && !polling ? movedAway(uploaded, view) : [];

  return (
    <>
      <h1>GST month pack — {periodLabel(period)}</h1>

      <div className="card pack-head">
        <div className="row">
          <button className="secondary" data-testid="month-prev" onClick={() => go(shiftPeriod(period, -1))} aria-label="Previous month">‹ Prev</button>
          <select data-testid="month-select" value={period} onChange={(e) => go(e.target.value)} aria-label="Month">
            {monthOptions(months, period).map((p) => <option key={p} value={p}>{periodLabel(p)}</option>)}
          </select>
          <button className="secondary" data-testid="month-next" onClick={() => go(shiftPeriod(period, 1))} aria-label="Next month">Next ›</button>
          <div className="pack-company" data-testid="company">
            {view?.company?.legalName ? <><b>{view.company.legalName}</b>{view.company.gstin && <span className="muted"> · GSTIN {view.company.gstin}</span>}</> : <span className="muted">No company profile yet</span>}
          </div>
        </div>
        {view && !view.profileSet && (
          <div className="assumed pack-profile" data-testid="profile-missing">
            <a href="/company">Set your company profile so In/Out can be decided</a> — without your GSTIN and legal name, uploaded invoices land in “Needs direction”.
          </div>
        )}
        <div className="row pack-actions-bar">
          <label className="btn pack-upload" aria-disabled={uploading}>
            {uploading ? "Uploading…" : "Upload invoices"}
            <input ref={fileRef} data-testid="upload-input" type="file" multiple accept={UPLOAD_ACCEPT} disabled={uploading} onChange={(e) => upload(e.target.files)} hidden />
          </label>
          <a className="btn secondary" data-testid="download-zip" href={packUrl.zip(period)}>Download ZIP</a>
          <StubButton testid="stub-share" stub={share} />
        </div>
        <div className="muted pack-small">PDF, PNG, JPG or WEBP, many at once. Each invoice is filed under its invoice date’s month; duplicates are merged into one row.</div>
        <CollectPanel period={period} latest={view && view.period === period ? view.latestCollection ?? null : null} reload={load} />
      </div>

      {error && (
        <div className="card err" data-testid="pack-error">
          Could not load the month pack: {error} <button className="secondary" onClick={() => load()}>Try again</button>
        </div>
      )}
      {loading && !view && !error && <p className="muted" data-testid="pack-loading">Loading {periodLabel(period)}…</p>}

      {moved.length > 0 && (
        <div className="assumed pack-note" data-testid="upload-note">
          {moved.length} uploaded file{moved.length === 1 ? " is" : "s are"} not in {periodLabel(period)}: filed under another month by the invoice date (or merged into an existing row). See “Other months” below.
        </div>
      )}

      {view && <PackBody view={view} act={act} />}

      <div className="stub pack-hints" data-testid="stub-hints" title="Not built yet">
        <b>{hints.label}</b> <ComingBadge comingIn={hints.comingIn} />
        <div>Not built yet: will point out recurring vendors with no invoice this month and gaps in your sales invoice numbers.</div>
      </div>

      <h2>Other months</h2>
      {others.length === 0
        ? <p className="muted" data-testid="other-months">No invoices filed under other months.</p>
        : <div className="pack-months" data-testid="other-months">
          {others.map((m) => (
            <a key={m.period} href={packUrl.page(m.period)} className="pack-month" onClick={(e) => { e.preventDefault(); go(m.period); }}>
              <b>{periodShort(m.period)}</b> <span className="muted">{monthCountText(m)}</span>
            </a>
          ))}
        </div>}
    </>
  );
}

function Section({ name, title, items, children, emptyText }: { name: string; title: string; items: PackItem[]; children: ReactNode; emptyText: string }) {
  return (
    <section data-testid={`section-${name}`} className="pack-section">
      <h2>{title} <span className="muted pack-small">({items.length})</span></h2>
      <Empty show={items.length === 0}>{emptyText}</Empty>
      {items.length > 0 && children}
    </section>
  );
}

function PackBody({ view, act }: { view: PackView; act: RowActions }) {
  const t = view.totals;
  const g = view.gstSummary;
  const total = view.in.length + view.out.length + view.needsDirection.length + view.skipped.length + view.processing.length + view.failed.length;
  return (
    <>
      <div className="pack-cards">
        <div className="card pack-card"><div className="muted">In total ({t.in.count})</div><div className="pack-big" data-testid="in-total">{inr(t.in.totalPaise)}</div><div className="muted pack-small">taxable {inr(t.in.taxablePaise)}</div></div>
        <div className="card pack-card"><div className="muted">Out total ({t.out.count})</div><div className="pack-big" data-testid="out-total">{inr(t.out.totalPaise)}</div><div className="muted pack-small">taxable {inr(t.out.taxablePaise)}</div></div>
        <div className="card pack-card"><div className="muted">GST paid (In)</div><div className="pack-big" data-testid="gst-paid">{inr(g.paidPaise)}</div></div>
        <div className="card pack-card"><div className="muted">GST collected (Out)</div><div className="pack-big" data-testid="gst-collected">{inr(g.collectedPaise)}</div></div>
        <div className="card pack-card"><div className="muted">Difference</div><div className="pack-big" data-testid="gst-difference">{inr(g.differencePaise)}</div><div className="muted pack-small">indicative — not your GSTR-3B</div></div>
        <div className="card pack-card" data-testid="rcm-summary"><div className="muted">RCM rows</div><div className="pack-big">{g.rcm.count}</div><div className="muted pack-small">{inr(g.rcm.inrValuePaise)} · RCM tax not included</div></div>
        <div className="card pack-card" data-testid="missing-inr"><div className="muted">INR value needed</div><div className="pack-big">{g.missingInr.count}</div><div className="muted pack-small">not in the INR totals until an FX rate is entered</div></div>
        <div className="card pack-card" data-testid="needs-direction-count"><div className="muted">Needs direction</div><div className="pack-big">{g.needsDirection.count}</div><div className="muted pack-small">not in totals or the ZIP</div></div>
      </div>

      {total === 0 && <Empty show>No invoices in {periodLabel(view.period)} yet. Use <b>Upload invoices</b> to add this month’s purchase and sales invoices.</Empty>}

      <Section name="processing" title="Processing" items={view.processing} emptyText="Nothing being read right now.">
        <MiscTable items={view.processing} kind="processing" act={act} />
      </Section>
      <Section name="needs-direction" title="Needs direction" items={view.needsDirection} emptyText="Every row has a direction.">
        <p className="muted">Account0 could not tell whether these are purchases or sales. Pick one — they stay out of the totals and the ZIP until you do.</p>
        <ItemTable items={view.needsDirection} kind="needs" act={act} />
      </Section>
      <Section name="in" title="In (purchases)" items={view.in} emptyText="No purchase invoices this month.">
        <ItemTable items={view.in} kind="in" act={act} />
      </Section>
      <Section name="out" title="Out (sales)" items={view.out} emptyText="No sales invoices this month.">
        <ItemTable items={view.out} kind="out" act={act} />
      </Section>
      <Section name="failed" title="Failed" items={view.failed} emptyText="No failed documents.">
        <MiscTable items={view.failed} kind="failed" act={act} />
      </Section>
      <Section name="skipped" title="Skipped (not invoices)" items={view.skipped} emptyText="Nothing skipped.">
        <MiscTable items={view.skipped} kind="skipped" act={act} />
      </Section>
    </>
  );
}
