// P14 browser check of the Collect month panel (headless Chromium via playwright-core from frontend/node_modules).
// Usage: node scripts/ui_p14.mjs <uiBase> <repoRoot> <p14Dir>
// Runs after `gate_p14.py flow`: the signed-in session cookie is in <p14Dir>/session.cookie and the last (UI-triggered)
// run in <p14Dir>/ui_run.json. Asserts the panel on /gst-pack?period=2026-11 shows that run's status and counters, and
// that Gmail rows show their mailbox and link to the email.
import { createRequire } from "node:module";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const [UI, ROOT, P14] = process.argv.slice(2);
if (!UI || !ROOT || !P14) { console.error("usage: node scripts/ui_p14.mjs <uiBase> <repoRoot> <p14Dir>"); process.exit(2); }
const require = createRequire(path.join(ROOT, "frontend", "package.json"));
const { chromium } = require("playwright-core");
const EXP = JSON.parse(fs.readFileSync(path.join(ROOT, "fixtures", "gst-pack", "gmail", "expected.json"), "utf8"));
const RUN = JSON.parse(fs.readFileSync(path.join(P14, "ui_run.json"), "utf8"));
const COOKIE = fs.readFileSync(path.join(P14, "session.cookie"), "utf8").trim();
const PERIOD = EXP.period;
const pass = (m) => console.log("PASS: UI " + m);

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
  return undefined;
}

const browser = await chromium.launch({ executablePath: chromePath(), headless: true });
const ctx = await browser.newContext({ viewport: { width: 1440, height: 1100 } });
const host = new URL(UI).hostname;
await ctx.addCookies([{ name: "account0_session", value: COOKIE, domain: host, path: "/", httpOnly: true, sameSite: "Lax" }]);
const page = await ctx.newPage();
const pageErrors = [];
page.on("pageerror", (e) => pageErrors.push(String(e)));
page.setDefaultTimeout(30000);
try {
  const me = await (await page.request.get(`${UI}/api/auth/me`)).json();
  assert.equal(me.signedIn, true, "signed in through the UI proxy");
  pass(`/api/auth/me through the UI: ${me.email} (${me.role}, tenant ${me.tenant})`);

  await page.goto(`${UI}/gst-pack?period=${PERIOD}`);
  const panel = page.locator("[data-testid=collect-panel]");
  await panel.waitFor();
  const button = page.locator("[data-testid=collect-button]");
  assert.equal(await button.isEnabled(), true, "Collect month button enabled for a signed-in editor");
  pass("collect panel rendered, Collect month enabled");

  const progress = page.locator("[data-testid=collect-progress]");
  await progress.waitFor();
  assert.equal(await progress.getAttribute("data-run-id"), String(RUN.id), "panel shows the latest run");
  assert.equal(await page.locator("[data-testid=collect-status]").getAttribute("data-status"), "DONE");
  pass(`panel shows run ${RUN.id} DONE`);
  const want = {
    "collect-mailboxes": RUN.mailboxesSearched, "collect-emails": RUN.emailsFound, "collect-fetched": RUN.docsFetched,
    "collect-invoices": RUN.invoicesExtracted, "collect-skipped": RUN.skippedNonInvoice,
    "collect-duplicates": RUN.duplicates, "collect-failed": RUN.failed,
  };
  for (const [tid, v] of Object.entries(want)) {
    const el = page.locator(`[data-testid=${tid}]`);
    assert.equal(Number(await el.getAttribute("data-value")), v, `${tid} = ${v}`);
  }
  const counters = (await page.locator("[data-testid=collect-counters]").innerText()).replace(/\s+/g, " ").trim();
  assert.ok(counters.includes(`Mailboxes ${RUN.mailboxesSearched}/${RUN.mailboxesTotal}`), counters);
  pass(`counters "${counters}" = run JSON`);
  if (RUN.docsSkippedKnown > 0) {
    const extra = await page.locator("[data-testid=collect-extra]").innerText();
    assert.ok(extra.includes(`Already collected ${RUN.docsSkippedKnown}`), extra);
    pass(`"${extra}"`);
  }

  if ((RUN.docsUpgraded || 0) > 0) {
    const up = page.locator("[data-testid=collect-upgraded]");
    assert.equal((await up.innerText()).trim(), `Upgraded to vendor PDF: ${RUN.docsUpgraded}`);
    pass(`"Upgraded to vendor PDF: ${RUN.docsUpgraded}"`);
  }

  // Gmail sources: mailbox shown, link opens the email
  const body = await page.locator("body").innerText();
  for (const mb of ["tools@acme.test", "admin@acme.test"]) {
    assert.ok(body.includes(mb), `page mentions ${mb}`);
  }
  pass("rows show both mailboxes");
  if ((RUN.docsUpgraded || 0) > 0) {
    const label = `Gmail · ${EXP.hostedReceipt.mailbox} · vendor PDF (${EXP.hostedReceipt.link_host})`;
    assert.ok(body.includes(label), `page shows "${label}"`);
    pass(`upgraded receipt row shows "${label}"`);
  }
  const links = await page.locator("a[href^='https://mail.google.com/']").evaluateAll((as) => as.map((a) => a.getAttribute("href")));
  // every single-source In/Out row (fixtures 1, 4, 6 and the HTML receipt) links its email; fixture 2 (two sources:
  // tools@ and the resend in admin@) links at least one of them
  const single = EXP.messages.filter((m) => m.candidate && (m.role === "html_receipt" || [1, 4, 6].includes(m.fixture)));
  const missing = single.map((m) => m.email_link).filter((l) => !links.includes(l));
  assert.deepEqual(missing, [], `email links on the page (have ${links.length})`);
  const two = EXP.messages.filter((m) => m.fixture === 2).map((m) => m.email_link);
  assert.ok(two.some((l) => links.includes(l)), "fixture 2 links one of its emails");
  pass(`${single.length + 1} rows link their email`);
  const shot = path.join(P14, "ui_p14.png");
  await page.screenshot({ path: shot, fullPage: true });
  assert.deepEqual(pageErrors, [], "no page errors");
  pass(`no page errors (screenshot ${shot})`);
} finally {
  await browser.close();
}
