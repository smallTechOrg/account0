# Account0 — Capabilities

Local-first AI back-office and compliance co-pilot for an Indian Private Limited company.
Reference user: monthly GSTR-1/3B filer; SaaS export of services under LUT; foreign vendors under
reverse charge (RCM, import of services); domestic B2B/B2C sales; < 50 invoices/month; < 10 employees.
The founder's CA files the returns. The founder wants to (a) keep organised books, (b) recompute and
check what the CA files, (c) learn the process well enough to file it themselves later.

Status legend: **[built]** working · **[stub]** clearly labelled placeholder in the UI/API · **[planned]** roadmap.

## C1 Company profile [built P1]
Legal name, CIN, GSTIN, PAN, TAN, state code (derived from GSTIN), FY start, GST filing frequency, LUT ARN/validity.
Validation: GSTIN format + check digit; PAN = GSTIN chars 3–12; state code = GSTIN chars 1–2.

## C2 Invoice inbox + extraction [built P1]
- Upload one or many PDF/PNG/JPG invoices (a batch), with a progress bar for the batch.
- Watched local folder (`data/inbox/`) is polled; new files are imported automatically.
- Gmail / Google Drive sources: **[built P8, unconnected until you add Google credentials; only tested against a mock]**.
- Duplicate detection by file SHA-256 and by (counterparty GSTIN, invoice no).
- Claude extracts, in ONE call per document: supplier/recipient name+GSTIN+country, invoice no/date,
  currency, line items (description, HSN/SAC, taxable value, rate, CGST/SGST/IGST/cess), totals,
  place of supply, RCM wording on the face of the invoice — each with confidence + evidence text.
- Deterministic post-checks: GSTIN checksum, Σlines = totals, taxable+tax = total, intra-vs-inter-state
  consistency with tax heads, date in plausible range, direction (sale vs purchase) from our GSTIN.

## C3 Review queue [built P1]
- Source document side by side with the extracted fields; low-confidence / failed-check fields highlighted.
- **Tax treatment is never guessed.** Supply type (B2B, B2C, export-LUT, import-of-service-RCM, …),
  reverse charge, GST rates and ITC eligibility must be confirmed by the user on every invoice.
  A confirmed counterparty rule pre-fills them (labelled "from your rule") but the user still confirms.
- Categories (expense head / income head) may be best-guess and are flagged as such.
- Confirming posts the invoice to the ledger and (optionally) saves/updates a counterparty rule.

## C4 Memory [built P1 rules; P2 filings]
- Counterparty rules: learned category + tax treatment per GSTIN (or name for foreign vendors), only
  ever written from a user confirmation.
- Filing history: return, period, ARN, filed date; filed periods are **locked** (no edits to invoices in
  a locked period without an explicit unlock, which is audited).

## C5 Ledger / books [built P1]
Double-entry journal generated deterministically from confirmed invoices. Trial balance; journal CSV export.

## C6 GST computation [built P2]
- GSTR-3B (3.1 a–e, 3.2, 4A/4B/4D, 6.1 tax payable with set-off order) and GSTR-1 (B2B, B2CL, B2CS,
  EXP, CDNR, HSN summary, document summary) — plain deterministic Java, never LLM math.
- Every figure is clickable → rule applied (with legal reference) + the source invoices.
- Exports: GSTR-1 JSON (portal offline-tool shape), Excel workbook, monthly CA pack (zip).

## C7 CA scrutiny [built P3]
Upload CA's filed 3B (JSON / PDF / typed figures) → line-by-line diff vs recompute → generated
"questions to ask your CA" + plain-language explanation of the filed return.

## C8 GSTR-2B + ITC match + alerts [built P3]
Import 2B JSON; match purchase invoices; alerts: vendor not filed / ITC at risk, duplicates, RCM unpaid.

## C9 TDS + payroll [built P4]
194C/194J/194I/194H/194Q + 192 salary; thresholds; 26Q/24Q data; payroll import (CSV).

## C10 Bank statement import + reconciliation [built P5]
CSV/XLSX import with auto-detected (overridable) column mapping, idempotent re-import, running-balance continuity check, scored matching to confirmed invoices (amount, date window, invoice no, vendor name; receipts net of TDS recognised), unambiguous strong matches auto-applied, the rest suggested; manual match/unmatch/ignore-with-reason; outstanding receivables/payables with ageing; alerts. No journal posting of payments yet (deferred).

## C11 Compliance calendar + month-close checklist [built P6]
GST, TDS, PF/ESI, ROC (AOC-4, MGT-7/7A, DIR-3 KYC, ADT-1), advance tax, ITR-6 — with status.

## C12 Learning layer [built P7]
Walkthroughs using the user's data, inline "why" notes, Q&A with citations (CGST Act sections, rules,
CBIC circulars), DIY coaching mode.

## C13 Audit trail [built P0+]
Every change to a figure (invoice field, rule, setting, lock) recorded with old/new values and actor.

## C14 LLM spend [built P0]
Every call logged with model, purpose, tokens and USD cost; monthly running total; monthly cap
(setting `llm.monthly_cap_usd`, default $20) blocks calls once reached.

## Assumptions
- Assumed: single tenant (id 1), no login; all tables carry `tenant_id`.
- Assumed: amounts stored as integer paise; foreign-currency invoices are recorded in INR using the
  rate the user confirms (extraction proposes the invoice's own INR figure if printed).
- Assumed: monthly filer (not QRMP); GSTR-1 B2CL threshold = invoice value > ₹1,00,000 inter-state
  to unregistered (threshold reduced from ₹2.5 lakh w.e.f. 1 Aug 2024, Notification 12/2024-CT).
- Assumed: export of services under LUT is reported in 3B 3.1(b) and GSTR-1 table 6A as `WOPAY`.
- Assumed: import of services from foreign vendors → IGST under RCM (Sec 5(3) IGST Act), reported in
  3B 3.1(d), ITC claimed in 4A(2) "import of services" when eligible (user confirms eligibility).
- Assumed: LLM pricing per Anthropic list (cached 2026-11-03): Sonnet 5.5 $2/$10, Haiku 5.5 $0.10/$0.50 per MTok.
- Assumed (P3): filed-3B comparison tolerance ₹1 per figure; the latest *confirmed* filed 3B for a period is the one used by alerts. PDF transcription is never trusted until the user confirms it. 2B matching key = vendor GSTIN + normalised invoice number (upper-case, punctuation/leading zeros stripped); fuzzy fallback = same GSTIN + same tax (±₹1) + similar number (flagged POSSIBLE_MATCH, never auto-accepted). RCM purchases are excluded from 2B matching (they do not appear in 2B ITC).
- Assumed (P4): TDS base = invoice value excluding GST (CBDT Circular 23/2017); TDS timing = invoice date (credit). Rates/thresholds for 194C/194J/194I/194H/194Q as for FY 2025-26 onwards; Income-tax Act 1961 section numbers used (Income-tax Act 2025 renumbers — confirm with CA). Payee PAN defaults from vendor GSTIN; payee type from PAN 4th letter (P/H = individual/HUF) unless the user overrides. No PAN -> 20% (Sec 206AA). Sec 195 (non-resident) never computed. Salary: new regime FY 2025-26 slabs applied to later years; std deduction 75,000; 87A rebate with marginal relief; 4% cess; surcharge/old regime -> flagged for CA. TDS rounded to the nearest rupee.
- Assumed (P5): auto-match only if score >= 85 and the runner-up is >= 15 points lower; receipts up to 12% below the invoice are scored as "possibly net of TDS/charges" and only suggested unless invoice number + name both appear. Statement dates are day-first (Indian banks).
- Assumed (P6): calendar = obligations whose DUE DATE falls in the FY (so it carries last year's ROC/ITR/GSTR-9 filings); default AGM 30 Sep (editable via setting `company.agm_date`, moves ADT-1/AOC-4/MGT-7A); statutory un-extended dates for a monthly GST filer; PF/ESI/24Q/Form 16 only when payroll exists or `company.has_employees=true`; advance tax, ADT-1, DPT-3, GSTR-9, tax audit are "if applicable" (no alerts). Alerts: overdue (<=45 days back) HIGH, due within 7 days MEDIUM/LOW. Professional tax (state-specific) is not covered.
- Assumed (P7): the reference corpus (`backend/src/main/resources/corpus/corpus.json`, 57 entries) is my own paraphrase of provisions as understood for FY 2025-26 — NOT verified legal text; the UI says so. Q&A: deterministic retrieval; if nothing relevant, decline with no LLM call; otherwise ONE Sonnet call, citations validated against the retrieved ids (unknown ids stripped; uncited answers flagged "ungrounded"). Simplification vs. spec/agent.md: no tool loop - period/invoice facts are attached by code instead. DIY "readiness" = months where the user's recompute equalled the CA's confirmed filed 3B (needs >= 3 compared months).

## C15 Google sources [built P8, mock-tested only]
Read-only OAuth (PKCE, single-use state; scopes gmail.readonly + drive.readonly + userinfo.email) -> Gmail label poller and Drive folder poller feeding the normal inbox pipeline. Tokens are AES-GCM encrypted at rest (key from ACCOUNT0_SECRET_KEY or a random `data/.secret-key`), never returned by any API; disconnect revokes and deletes. Without ACCOUNT0_GOOGLE_CLIENT_ID/SECRET the UI shows the STUB box with setup steps. Assumed: the raw-HTTP Gmail v1 / Drive v3 calls are written from API docs and have NOT been run against live Google. De-dup: external id (+ md5 for Drive) and file SHA-256. Polls every 10 min when connected.
C15 stays as built and local-only; the GST month pack's Gmail path is C17 (through inbox0), not C15.

## C16 GST month pack — invoices for the CA, month by month [planned P12; Gmail P14; share P16]
The user collects every GST invoice of a month in one place and hands the month to their CA.
Master cross-repo plan: roadmap.md › P12–P16. HOW: architecture.md › GST month pack, agent.md › GST month pack.

**Month pack.** One pack per (tenant, month `YYYY-MM`). Two lists:
- **In** — purchase invoices (we are the recipient): vendor bills, SaaS receipts/invoices, foreign invoices.
- **Out** — sales invoices (we are the supplier).
Each row: party name, party GSTIN, invoice no., invoice date, document type (invoice / credit note / debit note),
taxable value, CGST / SGST / IGST / cess, total, currency (+ foreign amount and INR value), RCM / import-of-service
marking, source (Gmail mailbox + link to the email, or Manual upload + who uploaded), collected-at, status.

**Rules**
- Month = invoice date's month (Asia/Kolkata). Fallbacks when no date can be read: the email's date (Gmail), else the
  month the file was uploaded into. The row shows which basis was used. A file uploaded "into" November whose invoice
  is dated 28 Oct is filed under October and the UI says so.
- Found invoices are **included automatically**. The user can **exclude** a row (optional reason) and **restore** it.
  Excluded rows leave the totals and the ZIP but stay visible (greyed, with the reason).
- **Direction (In/Out) is decided per document** from the tenant's own company profile (C1), never from any
  hard-coded company: our GSTIN printed as supplier → Out; as recipient → In; else our legal/trade name; else the AI's
  reading of which party we are; else (Gmail only) the mailbox hint "sent by one of our mailboxes" → Out. The basis is
  shown (GSTIN / name / AI / mailbox / you). The user can **flip** In↔Out on any row. With no basis at all the row
  goes to **Needs direction** and stays out of totals and the ZIP until the user picks.
- **Non-invoices are skipped with a reason**: quotations, proforma invoices, purchase orders, account statements,
  payment confirmations without an invoice number, marketing PDFs, T&C attachments. They are listed under
  "Skipped (not invoices)" with the reason and can be force-included by the user ("This is an invoice").
- **Dedupe is automatic**: the same invoice arriving twice (same file, a resend, the same PDF in two mailboxes, a
  manual upload of an already-collected invoice) is ONE row. Key = direction + counterparty (GSTIN, else normalised
  name) + document type + normalised invoice no. (upper-case, punctuation and leading zeros stripped), or identical
  file bytes. Extra copies are listed as additional sources of that row ("also in admin@…").
- **Foreign currency**: currency and foreign amount as printed; INR value = INR total printed on the invoice, else
  foreign amount × the FX rate the user enters on the row (Rule 34 rate; Account0 does not fetch rates). Rows without
  an INR value are listed with "INR value needed" and left out of the INR totals (counted separately).
- **RCM / import of services**: the existing C2/C3 logic marks foreign-vendor purchases (FOREIGN_VENDOR flag) and
  counterparty rules with reverse charge; the pack shows that marking. The pack does **not** compute RCM tax.
- **Totals & GST summary** per month: per list, Σ taxable, CGST, SGST, IGST, cess, total (INR, included rows only);
  "GST paid" (In: CGST+SGST+IGST+cess printed on invoices) vs "GST collected" (Out), difference labelled
  *indicative — not your GSTR-3B*; count + INR value of RCM-marked rows ("RCM tax not included"); count of rows
  missing an INR value; count of rows needing a direction.
- Pack rows are linked to the normal invoice drafts (C2), so the same invoices appear in the Review queue; the pack
  never confirms tax treatment and never posts to the ledger. Excluding a pack row does not reject the draft.
- **Download month as ZIP** (`GST-pack_<company>_<YYYY-MM>.zip`):
  - `In/` and `Out/` — the original PDFs of included rows, renamed `YYYY-MM-DD_<Party>_<InvoiceNo>.pdf` (images
    are wrapped into a one-page PDF; unknown date → `undated`; name collisions get `_2`, `_3`).
  - `summary.xlsx` — tabs **In**, **Out** and **Summary** (the totals and GST summary above).
  - `drafts/` — Account0's existing GSTR-1 JSON and GST workbook for the month (C6), only when computable, with
    `DRAFT` in every file name; built from CONFIRMED invoices only. `README.txt` says how many pack rows are not
    yet confirmed in Review (and therefore not in the drafts), lists rows left out (needs direction, excluded), and
    says the drafts are not filed returns.
- **Manual upload** (multi-file PDF/PNG/JPG/WEBP) into a month — needed now for sales invoices sent from a mailbox
  that is not connected.

**Success criteria (P12)**
- [ ] Uploading the 9 gate fixtures into 2026-11 yields exactly the expected In/Out rows (party, invoice no., date,
      totals to the paise), 1 USD row with "INR value needed", 1 proforma under Skipped with a reason, and the
      re-sent duplicate shown as one row with 2 sources.
- [ ] Flipping a row In→Out moves it and changes both lists' totals by exactly that row's amounts.
- [ ] Excluding a row removes it from totals and the ZIP; restoring puts it back.
- [ ] The ZIP contains `In/`, `Out/` with the expected renamed files, `summary.xlsx` whose In/Out row counts and
      totals equal the month view, and `README.txt`.
- [ ] A fixture invoice dated in October uploaded into November appears in October with basis "invoice date".

## C17 Collect a month from Gmail (via inbox0) [planned P14]
- **Collect month** button on the month pack (and "collect November invoices" asked of Zer0 in Slack) searches every
  Gmail mailbox the person connected in **inbox0** (both directions: received bills and Sent sales invoices), fetches
  only the invoice-candidate attachments (or a PDF rendering of an HTML receipt email), and feeds them through C16
  (extraction, direction, month, dedupe). Account0 never holds Google credentials for this path.
- **Live progress** while it runs: mailboxes searched (n/N), emails found, documents fetched, invoices extracted,
  skipped (non-invoices), duplicates, failed — updating every ~1.5 s; finishes with a one-line summary.
- Re-running a month is safe: sources already collected (same mailbox + message + attachment) are not fetched or
  extracted again (no repeat LLM spend).
- **Upgrade to the vendor PDF**: a Gmail source collected as a PDF rendering of the email body (inbox0 `source` =
  `body_render`) is re-asked on every later Collect month. When inbox0 now returns the vendor's real document
  (`hosted_link`, e.g. a Stripe receipt PDF from pay.stripe.com, or `attachment`) with different bytes, the row switches
  to that document and is extracted once more (one LLM call); the user's choices on the row (excluded, In/Out picked
  by hand, FX rate) are kept. If the vendor PDF shows a different invoice number than the email body did, the row keeps
  the choices and gets the warning flag `UPGRADED_DOCUMENT` ("check"). Still a rendering, or the same bytes → counted as
  already collected, no LLM call. The run reports "Upgraded to vendor PDF: N"; a row's source reads "Gmail · <mailbox> ·
  vendor PDF (pay.stripe.com)" or "Gmail · <mailbox> · email body".
- One running collection per (tenant, month); a second click shows the running one.
- Allowed only when (a) the person is signed in via Zer0 (C18), (b) a Zer0 tenant admin enabled the agent link
  account0 → inbox0 with scope `inbox0:invoices.read`, (c) the person has a role on both account0 (editor+) and
  inbox0 (viewer+). Each failure shows a plain reason ("Ask your Zer0 admin to allow account0 to read invoices from
  inbox0").

**Success criteria (P14)**
- [ ] With fake Gmail holding 2 mailboxes × fixture emails (incl. one in Sent, one HTML receipt, one resend in the
      other mailbox, one proforma), `collect_month 2026-11` yields the expected rows with source = mailbox + email link,
      progress counters ending at the expected numbers, and a second run fetching 0 documents (the HTML receipt is only
      re-asked, still a rendering: counted as already collected, no LLM call).
- [ ] When inbox0 then offers the HTML receipt's vendor PDF (`hosted_link`), the next run reports 1 upgraded with one
      LLM call, the row keeps its figures and user choices and shows "vendor PDF (<host>)"; the run after that is a no-op.
- [ ] With the agent link disabled in Zer0 the run fails with the link reason and makes no inbox0 call.

## C18 Zer0 sign-in, tenants and MCP [planned P14]
- Web sign-in is "Sign in with Google" via Zer0 (identity contract v1 part B) when `ACCOUNT0_ZER0_ISSUER` is set;
  unset = today's local single-tenant mode without login (tenant 1) — only on a developer machine
  (`ACCOUNT0_PUBLIC_URL` plain http on localhost / 127.0.0.1 / [::1], not on Cloud Run); anywhere else account0
  refuses to start (smallTech agent standard § Sign-in, SMA-176).
- **Multi-tenant**: the Zer0 `tenant` claim selects the account0 tenant (own company profile, packs, CA links). A
  new Zer0 tenant is created in account0 the first time an account0 **admin** of that tenant signs in.
- Roles (Zer0 `roles` for account0): **viewer** reads (month view, ZIP, `month_summary`); **editor** changes
  (upload, collect, exclude/restore/flip, FX rate, CA links); **admin** company profile and settings. Existing
  screens follow the same rule (GET = viewer, other methods = editor).
- **MCP server** for Zer0 (Slack): `collect_month`, `month_summary` (architecture.md › MCP).

## C19 Hosted on Cloud Run [planned P15]
Postgres (Cloud SQL `ai-agent-db`, own database + user) replaces SQLite; documents in a GCS bucket (local dev: local
Postgres + local folder); Terraform in the infra repo; GitHub deploy workflow like sales0/tools0; registered in Zer0
(OIDC client + MCP server). All existing migrations still apply on a fresh Postgres database.

## C20 CA share link [planned P16]
- From a month pack the user creates a **secret link** for the CA: unguessable URL, no login, expiry (default 30
  days, 1–90), revocable at any time. Several links per month may exist (e.g. one per CA staff). Creating and
  revoking need **editor** or admin; the URL is shown once at creation and never again.
- The CA sees the read-only month view (In/Out lists, totals, GST summary, sources labelled "Gmail" / "Manual" — no
  email links, subjects, uploaders or mailbox addresses), a **PDF** link per included row (that row's original
  file only) and a **Download ZIP** button (C16 ZIP, built live at download time).
- Every access is logged with time, client IP, user agent and action `VIEW` (open), `DOWNLOAD` (ZIP) or `DOCUMENT`
  (single PDF); the user sees the log per link (newest first). Client IP = the first hop of `X-Forwarded-For` (the
  hosted service sits behind Cloud Run's front end), else the connection address.
- An expired or revoked link shows "This link has expired — ask <company> for a new one"; unknown links show "This
  link is not valid". Neither logs anything.

**Success criteria (P16)**
- [ ] A new link opens without login; its ZIP lists the same entries as the owner's ZIP; a row's PDF link returns
  that row's file; a row of another month or tenant, or a non-included row, is 404.
- [ ] The view JSON contains no mailbox address and no email link.
- [ ] Each open / ZIP / PDF fetch appears in the log as VIEW / DOWNLOAD / DOCUMENT with the X-Forwarded-For first hop
  and the sent User-Agent.
- [ ] After revoke (or past expiry) the same URL returns 410 / the expired page and no data; `expiresInDays` outside
  1–90 → 400; a viewer's create/revoke → 403.

## C21 Gap hints [planned P16]
Shown on the month page, in this order: (c) expected documents (by label), (a) recurring vendors (by party),
(b) series gaps (by prefix, then first missing number), (d) body-only receipts (by row).
- (a) **Recurring vendor missing**: a counterparty (GSTIN, else normalised name) with included In rows in ≥ 2 of the
  previous 3 months and no included/excluded In row this month → "No invoice from <Party> this month (seen Aug, Sep,
  Oct)" (months it was seen, chronological; Party = name on its latest row). Suppressed when an expected-document
  hint (c) for this month matches that party.
- (b) **Sales series gap**: within each Out invoice-number series (prefix = everything before the trailing number, as in
  GSTR-1 Table 13), numbers missing between the lowest and highest this month — and between last month's highest and
  this month's lowest — one hint per contiguous run: "INV-0043 missing between INV-0042 and INV-0044" or "INV-0043 to
  INV-0045 missing between INV-0042 and INV-0046".
- (c) **Expected document missing**: a per-tenant list of documents expected every month. Built in: **Google Cloud
  tax invoice** (matches party names containing "Google Cloud India" or "Google Cloud") → "Google Cloud tax invoice for
  <Month YYYY> not found — download it from Cloud Console → Billing → Invoices → 'All tax and statutory documents'
  (available by the 5th working day) and upload it here." The user can disable the built-in entry (not delete it) and
  add / disable / delete custom entries (label + names to match + optional text with `{month}`; default text "<label>
  for <Month YYYY> not found — upload it here."). Checked only for months that have ended.
- (d) **Body-only receipt**: an included In row whose document is only the rendered email body (no vendor PDF) and
  whose vendor link can no longer be fetched → "<Party> <InvoiceNo>: collected from the email body only — the vendor's
  receipt link has expired; download the PDF from the vendor's billing page if your CA needs it." Rule: the email was
  more than 25 days old when collected, or a later finished collection (which re-tries the vendor link) still got only
  the body. Reason: Stripe-hosted receipt links expire after about 30 days (observed HTTP 410).
- Hints are dismissable per month (remembered); the page shows "N dismissed".

**Success criteria (P16)**
- [ ] Gate seed: November shows exactly the Cloudly recurring-vendor hint and the INV-0043 gap; October shows exactly
  the Google Cloud expected-document hint ("…for October 2026…") and the Notion body-only hint (the Google Cloud
  recurring-vendor hint is suppressed).
- [ ] Dismissing a hint removes it on reload and raises the dismissed count; disabling the built-in Google Cloud entry
  removes its October hint; a custom entry produces its hint and can be deleted; deleting the built-in entry → 400.

## C22 CA's custom Excel template [planned, later]
Upload the CA's template once; AI maps its columns to pack fields; the user confirms the mapping; the ZIP then also
carries the filled template.

## C23 Google Workspace domain-wide delegation [planned, later]
Admin consent once for the Workspace domain; inbox0 reads an allowlist of mailboxes without per-mailbox consent.

- Assumed (C16): "invoice date" month uses Asia/Kolkata (`ACCOUNT0_TIMEZONE`); a pack row's INR value for foreign
  invoices is never computed from a fetched exchange rate.
- Assumed (C16): pack rows reuse the invoice draft created by extraction (no second copy of the figures); the pack's
  include/exclude/direction state lives on the pack row, and a direction flip also updates the linked draft's
  `direction` (audited) while it is a DRAFT — on a CONFIRMED invoice the flip is refused ("Reopen it in Review first").
- Assumed (C16): RECEIPT documents count as invoices when they print an invoice/receipt number (typical for US SaaS);
  without one they are skipped as "payment receipt without invoice number".
- Assumed (C16): the GST summary is a plain sum of tax printed on included rows; it is not a return figure and does
  not apply ITC eligibility, RCM or time-of-supply rules (those stay in C6).
- Assumed (C17): mailboxes are connected per person in inbox0; a collection searches the mailboxes of the person who
  started it (Slack: the asker). Shared tenant-wide mailboxes come with C23.
- Assumed (C17): search window = emails dated from 5 days before to 15 days after the month (vendors often bill on
  the 1st for the previous month); rows land in the month of their invoice date, so neighbouring-month invoices
  found on the way are filed in their own month.
- Assumed (C17): at most 150 documents per collection run (`ACCOUNT0_COLLECT_MAX_DOCS`); the rest are reported as
  "not fetched (limit)" and a re-run continues.
- Assumed (C18): an account0 tenant is created only by an account0 admin's first sign-in; a viewer/editor of a tenant
  that does not exist yet is refused with "account0 is not set up for <tenant> yet".
- Assumed (C20): the CA view hides email links and mailbox addresses (shows "Gmail" / "Manual"), since the CA cannot
  open them and they reveal internal addresses.
- Assumed (C20): the CA's ZIP is byte-for-byte the owner's ZIP built under the link's tenant, including
  `summary.xlsx` (with its Mailbox / Email link columns) — one ZIP, no CA variant.
- Assumed (C20): `/api/ca/**` is rate-limited to 60 requests per minute per client IP (429 "Too many requests").
- Assumed (C21): an expected-document hint shows only for ended months (before the current month in Asia/Kolkata)
  that have at least one pack row of any status; a vendor's invoice counts as present when its row is INCLUDED or
  EXCLUDED (skipped, failed, processing and needs-direction rows never count).
- Assumed (P14, collection counters): `docsFetched` = get_invoice_document calls that returned a document; each fetched
  document then counts once as `invoicesExtracted` (it became the document of an INCLUDED row — In, Out or
  needs-direction), `skippedNonInvoice` (SKIPPED row), `duplicates` (same SHA-256 as a document already in the pack, no
  extraction; or its extraction gave the dedupe key of an existing row, merged as a source) or `failed` (unsupported
  type, checksum mismatch, extraction FAILED); `failed` also counts parts whose fetch inbox0 refused. `emailsFound` =
  distinct (mailbox, message) candidates; `docsSkippedKnown` = parts already collected (same mailbox + message + part),
  including body renderings that were re-asked and not upgraded; `docsUpgraded` = re-asked body renderings whose row
  switched to the vendor document (not counted in `docsFetched` or the outcome counters).
- Assumed (C17 upgrade): only a body source that is its row's own document is re-asked (a body rendering merged into
  another row as a duplicate source is left alone), and not while the row is PROCESSING or its invoice is CONFIRMED.
  The vendor PDF counts toward `ACCOUNT0_COLLECT_MAX_DOCS` after new parts. A vendor PDF whose bytes are already in the
  pack, a refused re-fetch, or a failed extraction of the vendor PDF keep the row exactly as it was (the last two add a
  note to the run message). Rows collected before V15 are backfilled: part `body` → `body_render`, any other Gmail part
  → `attachment`; a GMAIL `body` source with no `fetch_source` is treated as `body_render`.
- Assumed (P14): collected documents are extracted by the collection's own workers (≤ `ACCOUNT0_COLLECT_CONCURRENCY`
  router0 calls in flight), not queued behind the single upload `ExtractionWorker`, so the run's counters are final when
  it ends. A RUNNING run found at startup is marked INTERRUPTED (a re-run continues; nothing is fetched twice).
- Assumed (P14): a refusal at the first inbox0 identity exchange (agent link off, no inbox0 role, scope) ends the run
  FAILED with Zer0's `error_description` as the message; a refusal later in the run (delegation expired/revoked, link
  switched off mid-run) ends it INTERRUPTED and keeps what was collected. `collect_month` returns `isError` (with the
  same structuredContent) only for FAILED runs.
- Assumed (P14): `month_summary` `in.count` / `out.count` = INCLUDED rows of the In / Out lists (rows missing an INR
  value included); `in.totals` / `out.totals` / `gstSummary` are exactly the month view's. A bare month name ("November")
  means its latest occurrence that is not in the future (Asia/Kolkata).
- Assumed (P14): direction rule 4 (Gmail `direction_hint`) adds the warn flag `DIRECTION_MAILBOX`; the hint is stored on
  the GMAIL source (`gst_pack_source.direction_hint`, V14). In Zer0 mode `PUT /api/company` and `PUT /api/settings/*`
  need admin; any other non-GET `/api/**` needs editor. The sign-in state/nonce/PKCE verifier live in memory for 10 min
  (a backend restart mid-sign-in asks the person to sign in again). Month view `stubs.collect` is the boolean `false`.
- Assumed (P14, Zer0 typ): Zer0 ID tokens carry no `typ` (Zer0 tells them apart by `nonce`), so the sign-in ID-token
  check accepts `typ` absent or `zer0-identity` (any other value refused); `X-Zer0-Identity` on `/mcp` still requires
  `typ` = `zer0-identity`.

## Assumptions (P9–P11, continued)
- Assumed (P9): bank receipts/payments, TDS and payroll are posted by `ledger/PostingService` (deterministic, idempotent, audited when content changes). Only MATCHED bank lines post (unmatched/ignored lines have an unknown other side). Vendor payment: Dr Payable / Cr Bank. TDS deducted: Dr Payable (vendor) / Cr "TDS payable: <section>"; challan: Dr TDS payable / Cr "Bank / cash (challan payments)" (challans are not tied to imported bank lines). Customer receipt net of TDS: Dr Bank (received) + Dr "TDS receivable (deducted by customers)" / Cr Receivable (received + TDS); the user states the withheld TDS on the match (auto-match cannot know it, so an un-annotated short receipt is treated as a part-payment). Payroll (per employee-month, dated month-end): Dr "Expense: Salaries" gross / Cr "TDS payable: 192 Salary" / Cr "Salary payable" net; salary payment from the bank is not posted (mark such lines ignored); old-regime employees post with TDS 0 and a narration flag.
- Assumed (P9): a cancelled sales document (issued, then cancelled) is marked by the user (`POST /api/invoices/{id}/cancel` with reason); it leaves all returns and the ledger and is counted as "cancelled" in GSTR-1 Table 13. Credit/debit notes on exports go to GSTR-1 `cdnur` with type EXPWOP/EXPWP (portal shape best-effort). QRMP: profile frequency QUARTERLY only adds a warning; figures stay monthly.
- Assumed (P9): the UI gate stubs extraction with `ACCOUNT0_LLM_STUB_FIXTURE` (StubFixtureTransport: returns a fixed extraction JSON, spends no tokens) - never set it in normal use.
- Assumed (P10, tax audit): GSTR-3B set-off — IGST credit is exhausted first (IGST, then CGST/SGST); the CGST/SGST split of residual IGST credit goes first to the head whose own credit falls short, so cash is minimised (Rule 88A; Circular 98/17/2019-GST). Replaces the fixed IGST->CGST->SGST order.
- Assumed (P10): 4A(5) — with a GSTR-2B imported for the period, 4A(5) = 2B lines of that 2B period (B2B, B2BA, CDNR; credit notes negative) that MATCH a book purchase on every tax head and are itcavl=Y; mismatched/possible matches, itcavl=N lines and book invoices missing from 2B are left out with a note (a user "accept" for POSSIBLE_MATCH/AMOUNT_MISMATCH is not built — resolve the mismatch first). Without a 2B, 4A(5) = books, labelled PROVISIONAL. ISD lines feed 4A(4); IMPG lines are shown as a note only (4A(1) stays from Bill-of-Entry purchases). Sec 16(4): an invoice's ITC is excluded from the return period of November after its FY end, or later (a late-filed October return is not detected). An earlier-period invoice claimed provisionally (no 2B) and later matched in another month's 2B can be counted twice — import 2B every month.
- Assumed (P10): RCM time of supply (Sec 13(3)) = earlier of the payment date (field `rcm_paid_on`, or the first matched bank payment) and invoice date + 61 days ("the date immediately after sixty days"); the RCM tax and its 4A(2)/4A(3) credit go to the 3B of that month. Associated-enterprise imports (earlier of book entry or payment) are not distinguished. Rule 34 exchange rate is only flagged (INFO), not recomputed. Gate seeds now state the Atlas payment date (card payment on the invoice date).
- Assumed (P10): 194I uses a ₹50,000 per month (or part of a month) threshold from 1 Apr 2025, testing each invoice as the rent for the month of its date (rent invoiced annually in advance is not apportioned). 194J_DIR (director remuneration, 194J(1)(ba)) = 10% with no threshold. No-PAN rate per section: 5% for 194Q, 20% otherwise (206AA / s.397(2) — exact new-Act mapping: verify with CA). Salary without PAN: higher of 20% of the month's salary and the normal TDS, nil if no tax is payable on the projected income (flagged for CA). s.393 payment codes shown beside sections (1006, 1008, 1009, 1023/1024, 1027, 1028) come from secondary sources — verify with CA.
- Assumed (P10): Income-tax Rules 2026 form names by FY: from FY 2026-27, 24Q->Form 138, 26Q->Form 140, 27Q->Form 144, Form 16->Form 130, Form 16A->Form 131 (Form 131 confirmed by the Income Tax Department FAQ); Q4 FY 2025-26 returns and Form 16 for FY 2025-26 keep the old names. Due dates unchanged. Calendar item codes (TDS_26Q etc.) are unchanged for continuity.
- Assumed (P10): DIR-3 KYC (G.S.R. 943(E), effective 31 Mar 2026): annual 30 Sep up to the FY 2025-26 calendar; from FY 2026-27, once every 3 FYs by 30 June: next due FY = last-KYC FY + 3 (directors recorded via Calendar > Directors, stored in setting `company.directors`). With no directors recorded, one "if applicable" item on 30 June. The first cycle after the change is ambiguous in secondary sources — UI says verify with CA. Event-based KYC (change of mobile/e-mail/address within 30 days) is text only.
- Assumed (P10): new calendar items: LUT renewal RFD-11 by 31 Mar (ALWAYS once a confirmed LUT export/SEZ sale exists or setting `company.exports_under_lut=true`), Form 144/27Q quarterly, MSME Form-1 (30 Apr / 31 Oct), GSTR-9C (31 Dec) as "if applicable"; Form 15CA/15CB as an "if applicable" event dated on each confirmed foreign-vendor invoice. PF/ESI cite the Code on Social Security 2020 (in force 21 Nov 2025; verify with CA); due dates unchanged.
- Assumed (P10): GSTR-1 — Table 13 groups documents by nature (1 invoices, 4 debit notes, 5 credit notes) and by series prefix (everything before the trailing number), sorted numerically, totnum = documents known to Account0 (a gap in the series is flagged). Table 8 buckets by buyer GSTIN (B2B/B2C) and place of supply; invoice field `nil_type` (NIL/EXEMPT, default reported as EXEMPT with a note). Nil/exempt sales are in the HSN summary. JSON export is refused while any HSN/SAC is missing or not 4/6/8 digits (CA pack then carries a NOT-EXPORTED note). A credit/debit note to an unregistered inter-state buyer whose original invoice (by `original_invoice_no`) exceeded ₹1 lakh goes to CDNUR type B2CL. 9B/CDNUR summaries net credit notes negative. HSN item numbering (num 1, 2, ...) and B2B item num (101, 201...) unchanged (portal convention uncertain).
- Assumed (P10): 3.2 includes inter-state B2B sales flagged `buyer_kind` = COMPOSITION or UIN; Table 5 splits inter/intra by supplier GSTIN state vs ours (no GSTIN = intra); a missing company GSTIN is an error on the 3B page. Rules 42/43 (common credit with exempt sales) and Rule 37 (180-day unpaid) are NOT computed: 3B shows notes (Rule 37 only when bank statements exist) — verify with CA. GST 2.0 (22 Sep 2025): 12%/28% lines dated on/after that date get a WARN.
- Assumed (P10): ledger — import of goods credits the vendor with value excluding customs IGST/cess and "Payable: Customs (IGST/cess on Bill of Entry)" with the duty; outstanding receivables/payables are reduced by confirmed credit notes linked by `original_invoice_no` (same party). PF/ESI payroll postings, salary-payable clearing, forex gain/loss and bank charges, Table 11 advances remain unbuilt.

- Assumed (P11, #1 ITC claimed once): each forward-charge domestic purchase document (invoice/credit/debit note) has ONE claim period for 4A(5). Candidates: its own period while no GSTR-2B is imported for that period (PROVISIONAL, from books) and every 2B period in which a 2B line MATCHED it or the user ACCEPTED the line. The earliest candidate wins. Recording a GSTR-3B filing (or re-locking it) snapshots that period's 4A(5) into `itc_claim`; while the GSTR-3B filing stays locked the snapshot is authoritative (the period's 4A(5) shows the filed claims, mode FILED, and every other period leaves those documents out). Unlocking makes the period live again; re-locking re-snapshots. Periods locked before P11 have no snapshot and are computed live. The 3B response carries `itcClaims` (reconciliation: candidate periods, where claimed, basis, filed) shown under 4A on /gst and on /itc. ISD (4A(4)) lines are not claim-tracked (they have no book document).
- Assumed (P11, #2): the user may ACCEPT or REJECT a POSSIBLE_MATCH / AMOUNT_MISMATCH 2B line (reason required, audited as entity `gstr2b_doc` action `decision`; CLEAR undoes). The decision is keyed on period + supplier GSTIN + normalised document number + document type (so it survives a 2B re-import) and applies only while the line is still paired with the same book invoice. An accepted line is claimed at the 2B tax by head (not the books' figures); a rejected line is left out with a note; decided lines no longer raise ITC alerts.
- Assumed (P11, #3 advances): advances are entered on /advances (optionally linked to an unmatched bank receipt, which is then MATCHED with match_kind ADVANCE; the advance must equal the receipt). The amount received is tax-inclusive; tax = amount x rate/(100+rate) (intra-state: CGST = SGST computed on rate/2 each). Taxed at receipt only for DOMESTIC (and EXPORT_PAID: IGST) advances for SERVICES (Sec 13(2)); GOODS advances carry no tax (Notification 66/2017-CT); EXPORT_LUT advances carry no tax and are not reported (place of supply 96). GSTR-1 Table 11A (`at`) = advances received in the period less the part adjusted by invoices of the same period (an advance and its invoice in the same month are not reported); Table 11B (`txpd`) = adjustments in the period of advances received earlier, with the tax apportioned by amount (the last adjustment takes the remainder). 3B 3.1(a) += 11A and -= 11B (value and tax). `ad_amt` is the tax-exclusive value (portal shape best effort — validate in the offline tool). Ledger: Dr Bank (or "Bank / cash (advance receipts not matched to a bank line)") / Cr "Advance from customer: <name>"; adjustment Dr Advance / Cr Receivable. The GST on an advance is not posted separately in the ledger (it is booked with the invoice). Receipt vouchers (Rule 50) and refund vouchers are not generated.
