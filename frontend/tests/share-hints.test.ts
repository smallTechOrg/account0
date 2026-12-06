import { test } from "node:test";
import assert from "node:assert/strict";
import {
  browserFromUA, linkStatusLabel, linkStatusKind, isValidShareDays, shareCreateBody, accessActionLabel, accessCountText,
  formatLocalTime, shareUrl, hintKindLabel, dismissedText, parseMatchNames, expectedDocBody, hintUrl, isPublicCaPath,
  caUrl, caDocumentHref, gstPaise, caOutcome, stubInfo, SHARE_DAYS_DEFAULT,
} from "../lib/gstpack.ts";

const CHROME_MAC = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
const SAFARI_IOS = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1";
const EDGE_WIN = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0";
const FIREFOX_LINUX = "Mozilla/5.0 (X11; Linux x86_64; rv:133.0) Gecko/20100101 Firefox/133.0";
const CHROME_ANDROID = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
const SAFARI_MAC = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_5) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Safari/605.1.15";

test("browserFromUA names common browsers and operating systems", () => {
  assert.equal(browserFromUA(CHROME_MAC), "Chrome on macOS");
  assert.equal(browserFromUA(SAFARI_IOS), "Safari on iOS");
  assert.equal(browserFromUA(EDGE_WIN), "Edge on Windows");
  assert.equal(browserFromUA(FIREFOX_LINUX), "Firefox on Linux");
  assert.equal(browserFromUA(CHROME_ANDROID), "Chrome on Android");
  assert.equal(browserFromUA(SAFARI_MAC), "Safari on macOS");
});

test("browserFromUA handles scripts, empty and unknown agents", () => {
  assert.equal(browserFromUA("curl/8.7.1"), "curl");
  assert.equal(browserFromUA("python-requests/2.32.3"), "Python script");
  assert.equal(browserFromUA("Googlebot/2.1 (+http://www.google.com/bot.html)"), "Bot");
  assert.equal(browserFromUA(""), "Unknown browser");
  assert.equal(browserFromUA(null), "Unknown browser");
  assert.equal(browserFromUA("SomethingWeird/1.0"), "Other client");
});

test("link status label and pill colour", () => {
  assert.equal(linkStatusLabel("ACTIVE"), "Active");
  assert.equal(linkStatusLabel("EXPIRED"), "Expired");
  assert.equal(linkStatusLabel("REVOKED"), "Revoked");
  assert.equal(linkStatusLabel(null), "—");
  assert.equal(linkStatusKind("ACTIVE"), "ok");
  assert.equal(linkStatusKind("EXPIRED"), "warn");
  assert.equal(linkStatusKind("REVOKED"), "bad");
  assert.equal(linkStatusKind("OTHER"), "");
});

test("expiry days: whole days 1..90 only", () => {
  assert.equal(SHARE_DAYS_DEFAULT, 30);
  for (const ok of ["1", "30", "90", " 7 ", 45]) assert.equal(isValidShareDays(ok), true, String(ok));
  for (const bad of ["0", "91", "-1", "1.5", "", "abc", "1e2"]) assert.equal(isValidShareDays(bad), false, bad);
});

test("shareCreateBody trims label and omits a blank one", () => {
  assert.deepEqual(shareCreateBody("  Ravi CA  ", "14"), { label: "Ravi CA", expiresInDays: 14 });
  assert.deepEqual(shareCreateBody("   ", 30), { expiresInDays: 30 });
});

test("access labels and counts", () => {
  assert.equal(accessActionLabel("VIEW"), "Viewed the month");
  assert.equal(accessActionLabel("DOWNLOAD"), "Downloaded the ZIP");
  assert.equal(accessActionLabel("DOCUMENT"), "Opened a PDF");
  assert.equal(accessActionLabel(null), "—");
  assert.equal(accessCountText(0), "Not opened yet");
  assert.equal(accessCountText(1), "1 access");
  assert.equal(accessCountText(3), "3 accesses");
});

test("formatLocalTime renders in the given zone and passes junk through", () => {
  const s = formatLocalTime("2026-12-06T09:34:00Z", "Asia/Kolkata");
  assert.match(s, /6 Dec 2026/);
  assert.match(s, /3:04/);
  assert.equal(formatLocalTime("not a date"), "not a date");
  assert.equal(formatLocalTime(null), "—");
});

test("share and hint URLs encode path parts", () => {
  assert.equal(shareUrl.list("2026-11"), "/api/gst-pack/2026-11/share-links");
  assert.equal(shareUrl.create("2026-11"), "/api/gst-pack/2026-11/share-links");
  assert.equal(shareUrl.revoke(7), "/api/gst-pack/share-links/7/revoke");
  assert.equal(hintUrl.dismiss("2026-11", "series:inv-:0043-0043"), "/api/gst-pack/2026-11/hints/series%3Ainv-%3A0043-0043/dismiss");
  assert.equal(hintUrl.expectedDocs(), "/api/gst-pack/expected-docs");
  assert.equal(hintUrl.expectedDocEnabled("google-cloud"), "/api/gst-pack/expected-docs/google-cloud/enabled");
  assert.equal(hintUrl.expectedDoc("custom-3"), "/api/gst-pack/expected-docs/custom-3");
});

test("hint kind labels and dismissed note", () => {
  assert.equal(hintKindLabel("SERIES_GAP"), "Invoice number gap");
  assert.equal(hintKindLabel("RECURRING_VENDOR"), "Regular vendor");
  assert.equal(hintKindLabel("SOMETHING_NEW"), "Hint");
  assert.equal(dismissedText(0), null);
  assert.equal(dismissedText(undefined), null);
  assert.equal(dismissedText(1), "1 dismissed hint hidden");
  assert.equal(dismissedText(4), "4 dismissed hints hidden");
});

test("parseMatchNames splits, trims and drops blanks/repeats", () => {
  assert.deepEqual(parseMatchNames("Google Cloud India, Google Cloud ,, google cloud"), ["Google Cloud India", "Google Cloud"]);
  assert.deepEqual(parseMatchNames("  ,  "), []);
});

test("expectedDocBody validates label and names", () => {
  assert.deepEqual(expectedDocBody(" AWS ", "Amazon Web Services, AWS India", ""), { label: "AWS", matchNames: ["Amazon Web Services", "AWS India"] });
  assert.deepEqual(expectedDocBody("Rent", "Landlord", "Rent receipt for {month}"), { label: "Rent", matchNames: ["Landlord"], hintText: "Rent receipt for {month}" });
  assert.equal(expectedDocBody("", "X", ""), null);
  assert.equal(expectedDocBody("Label", " , ", ""), null);
});

test("isPublicCaPath matches only /ca and /ca/*", () => {
  assert.equal(isPublicCaPath("/ca/abc"), true);
  assert.equal(isPublicCaPath("/ca"), true);
  assert.equal(isPublicCaPath("/calendar"), false);
  assert.equal(isPublicCaPath("/gst-pack"), false);
  assert.equal(isPublicCaPath(null), false);
});

test("CA URLs and document links", () => {
  assert.equal(caUrl.view("ab_c-1"), "/api/ca/ab_c-1");
  assert.equal(caUrl.zip("ab_c-1"), "/api/ca/ab_c-1/zip");
  assert.equal(caUrl.view("a/b"), "/api/ca/a%2Fb");
  assert.equal(caDocumentHref("/api/ca/tok/items/4/document"), "/api/ca/tok/items/4/document");
  assert.equal(caDocumentHref("https://evil.example/x"), null);
  assert.equal(caDocumentHref("javascript:alert(1)"), null);
  assert.equal(caDocumentHref(null), null);
});

test("gstPaise sums tax components; null when none known", () => {
  assert.equal(gstPaise({ cgstPaise: 900, sgstPaise: 900, igstPaise: 0, cessPaise: null }), 1800);
  assert.equal(gstPaise({ cgstPaise: null, sgstPaise: null, igstPaise: null, cessPaise: null }), null);
});

test("caOutcome maps statuses to the CA page states", () => {
  assert.deepEqual(caOutcome(200, {}), { kind: "ok" });
  assert.deepEqual(caOutcome(410, { error: "expired", company: "Acme Analytics Pvt Ltd" }),
    { kind: "expired", message: "This link has expired — ask Acme Analytics Pvt Ltd for a new one" });
  assert.deepEqual(caOutcome(410, { error: "expired", company: null }), { kind: "expired", message: "This link has expired — ask the sender for a new one" });
  assert.deepEqual(caOutcome(404, { error: "not found" }), { kind: "invalid", message: "This link is not valid" });
  assert.equal(caOutcome(429, { error: "Too many requests" }).kind, "error");
  assert.equal(caOutcome(500, { error: "boom" }).kind, "error");
  assert.equal((caOutcome(500, { error: "boom" }) as any).message, "boom");
  assert.equal(caOutcome(0, null).kind, "error");
});

test("stubInfo treats the P16 server's plain false as not-a-stub", () => {
  assert.equal(stubInfo({ stubs: { collect: false, share: false, hints: false } }, "share").stub, false);
  assert.equal(stubInfo({ stubs: { share: false } }, "share").label, "Share with CA");
});
