// GST portal CAPTURE session (read-only, local only).
//
// Opens a visible Chromium window on the GST portal login page. YOU log in (username, password,
// captcha, OTP); nothing is typed or solved by this script and no credentials are stored.
// While you click around, it saves - locally, under data/gst-portal/captures/ (gitignored):
//   * each portal page you visit: URL, title, HTML, screenshot
//   * JSON responses the portal's own pages load (this is the data shown on screen)
// It never saves request bodies (which carry your password/OTP), cookies or auth/captcha responses,
// and it never clicks, submits, files or pays anything. Close the window to finish.
//
// Run from the repo root:  node scripts/gst-portal/capture.mjs
import { chromium } from "../../frontend/node_modules/playwright-core/index.mjs";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../..");
const BASE = path.join(ROOT, "data", "gst-portal");
const stamp = new Date().toISOString().replace(/[:.]/g, "-");
const OUT = path.join(BASE, "captures", stamp);
fs.mkdirSync(path.join(OUT, "pages"), { recursive: true });
fs.mkdirSync(path.join(OUT, "json"), { recursive: true });

function chromePath() {
  const cache = path.join(os.homedir(), "Library", "Caches", "ms-playwright");
  for (const d of fs.readdirSync(cache).filter((d) => /^chromium-\d+$/.test(d)).sort().reverse()) {
    for (const sub of fs.readdirSync(path.join(cache, d))) {
      const p = path.join(cache, d, sub, "Google Chrome for Testing.app", "Contents", "MacOS", "Google Chrome for Testing");
      if (fs.existsSync(p)) return p;
    }
  }
  throw new Error("No cached Chromium found under " + cache);
}

// Never persist anything from login / OTP / captcha / token endpoints.
const SENSITIVE = /login|logout|otp|captcha|auth\/api\/(user|token)|token|session|password|esign|evc/i;
const onPortal = (u) => { try { return /(^|\.)gst\.gov\.in$/i.test(new URL(u).hostname); } catch { return false; } };
const slug = (u) => { const x = new URL(u); return (x.hostname.split(".")[0] + x.pathname).replace(/[^a-z0-9]+/gi, "_").slice(0, 90); };

const ctx = await chromium.launchPersistentContext(path.join(BASE, "profile"), {
  executablePath: chromePath(), headless: false, viewport: null, acceptDownloads: true,
});
let n = 0, j = 0;
const index = [];

ctx.on("response", async (res) => {
  try {
    const url = res.url();
    if (!onPortal(url) || SENSITIVE.test(url)) return;
    if (!/json/i.test(res.headers()["content-type"] || "")) return;
    const body = await res.text();
    if (!body || body.length > 5_000_000) return;
    const file = `json/${String(++j).padStart(3, "0")}-${slug(url)}.json`;
    fs.writeFileSync(path.join(OUT, file), body);
    index.push({ kind: "json", url: url.split("?")[0], status: res.status(), file });
  } catch { /* page navigated away mid-read; ignore */ }
});

async function capturePage(page) {
  try {
    const url = page.url();
    if (!onPortal(url) || SENSITIVE.test(new URL(url).pathname)) return;
    await page.waitForLoadState("networkidle", { timeout: 15000 }).catch(() => {});
    const base = `pages/${String(++n).padStart(3, "0")}-${slug(url)}`;
    fs.writeFileSync(path.join(OUT, base + ".html"), await page.content());
    await page.screenshot({ path: path.join(OUT, base + ".png"), fullPage: true }).catch(() => {});
    index.push({ kind: "page", url: url.split("?")[0], title: await page.title(), file: base + ".html" });
    console.log(`  captured page ${n}: ${await page.title()}  (${url.split("?")[0]})`);
  } catch { /* ignore */ }
}

function watch(page) {
  page.on("framenavigated", (f) => { if (f === page.mainFrame()) setTimeout(() => capturePage(page), 1500); });
  page.on("download", async (d) => {
    const name = d.suggestedFilename().replace(/[^a-z0-9._-]+/gi, "_");
    await d.saveAs(path.join(OUT, "downloads", name)).catch(() => {});
    index.push({ kind: "download", file: "downloads/" + name });
    console.log("  saved download: " + name);
  });
}
fs.mkdirSync(path.join(OUT, "downloads"), { recursive: true });
ctx.on("page", watch);
const page = ctx.pages()[0] || (await ctx.newPage());
watch(page);

console.log(`
GST portal capture session - read-only. Saving to: ${OUT}

  1. Log in yourself in the browser window (username, password, captcha, OTP).
  2. Then visit, for the last few months:
       a. Services > Returns > Track Return Status   (search by Financial Year)
       b. Services > Returns > Returns Dashboard > a filed GSTR-3B > View / Download (PDF)
       c. Services > Payments > Challan History       (or Track Payment Status)
       d. Services > Ledgers > Electronic Cash Ledger  (pick a date range)
  3. Close the browser window when done.
`);
await page.goto("https://services.gst.gov.in/services/login").catch(() => {});
await new Promise((r) => ctx.on("close", r));
fs.writeFileSync(path.join(OUT, "index.json"), JSON.stringify(index, null, 2));
console.log(`\nDone: ${n} pages, ${j} JSON responses, ${index.filter((x) => x.kind === "download").length} downloads -> ${OUT}`);
