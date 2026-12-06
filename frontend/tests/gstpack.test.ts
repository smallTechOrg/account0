import { test } from "node:test";
import assert from "node:assert/strict";
import {
  currentPeriod, resolvePeriod, shiftPeriod, periodLabel, isPeriod, monthOptions, otherMonths, monthCountText,
  directionBasisLabel, periodBasisLabel, sourceLabel, sourcesSummary, needsFx, isValidFxRate, itemBadges,
  uploadSummary, movedAway, shouldPoll, stubInfo, packUrl, docTypeLabel, safeHttpUrl, gmailSourceTitle, sourceTimeLabel,
} from "../lib/gstpack.ts";
import type { PackItem, PackView, MonthCount } from "../lib/gstpack.ts";

const item = (o: Partial<PackItem> = {}): PackItem => ({
  id: 1, direction: "IN", directionSource: "GSTIN", status: "INCLUDED", party: "Vendor", gstin: null, invoiceNo: "A-1",
  invoiceDate: "2026-11-03", docType: "INVOICE", currency: "INR", foreignAmount: null, fxRate: null, inrKnown: true,
  taxablePaise: 100, cgstPaise: 9, sgstPaise: 9, igstPaise: 0, cessPaise: 0, totalPaise: 118, rcm: false,
  periodSource: "INVOICE_DATE", excludeReason: null, skipReason: null, invoiceId: 5, invoiceStatus: "DRAFT", documentId: 7,
  filename: "a.pdf", collectedAt: null, sources: [], flags: [], ...o,
});
const emptyTotals = { count: 0, taxablePaise: 0, cgstPaise: 0, sgstPaise: 0, igstPaise: 0, cessPaise: 0, totalPaise: 0 };
const view = (o: Partial<PackView> = {}): PackView => ({
  period: "2026-11", company: null, profileSet: true, in: [], out: [], needsDirection: [], skipped: [], processing: [], failed: [],
  totals: { in: emptyTotals, out: emptyTotals },
  gstSummary: { paidPaise: 0, collectedPaise: 0, differencePaise: 0, rcm: { count: 0, inrValuePaise: 0 }, missingInr: { count: 0 }, needsDirection: { count: 0 } },
  latestCollection: null, hints: [], ...o,
});

test("currentPeriod uses Asia/Kolkata, not UTC", () => {
  // 2026-11-30 20:00 UTC is already 1 Dec 01:30 in India
  assert.equal(currentPeriod(new Date("2026-11-30T20:00:00Z")), "2026-12");
  assert.equal(currentPeriod(new Date("2026-11-30T18:00:00Z")), "2026-11");
});

test("resolvePeriod falls back to the current month on missing/invalid URL values", () => {
  const now = new Date("2026-12-06T06:00:00Z");
  assert.equal(resolvePeriod("2026-11", now), "2026-11");
  assert.equal(resolvePeriod(null, now), "2026-12");
  assert.equal(resolvePeriod("2026-13", now), "2026-12");
  assert.equal(resolvePeriod("nov", now), "2026-12");
  assert.equal(isPeriod("2026-00"), false);
});

test("shiftPeriod crosses year boundaries", () => {
  assert.equal(shiftPeriod("2026-11", 1), "2026-12");
  assert.equal(shiftPeriod("2026-12", 1), "2027-01");
  assert.equal(shiftPeriod("2026-01", -1), "2025-12");
  assert.throws(() => shiftPeriod("bad", 1));
});

test("periodLabel names the month", () => {
  assert.equal(periodLabel("2026-11"), "November 2026");
  assert.equal(periodLabel("2027-01"), "January 2027");
  assert.equal(periodLabel("junk"), "junk");
});

test("monthOptions merges server months, the shown month and today, newest first", () => {
  const months: MonthCount[] = [{ period: "2026-10", in: 1, out: 0, needsDirection: 0, skipped: 0, processing: 0 }];
  assert.deepEqual(monthOptions(months, "2026-08", new Date("2026-12-06T06:00:00Z")), ["2026-12", "2026-10", "2026-08"]);
});

test("otherMonths lists only other months that hold rows", () => {
  const months: MonthCount[] = [
    { period: "2026-11", in: 4, out: 2, needsDirection: 0, skipped: 1, processing: 0 },
    { period: "2026-10", in: 1, out: 0, needsDirection: 0, skipped: 0, processing: 0 },
    { period: "2026-09", in: 0, out: 0, needsDirection: 0, skipped: 0, processing: 0 },
  ];
  const r = otherMonths(months, "2026-11");
  assert.deepEqual(r.map((m) => m.period), ["2026-10"]);
  assert.equal(r[0].total, 1);
  assert.equal(monthCountText(months[0]), "4 in · 2 out · 1 skipped");
  assert.deepEqual(otherMonths([], "2026-11"), []);
});

test("basis labels", () => {
  assert.equal(directionBasisLabel("GSTIN"), "GSTIN");
  assert.equal(directionBasisLabel("NAME"), "name");
  assert.equal(directionBasisLabel("MAILBOX"), "mailbox");
  assert.equal(directionBasisLabel("USER"), "you");
  assert.equal(directionBasisLabel(null), null);
  assert.equal(periodBasisLabel("UPLOAD_MONTH"), "upload month");
  assert.equal(docTypeLabel("CREDIT_NOTE"), "Credit note");
  assert.equal(docTypeLabel(null), "—");
});

test("source labels: manual vs Gmail, and multiple sources", () => {
  const manual = { kind: "MANUAL" as const, mailbox: null, emailLink: null, emailDate: null, subject: null, uploadedBy: null, collectedAt: null };
  const gmail = { ...manual, kind: "GMAIL" as const, mailbox: "admin@acme.in", emailLink: "https://mail.google.com/x" };
  assert.equal(sourceLabel(manual), "Manual upload · you");
  assert.equal(sourceLabel({ ...manual, uploadedBy: "ravi@acme.in" }), "Manual upload · ravi@acme.in");
  assert.equal(sourceLabel(gmail), "Gmail · admin@acme.in");
  assert.equal(sourceLabel({ ...gmail, fetchSource: "attachment" }), "Gmail · admin@acme.in");
  assert.equal(sourceLabel({ ...gmail, fetchSource: "hosted_link", linkHost: "pay.stripe.com" }), "Gmail · admin@acme.in · vendor PDF (pay.stripe.com)");
  assert.equal(sourceLabel({ ...gmail, fetchSource: "hosted_link", linkHost: null }), "Gmail · admin@acme.in · vendor PDF");
  assert.equal(sourceLabel({ ...gmail, fetchSource: "body_render" }), "Gmail · admin@acme.in · email body");
  assert.equal(sourcesSummary([manual]), "Manual upload · you");
  assert.equal(sourcesSummary([manual, gmail]), "2 sources");
  assert.equal(sourcesSummary([]), "—");
});

test("needsFx only for non-INR rows without an INR value", () => {
  assert.equal(needsFx({ currency: "USD", inrKnown: false }), true);
  assert.equal(needsFx({ currency: "USD", inrKnown: true }), false);
  assert.equal(needsFx({ currency: "INR", inrKnown: false }), false);
  assert.equal(needsFx({ currency: null, inrKnown: false }), false);
});

test("isValidFxRate accepts positive decimals only", () => {
  assert.equal(isValidFxRate("83.25"), true);
  assert.equal(isValidFxRate(" 84 "), true);
  assert.equal(isValidFxRate("0"), false);
  assert.equal(isValidFxRate("-1"), false);
  assert.equal(isValidFxRate("83,25"), false);
  assert.equal(isValidFxRate(""), false);
});

test("itemBadges: RCM, INR value needed, direction and month basis, flags", () => {
  const b = itemBadges(item({ rcm: true, currency: "USD", inrKnown: false, totalPaise: null, directionSource: "AI", periodSource: "UPLOAD_MONTH", flags: [{ field: "gstin", code: "GSTIN_CHECKSUM", severity: "warn", message: "GSTIN check digit wrong" }] }));
  const texts = b.map((x) => x.text);
  assert.ok(texts.includes("RCM"));
  assert.ok(texts.includes("INR value needed"));
  assert.ok(texts.includes("In by AI"));
  assert.ok(texts.includes("month by upload month"));
  assert.ok(texts.includes("GSTIN check digit wrong"));
  // plain INR row by invoice date: only the direction basis
  assert.deepEqual(itemBadges(item()).map((x) => x.text), ["In by GSTIN"]);
});

test("uploadSummary counts duplicates", () => {
  assert.equal(uploadSummary({ batchId: 1, items: [{ id: 1, documentId: 1, filename: "a", status: "PROCESSING", duplicate: false }, { id: 2, documentId: 2, filename: "b", status: "INCLUDED", duplicate: true }] }), "Uploaded 2 files (1 already in the pack)");
  assert.equal(uploadSummary({ batchId: 1, items: [{ id: 1, documentId: 1, filename: "a", status: "PROCESSING" }] }), "Uploaded 1 file");
});

test("movedAway finds uploads no longer in this month", () => {
  const v = view({ in: [item({ id: 1 })], processing: [item({ id: 2, status: "PROCESSING" })] });
  assert.deepEqual(movedAway([1, 2, 3], v), [3]);
});

test("shouldPoll only while something is processing", () => {
  assert.equal(shouldPoll(null), false);
  assert.equal(shouldPoll(view()), false);
  assert.equal(shouldPoll(view({ processing: [item({ status: "PROCESSING" })] })), true);
});

test("stubInfo uses server labels with fallbacks", () => {
  assert.deepEqual(stubInfo(null, "collect"), { stub: true, label: "Collect month from Gmail", comingIn: "P14" });
  assert.equal(stubInfo(view({ stubs: { share: { stub: true, label: "Share with your CA", comingIn: "P16" } } }), "share").label, "Share with your CA");
  assert.equal(stubInfo(view({ stubs: {} }), "hints").comingIn, "P16");
});

test("packUrl builds API paths", () => {
  assert.equal(packUrl.zip("2026-11"), "/api/gst-pack/2026-11/zip");
  assert.equal(packUrl.action(9, "direction"), "/api/gst-pack/items/9/direction");
  assert.equal(packUrl.document(9), "/api/gst-pack/items/9/document");
  assert.equal(packUrl.page("2026-11"), "/gst-pack?period=2026-11");
});

test("Gmail email links: only absolute http(s) URLs are linked", () => {
  assert.equal(safeHttpUrl("https://mail.google.com/mail/u/tools@acme.test/#all/18c2"), "https://mail.google.com/mail/u/tools@acme.test/#all/18c2");
  assert.equal(safeHttpUrl("javascript:alert(1)"), null);
  assert.equal(safeHttpUrl("/relative"), null);
  assert.equal(safeHttpUrl(""), null);
  assert.equal(safeHttpUrl(null), null);
});

test("Gmail source tooltip shows subject and email date", () => {
  const g = { kind: "GMAIL" as const, mailbox: "tools@acme.test", emailLink: null, emailDate: "2026-11-04T09:12:00Z", subject: "Invoice INV-7", uploadedBy: null, collectedAt: null };
  assert.equal(gmailSourceTitle(g), "Invoice INV-7 · email 2026-11-04 09:12");
  assert.equal(gmailSourceTitle({ ...g, subject: null, emailDate: null }), "");
});

test("source time: Gmail sources show the email date, manual uploads the collected time", () => {
  const g = { kind: "GMAIL" as const, mailbox: "tools@acme.test", emailLink: null, emailDate: "2026-11-04T09:12:00Z", subject: "Invoice INV-7", uploadedBy: null, collectedAt: "2026-12-01T10:30:00Z" };
  assert.equal(sourceTimeLabel(g), "2026-11-04 09:12");
  assert.equal(sourceTimeLabel({ ...g, emailDate: null }), null);
  const m = { ...g, kind: "MANUAL" as const, mailbox: null, emailDate: null, subject: null, uploadedBy: "a@acme.test" };
  assert.equal(sourceTimeLabel(m), "2026-12-01 10:30");
  assert.equal(sourceTimeLabel({ ...m, collectedAt: null }), null);
});
