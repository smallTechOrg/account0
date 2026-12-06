// P16 browser check: the public CA page /ca/[token] and the owner's Share/Hints panels on /gst-pack
// (headless Chromium via playwright-core from frontend/node_modules).
// Usage: node scripts/ui_p16.mjs <uiBase> <repoRoot> <tokensFile>
// Runs after gate_p16.py (main + expiry): tokensFile holds token30 (active), tokenRevoked; the November series hint was
// dismissed, so the November hints panel shows the Cloudly hint and "1 dismissed". Expected figures come from the
// owner's month view through the UI origin (Next rewrites /api to the gate backend).
import { createRequire } from "node:module";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const [UI, ROOT, TOKENS] = process.argv.slice(2);
if (!UI || !ROOT || !TOKENS) { console.error("usage: node scripts/ui_p16.mjs <uiBase> <repoRoot> <tokensFile>"); process.exit(2); }
const require = createRequire(path.join(ROOT, "frontend", "package.json"));
const { chromium } = require("playwright-core");
const T = JSON.parse(fs.readFileSync(TOKENS, "utf8"));
const SHOTS = process.env.GATE_DATA || os.tmpdir();
const CLOUDLY_HINT = "No invoice from Cloudly Software Pvt Ltd this month (seen Aug, Sep, Oct)";

function chromePath() {
  if (process.env.PLAYWRIGHT_CHROMIUM) return process.env.PLAYWRIGHT_CHROMIUM;
  const base = path.join(os.homedir(), "Library/Caches/ms-playwright");
  for (const d of fs.existsSync(base) ? fs.readdirSync(base).sort().reverse() : []) {
    if (!d.startsWith("chromium_headless_shell")) continue;
    for (const sub of fs.readdirSync(path.join(base, d))) {
      const p = path.join(base, d, sub, "chrome-headless-shell");
      if (fs.existsSync(p)) return p;
    }
  }
  return undefined; // fall back to playwright's own download
}

/** Same as frontend/lib/format.ts inr(): integer paise -> "₹1,23,456.78". */
function inr(paise) {
  if (paise === null || paise === undefined || Number.isNaN(paise)) return "—";
  const neg = paise < 0;
  const abs = Math.abs(Math.round(paise));
  const rupees = Math.floor(abs / 100).toString();
  const p = (abs % 100).toString().padStart(2, "0");
  let grouped = rupees;
  if (rupees.length > 3) {
    const last3 = rupees.slice(-3);
    const rest = rupees.slice(0, -3).replace(/\B(?=(\d{2})+(?!\d))/g, ",");
    grouped = `${rest},${last3}`;
  }
  return `${neg ? "-" : ""}₹${grouped}.${p}`;
}
const squash = (s) => String(s ?? "").replace(/\s+/g, " ").trim();
const pass = (m) => console.log("PASS: UI " + m);

const browser = await chromium.launch({ executablePath: chromePath(), headless: true });
// a fresh context = no cookies, like the CA's private window
const ctx = await browser.newContext({ viewport: { width: 1440, height: 1100 } });
const page = await ctx.newPage();
const pageErrors = [];
page.on("pageerror", (e) => pageErrors.push(String(e)));
page.setDefaultTimeout(30000);
try {
  const res = await page.request.get(`${UI}/api/gst-pack/${T.period}`);
  assert.equal(res.status(), 200, "owner month view through the UI proxy");
  const owner = await res.json();
  const wantIn = inr(owner.totals.in.totalPaise);
  pass(`proxy serves /api/gst-pack/${T.period} (In total ${wantIn})`);

  // --- the CA's page: company, In total, Download ZIP, no app chrome, no login redirect
  await page.goto(`${UI}/ca/${T.token30}`);
  const company = page.locator("[data-testid=ca-company]").first();
  await company.waitFor({ state: "visible" });
  assert.ok(!new URL(page.url()).pathname.startsWith("/login"), `CA page must not redirect to /login (at ${page.url()})`);
  const companyText = squash(await company.innerText());
  assert.ok(companyText.includes("Acme Analytics"), `ca-company "${companyText}" should contain "Acme Analytics"`);
  pass(`/ca/<token> ca-company "${companyText}"`);
  const inTotal = squash(await page.locator("[data-testid=ca-in-total]").first().innerText());
  assert.ok(inTotal === wantIn || inTotal.includes(wantIn), `ca-in-total "${inTotal}" should be "${wantIn}"`);
  pass(`ca-in-total ${wantIn}`);
  const zip = page.locator("[data-testid=ca-download-zip]").first();
  await zip.waitFor({ state: "visible" });
  const href = await zip.getAttribute("href");
  assert.ok(href && href.includes(`/api/ca/${T.token30}/zip`), `ca-download-zip href "${href}" should point at /api/ca/<token>/zip`);
  pass("ca-download-zip visible, points at /api/ca/<token>/zip");
  assert.equal(await page.locator("nav.side").count(), 0, "no app navigation (nav.side) on the CA page");
  const body = squash(await page.locator("body").innerText());
  assert.ok(!body.includes("tools@acme.test"), "CA page never shows the mailbox address");
  pass("no app nav, no mailbox address on the CA page");

  // --- a revoked link shows the expired message
  await page.goto(`${UI}/ca/${T.tokenRevoked}`);
  const expired = page.locator("[data-testid=ca-expired]").first();
  await expired.waitFor({ state: "visible" });
  const expiredText = squash(await expired.innerText());
  assert.ok(expiredText.includes("This link has expired"), `ca-expired "${expiredText}" should contain "This link has expired"`);
  assert.ok(!new URL(page.url()).pathname.startsWith("/login"), "expired CA page must not redirect to /login");
  pass(`revoked link: ca-expired "${expiredText}"`);

  // --- owner page November: hints panel with the Cloudly hint, share panel, no P16 stubs
  await page.goto(`${UI}/gst-pack?period=2026-11`);
  const hintsPanel = page.locator("[data-testid=hints-panel]").first();
  await hintsPanel.waitFor({ state: "visible" });
  const hintRows = page.locator("[data-testid=hint]");
  await hintRows.first().waitFor({ state: "visible" });
  const hintTexts = (await hintRows.allInnerTexts()).map(squash);
  assert.ok(hintTexts.some((t) => t.includes(CLOUDLY_HINT)), `a hint row should show "${CLOUDLY_HINT}"; rows: ${JSON.stringify(hintTexts)}`);
  assert.ok(!hintTexts.some((t) => t.includes("INV-0043")), `the dismissed INV-0043 hint must not show; rows: ${JSON.stringify(hintTexts)}`);
  pass(`hints-panel shows "${CLOUDLY_HINT}" (dismissed series hint hidden)`);
  await page.locator("[data-testid=hint-dismiss]").first().waitFor({ state: "visible" });
  const dismissed = squash(await page.locator("[data-testid=hints-dismissed]").first().innerText());
  assert.ok(dismissed.includes("1"), `hints-dismissed "${dismissed}" should mention 1 dismissed hint`);
  pass(`hint-dismiss button and hints-dismissed "${dismissed}"`);
  await page.locator("[data-testid=expected-docs]").first().waitFor({ state: "attached" });
  pass("expected-docs editor present");
  await page.locator("[data-testid=share-panel]").first().waitFor({ state: "visible" });
  await page.locator("[data-testid=share-create]").first().waitFor({ state: "visible" });
  pass("share-panel and share-create visible");
  for (const id of ["stub-share", "stub-hints"]) {
    assert.equal(await page.locator(`[data-testid=${id}]`).count(), 0, `${id} must be gone`);
  }
  pass("no stub-share / stub-hints");

  // --- owner page October: the share links list shows the gate's links with access counts
  await page.goto(`${UI}/gst-pack?period=${T.period}`);
  await page.locator("[data-testid=share-panel]").first().waitFor({ state: "visible" });
  const linkRows = page.locator("[data-testid=share-link]");
  await linkRows.first().waitFor({ state: "visible" });
  const n = await linkRows.count();
  assert.ok(n >= 3, `October share-link rows: ${n} (want >= 3)`);
  assert.ok((await page.locator("[data-testid=share-revoke]").count()) >= 1, "an active link has a share-revoke control");
  pass(`October share panel lists ${n} links with share-revoke`);

  assert.deepEqual(pageErrors, [], "no uncaught page errors");
  pass("no uncaught page errors");
} catch (e) {
  const shot = path.join(SHOTS, `ui_p16-failure-${Date.now()}.png`);
  try { fs.mkdirSync(SHOTS, { recursive: true }); await page.screenshot({ path: shot, fullPage: true }); console.error("screenshot: " + shot); } catch {}
  console.error("FAIL: UI " + (e && e.message ? e.message : e));
  process.exitCode = 1;
} finally {
  await browser.close();
}
