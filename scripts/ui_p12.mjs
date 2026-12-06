// P12 browser check of the GST month pack page (headless Chromium via playwright-core from frontend/node_modules).
// Usage: node scripts/ui_p12.mjs <uiBase> <repoRoot>
// Runs after gate_p12.py: fixture 5 was flipped to Out, fixture 1 excluded and restored. Expected values come from the
// API through the UI origin (Next rewrites /api to the gate backend), so the page is compared with the month view.
import { createRequire } from "node:module";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const [UI, ROOT] = process.argv.slice(2);
if (!UI || !ROOT) { console.error("usage: node scripts/ui_p12.mjs <uiBase> <repoRoot>"); process.exit(2); }
const require = createRequire(path.join(ROOT, "frontend", "package.json"));
const { chromium } = require("playwright-core");
const EXP = JSON.parse(fs.readFileSync(path.join(ROOT, "fixtures", "gst-pack", "expected.json"), "utf8"));
const FX = Object.fromEntries(EXP.fixtures.map((f) => [f.id, f]));
const PERIOD = EXP.uploadPeriod;
const SHOTS = process.env.GATE_DATA || "/private/tmp/claude-502/s/757524771107/scratchpad";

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
const normNo = (s) => String(s ?? "").toUpperCase().replace(/[^A-Z0-9]/g, "");
const squash = (s) => String(s ?? "").replace(/\s+/g, " ").trim();
const row = (rows, id) => rows.find((r) => normNo(r.invoiceNo) === normNo(FX[id].invoiceNo)) || rows.find((r) => r.filename === FX[id].file);
const pass = (m) => console.log("PASS: UI " + m);

const browser = await chromium.launch({ executablePath: chromePath(), headless: true });
const page = await browser.newPage({ viewport: { width: 1440, height: 1100 } });
const pageErrors = [];
page.on("pageerror", (e) => pageErrors.push(String(e)));
page.setDefaultTimeout(30000);
try {
  const res = await page.request.get(`${UI}/api/gst-pack/${PERIOD}`);
  assert.equal(res.status(), 200, "month view through the UI proxy");
  const view = await res.json();
  pass(`proxy serves /api/gst-pack/${PERIOD}`);

  await page.goto(`${UI}/gst-pack?period=${PERIOD}`);
  const sectionIn = page.locator("[data-testid=section-in]");
  await sectionIn.waitFor();
  pass("month page rendered (section-in)");

  // party names as the API returns them: In = fixtures 1, 2, 4; Out = 6, 7 and the flipped 5
  const inText = squash(await sectionIn.innerText());
  for (const id of [1, 2, 4]) {
    const r = row(view.in, id);
    assert.ok(r, `fixture ${id} in the API In list`);
    assert.ok(inText.includes(squash(r.party)), `In section shows party "${r.party}" (fixture ${id})`);
    pass(`In shows "${r.party}"`);
  }
  const bodyText = () => page.locator("body").innerText().then(squash);
  let body = await bodyText();
  for (const id of [6, 7, 5]) {
    const r = row(view.out, id);
    assert.ok(r, `fixture ${id} in the API Out list`);
    assert.ok(body.includes(squash(r.party)), `page shows Out party "${r.party}" (fixture ${id})`);
    pass(`Out shows "${r.party}"`);
  }

  const wantTotal = inr(view.totals.in.totalPaise);
  const inTotal = squash(await page.locator("[data-testid=in-total]").first().innerText());
  assert.ok(inTotal === wantTotal || inTotal.includes(wantTotal), `in-total "${inTotal}" should be "${wantTotal}"`);
  pass(`In total ${wantTotal}`);

  // skipped proforma with its reason (expand the section if it is collapsed)
  const skipped = view.skipped.find((r) => r.filename === FX[8].file) || view.skipped[0];
  assert.ok(skipped && skipped.skipReason, "API lists the proforma under skipped with a reason");
  await page.getByText("Skipped (not invoices)", { exact: false }).first().waitFor();
  body = await bodyText();
  if (!body.includes(squash(skipped.skipReason))) {
    await page.getByText("Skipped (not invoices)", { exact: false }).first().click();
    await page.waitForTimeout(500);
    body = await bodyText();
  }
  assert.ok(body.includes(squash(skipped.skipReason)), `skip reason visible: "${skipped.skipReason}"`);
  pass(`"Skipped (not invoices)" shows the proforma reason`);

  // Collect month is real since P14: the panel is shown; in local mode the button is disabled with a reason
  await page.locator("[data-testid=collect-panel]").first().waitFor({ state: "visible" });
  const collectBtn = page.locator("[data-testid=collect-button]").first();
  if (await collectBtn.isDisabled()) {
    const reason = page.locator("[data-testid=collect-disabled-reason]").first();
    await reason.waitFor({ state: "visible" });
    pass(`collect panel visible, button disabled with reason "${squash(await reason.innerText())}"`);
  } else {
    pass("collect panel visible, Collect month enabled");
  }

  // Share with CA and Gap hints are real since P16: the panels replace the old "Coming in P16" stubs
  for (const id of ["share-panel", "hints-panel"]) {
    await page.locator(`[data-testid=${id}]`).first().waitFor({ state: "visible" });
    pass(`${id} visible`);
  }
  await page.locator("[data-testid=share-create]").first().waitFor({ state: "visible" });
  pass("share-create button visible");
  for (const id of ["stub-share", "stub-hints"]) {
    assert.equal(await page.locator(`[data-testid=${id}]`).count(), 0, `${id} no longer rendered`);
    pass(`${id} absent`);
  }
  body = await bodyText();
  assert.ok(!body.includes("Coming in P16"), 'no "Coming in P16" label left on the page');
  pass('no "Coming in P16" label on the page');
  assert.deepEqual(pageErrors, [], "no uncaught page errors");
  pass("no uncaught page errors");
} catch (e) {
  const shot = path.join(SHOTS, `ui_p12-failure-${Date.now()}.png`);
  try { fs.mkdirSync(SHOTS, { recursive: true }); await page.screenshot({ path: shot, fullPage: true }); console.error("screenshot: " + shot); } catch {}
  console.error("FAIL: UI " + (e && e.message ? e.message : e));
  process.exitCode = 1;
} finally {
  await browser.close();
}
