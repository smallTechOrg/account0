"use client";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, jsonBody, toast } from "@/lib/api";
import {
  SHARE_DAYS_DEFAULT, SHARE_DAYS_MAX, SHARE_DAYS_MIN, accessActionLabel, accessCountText, browserFromUA, formatLocalTime,
  isValidShareDays, linkStatusKind, linkStatusLabel, periodLabel, shareCreateBody, shareUrl,
} from "@/lib/gstpack";
import type { CreatedLink, ShareLink } from "@/lib/gstpack";

/**
 * Share the month with a CA (C20): create a read-only link (shown once), list this month's links with their
 * status, access count and access log, and revoke.
 */
export function SharePanel({ period }: { period: string }) {
  const [links, setLinks] = useState<ShareLink[] | null>(null);
  const [loadError, setLoadError] = useState("");
  const [label, setLabel] = useState("");
  const [days, setDays] = useState(String(SHARE_DAYS_DEFAULT));
  const [busy, setBusy] = useState(false);
  const [created, setCreated] = useState<CreatedLink | null>(null);
  const [copied, setCopied] = useState(false);
  const urlRef = useRef<HTMLInputElement>(null);

  const load = useCallback(async () => {
    try {
      const l = await api<ShareLink[]>(shareUrl.list(period), undefined, { quiet: true });
      setLinks(l ?? []); setLoadError("");
    } catch (e: any) {
      setLoadError(e?.message || "Could not load the share links");
    }
  }, [period]);

  useEffect(() => { setLinks(null); setCreated(null); setCopied(false); load(); }, [load]);

  const daysOk = isValidShareDays(days);

  const create = async () => {
    if (!daysOk) { toast(`Expiry must be a whole number of days from ${SHARE_DAYS_MIN} to ${SHARE_DAYS_MAX}`); return; }
    setBusy(true);
    try {
      const r = await api<CreatedLink>(shareUrl.create(period), jsonBody("POST", shareCreateBody(label, days)));
      setCreated(r); setCopied(false); setLabel("");
      await load();
    } catch { /* api() toasted */ } finally { setBusy(false); }
  };

  const copy = async () => {
    if (!created) return;
    try {
      await navigator.clipboard.writeText(created.url);
      setCopied(true);
    } catch {
      urlRef.current?.select();
      toast("Could not copy automatically — the link is selected, press Ctrl/Cmd+C", "info");
    }
  };

  const revoke = async (l: ShareLink) => {
    if (!window.confirm(`Revoke ${l.label ? `"${l.label}"` : "this link"}? Anyone using it will no longer be able to open ${periodLabel(period)}.`)) return;
    try {
      await api(shareUrl.revoke(l.id), jsonBody("POST", {}));
      toast("Link revoked", "info");
    } catch { /* toasted */ }
    await load();
  };

  return (
    <div className="share" data-testid="share-panel">
      <div className="row share-form">
        <b className="share-title">Share with CA</b>
        <span className="muted pack-small">A read-only link to {periodLabel(period)} — no sign-in needed.</span>
      </div>
      <div className="row share-form">
        <div>
          <label htmlFor="share-label">Label (optional)</label>
          <input id="share-label" data-testid="share-label" placeholder="e.g. Ravi & Co (CA)" maxLength={120} value={label} onChange={(e) => setLabel(e.target.value)} />
        </div>
        <div>
          <label htmlFor="share-days">Expires in (days)</label>
          <input id="share-days" data-testid="share-days" type="number" min={SHARE_DAYS_MIN} max={SHARE_DAYS_MAX} step={1} style={{ width: 90 }}
            value={days} onChange={(e) => setDays(e.target.value)} aria-invalid={!daysOk} />
        </div>
        <button data-testid="share-create" disabled={busy || !daysOk} onClick={create}>{busy ? "Creating…" : "Share with CA"}</button>
        {!daysOk && <span className="err pack-small">{SHARE_DAYS_MIN}–{SHARE_DAYS_MAX} days</span>}
      </div>

      {created && (
        <div className="share-created" data-testid="share-created">
          <div><b>Link created</b>{created.label ? ` for ${created.label}` : ""} — expires {formatLocalTime(created.expiresAt)}.</div>
          <div className="row share-url-row">
            <input ref={urlRef} readOnly className="share-url" value={created.url} onFocus={(e) => e.currentTarget.select()} aria-label="Share link" />
            <button onClick={copy}>{copied ? "Copied" : "Copy"}</button>
          </div>
          <code className="share-url-text" data-testid="share-url">{created.url}</code>
          <div className="share-once">Copy it now — it is not shown again. Anyone with the link can view this month until it expires or you revoke it.</div>
        </div>
      )}

      {loadError && (
        <div className="err pack-small" data-testid="share-error">
          Could not load the share links: {loadError} <button className="secondary" onClick={load}>Try again</button>
        </div>
      )}
      {!loadError && links === null && <p className="muted pack-small">Loading share links…</p>}
      {links && links.length === 0 && <p className="muted pack-small" data-testid="share-empty">No links for {periodLabel(period)} yet.</p>}
      {links && links.length > 0 && (
        <table className="pack-table share-table">
          <thead><tr><th>Label</th><th>Status</th><th>Created</th><th>Expires</th><th>Accesses</th><th></th></tr></thead>
          <tbody>
            {links.map((l) => (
              <tr key={l.id} data-testid="share-link" data-status={l.status}>
                <td>{l.label || <span className="muted">(no label)</span>}{l.createdBy && <div className="muted pack-small">by {l.createdBy}</div>}</td>
                <td><span className={`pill ${linkStatusKind(l.status)}`} data-testid="share-status">{linkStatusLabel(l.status)}</span>
                  {l.revokedAt && <div className="muted pack-small">{formatLocalTime(l.revokedAt)}</div>}</td>
                <td>{formatLocalTime(l.createdAt)}</td>
                <td>{formatLocalTime(l.expiresAt)}</td>
                <td>
                  {(l.accesses?.length ?? 0) === 0
                    ? <span className="muted" data-testid="share-accesses">{accessCountText(l.accessCount)}</span>
                    : (
                      <details data-testid="share-accesses">
                        <summary>{accessCountText(l.accessCount)}</summary>
                        <table className="share-log">
                          <thead><tr><th>Time</th><th>IP</th><th>Browser</th><th>Action</th></tr></thead>
                          <tbody>
                            {l.accesses.map((a, i) => (
                              <tr key={i}>
                                <td>{formatLocalTime(a.at)}</td>
                                <td>{a.ip || "—"}</td>
                                <td title={a.userAgent ?? undefined}>{browserFromUA(a.userAgent)}</td>
                                <td>{accessActionLabel(a.action)}</td>
                              </tr>
                            ))}
                          </tbody>
                        </table>
                        {l.accessCount > l.accesses.length && <div className="muted pack-small">Showing the latest {l.accesses.length}.</div>}
                      </details>
                    )}
                </td>
                <td className="pack-actions">
                  {l.status === "ACTIVE" && <button className="secondary" data-testid="share-revoke" onClick={() => revoke(l)}>Revoke</button>}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  );
}
