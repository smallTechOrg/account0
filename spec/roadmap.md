# Roadmap

All gates run from repo root. Backend tests use a fake LLM transport; `scripts/gate-*.sh` boots the real
app on a fresh temp DB (fresh migration check), curls endpoints and asserts content. Gates that call Claude
need `.env`.

## P0 — Scaffold
- Goal: app boots; DB migrates; UI shows health; LLM key + workspace header verified.
- Slices: Gradle wrapper + Spring Boot; Flyway V1 (tenant, setting, llm_call, audit_log); `/health`;
  LlmGateway + usage ledger + spend cap; `/api/llm/ping`, `/api/llm/usage`; Next.js dashboard; run.sh.
- Key files: `backend/build.gradle`, `common/SystemController.java`, `llm/*`, `frontend/app/page.tsx`, `run.sh`.
- Gate: `scripts/gate-p0.sh` (= `./gradlew test` + `npm test` + `npm run build` + boot on fresh DB + curl `/health` UP + real ping OK).
- User test: `./run.sh`, open http://127.0.0.1:3710, click "Test LLM key".

## P1 — Company profile, inbox, extraction, review queue, ledger
- Slices: company profile + GSTIN validation; document upload/batches/progress; watched folder; Google stubs;
  extraction service (one Claude call/doc) + deterministic checks; review screen (doc side-by-side); confirm
  → invoice CONFIRMED + ledger journal + optional counterparty rule; duplicate detection; audit; ledger + TB + CSV.
- Key files: `company/*`, `documents/*`, `extraction/*`, `invoice/*`, `ledger/*`, V2 migration, `frontend/app/{company,inbox,review,invoices,ledger,rules}`.
- Gate: `scripts/gate-p1.sh` (tests, build, boot fresh DB, set profile, upload 3 fixture PDFs as a batch,
  wait for batch, assert extracted invoice numbers/GSTINs match fixtures, confirm all, assert trial balance balances).
- User test: Company profile → save; Inbox → drop `fixtures/invoices/*.pdf`; Review queue → check & confirm; Ledger.

## P2 — GST recompute + explain + exports + CA pack
- Slices: Gstr3bCalculator (3.1, 3.2, 4, 6.1 set-off), Gstr1Calculator (B2B, B2CL, B2CS, EXP, CDNR, HSN, DOC);
  explain endpoint (rule + ref + source invoices) and clickable UI; GSTR-1 JSON; Excel; CA pack zip; filing
  history + period lock.
- Gate: `scripts/gate-p2.sh` (unit tests with hand-computed expectations; boot; seed confirmed invoices via API; assert 3B figures; download JSON/xlsx/zip and check entries).
- User test: GST page → pick month → click any number.

## P3 — CA scrutiny + 2B ITC match + alerts
- Slices: upload CA's filed 3B JSON (portal format) or typed figures (PDF via Claude parse → user confirms);
  diff table; questions generator (deterministic templates, optional LLM polish); 2B JSON import; ITC match
  (exact/fuzzy on GSTIN+inv no+amount); alerts (not in 2B, duplicate, RCM unpaid).
- Gate: `scripts/gate-p3.sh`.

## P4 — TDS + payroll
- Slices: TDS sections table (194C 1%/2%, 194J 2%/10%, 194I, 194H, 194Q) with thresholds; user-confirmed section
  per vendor rule; TDS register; 192 salary from payroll CSV (new regime slab calc); 26Q/24Q CSV data; threshold alerts.
- Gate: `scripts/gate-p4.sh`.

## P5 — Bank reconciliation
- CSV/XLS statement import (column mapping), match against invoices (amount ± tolerance, date window, name), manual match.

## P6 — Compliance calendar + month-close checklist
- Generated due dates per FY (GSTR-1 11th, 3B 20th, TDS 7th, 24Q/26Q quarterly, PF/ESI 15th, AOC-4, MGT-7A, DIR-3 KYC, ADT-1, advance tax, ITR-6) with status; checklist per month.

## P7 — Learning layer
- Walkthroughs on own data, "why" notes, Q&A with citations over local corpus, DIY mode.

## P8 — Gmail/Drive integration
- OAuth flow + Gmail label/Drive folder pollers behind interfaces; mocked in tests; disconnected until user adds credentials.

## P9 — Completeness & hardening
- Slices: balanced journals for bank payments/receipts (incl. customer net-of-TDS), TDS payable (deduct + deposit) and payroll; Playwright (headless Chromium, playwright-core) UI gate with stubbed extraction covering profile -> upload -> review/confirm -> GST explain, and the UI->API proxy; UI polish (Indian grouping, month/FY pickers, empty states, error toasts, STUB/ASSUMED labels); export credit notes (CDNUR), cancelled documents in Table 13, QRMP warning, old-regime flag.
- Gate: `scripts/gate-p9.sh` (no LLM spend; builds the UI into `.next-gate` and proxies to the gate backend, never touching the running app's `.next`).

## P10 — Tax-correctness audit fixes
- Slices: cash-minimising set-off (Rule 88A + Circular 98/17/2019); 4A(5) from matched GSTR-2B lines (provisional without 2B, Sec 16(4) time bar, ISD 4A(4)); 2B per-head matching incl. CDNR/B2BA/ISD/IMPG; RCM time of supply (Sec 13(3)); 194I monthly threshold, 194J director fees, per-section no-PAN rate, salary no-PAN; DIR-3 KYC 3-year cycle with directors; FY-aware TDS form names (Forms 138/140/144/130/131); LUT/15CA/Form 144/MSME-1/GSTR-9C calendar items; GSTR-1 Table 8 buckets, Table 13 series, HSN blocker, B2CL notes in CDNUR, 9B netting; 3.2 composition/UIN, Table 5 split; RCM CGST=SGST split; import-of-goods customs payable; credit notes reduce outstanding; corpus updates.
- Gate: `scripts/gate-p10.sh` (no LLM spend).

## P11 — ITC claimed once, 2B decisions, advances, portal sync
- Built (see capabilities.md › Assumed (P11)); gate `scripts/gate-p11.sh` (no LLM spend).

---

# GST invoice pack — master cross-repo plan (P12–P16)

Build branch `feature/gst-invoice-pack-20261206-1345-v0.1` in account0, inbox0 and zer0. This section is the master
plan; inbox0 `spec/roadmap.md` and zer0 `spec/roadmap.md` carry matching entries that point here. Capabilities:
capabilities.md C16–C23; HOW: architecture.md › GST month pack, agent.md › GST month pack; inbox0
`spec/capabilities/{multi-mailbox,invoice-finder,mcp-server,zer0-signin}.md`; Zer0 `spec/identity.md` › contract
v1.1. Shared names (must match in all three repos): tools `find_invoices`, `get_invoice_document`,
`list_mailboxes`, `collect_month`, `month_summary`; scope `inbox0:invoices.read`; claims `act` (`{"sub":"account0"}`)
and `scope`; token types `urn:ietf:params:oauth:token-type:jwt` and `urn:zer0:params:oauth:token-type:delegation`.

Scope note (user): account0's other features (P1–P11) are built but untested; these phases do not change them and do
not gate them beyond compile/boot — except that their migrations must keep applying (P15).

## P12 — GST month pack via manual upload (account0 only, local, SQLite)
- Goal: the user uploads a month's invoices (PDF/images) into account0 and gets the month pack — In/Out lists,
  totals and GST summary, sources, exclude/restore/flip, FX, skipped non-invoices, dedupe — and downloads the ZIP
  for the CA. Every LLM call now goes through router0.
- Capabilities: C16 (all of it), plus the router0 transport for every LLM call (C14 ledger and cap unchanged).
- Independent slices (disjoint paths):
  | Slice | Owns | Depends on |
  |---|---|---|
  | `router0-transport` | `llm/Router0HttpTransport.java`, `llm/PdfPageRenderer.java`, `llm/LlmProperties.java`, `llm/LlmGateway.java` (provider/request id into the ledger), delete `llm/AnthropicHttpTransport.java`, `application.yml` `account0.llm.*`, `.env.example`, `src/test/.../llm/*` (fake router0 HTTP server: 200, 429+Retry-After, 402, 404, 413, `length`) | — |
  | `pack-data` | `db/migration/V13__gst_pack.sql` (incl. `llm_call.provider/request_id`), `gstpack/PackRepository.java` | — |
  | `pack-ingest` | `gstpack/PackIngestService.java`, `extraction/ExtractionPrompt.java` (additive fields), `extraction/ExtractionMapper.java` (`our_role`, skip kinds), hook in `documents/ExtractionWorker.java` (call `afterExtraction` for `GST_PACK_*` documents) | `pack-data` (table contract above) |
  | `pack-api-view` | `gstpack/PackController.java`, `gstpack/PackViewService.java` | `pack-data` |
  | `pack-zip` | `gstpack/PackZipService.java` | `pack-data` |
  | `pack-ui` | `frontend/app/gst-pack/page.tsx`, `frontend/lib/gstpack.ts`, nav link in `frontend/app/layout.tsx`, `frontend/tests/gstpack.test.ts` | API contract (architecture.md) |
  | `fixtures-gate` | `backend/src/test/java/.../fixtures/GstPackFixtures.java` → `fixtures/gst-pack/*.pdf|png` + `fixtures/gst-pack/expected.json`, `scripts/gate-p12.sh`, `scripts/gate_p12.py`, `scripts/ui_p12.mjs` | contracts only |
- Fixtures (fictional tenant "Acme Analytics Pvt Ltd", GSTIN 29-state, never smallTech): (1) In, intra-state
  CGST+SGST; (2) In, inter-state IGST; (3) a re-sent copy of (2) with different bytes; (4) In, USD SaaS invoice, no INR
  printed; (5) In, PNG photo of a bill naming us without our GSTIN; (6) Out, our B2B sales invoice (IGST); (7) Out,
  our export invoice under LUT in USD printing an INR total; (8) a proforma invoice; (9) In, dated 2026-10-28.
- Gate: `./scripts/gate-p12.sh` = `run_unit_tests` (gradle + node tests + next build) + boot on a fresh SQLite DB
  with the **real** `ACCOUNT0_LLM_API_KEY` from `.env` → `/api/llm/ping` OK through router0 (cheap model) →
  `GET {ACCOUNT0_LLM_BASE_URL}/models` lists `ACCOUNT0_LLM_MODEL` → set the Acme profile → upload fixtures 1–9 into
  2026-11 (real extraction, 9 Sonnet calls) → `gate_p12.py` asserts against `expected.json`: 2026-11 In = {1, 2, 4,
  5} with (2)+(3) one row with 2 sources, Out = {6, 7}, (8) skipped with a reason, (9) in 2026-10 with basis
  INVOICE_DATE, (4) `inrKnown=false` + RCM marked, (7) INR total = printed value, In/Out totals and GST paid/collected
  equal to the paise; re-uploading fixture (1) adds a MANUAL source and no LLM call (usage count unchanged); flip
  (5) → Out moves exactly its amounts; exclude/restore; ZIP has `In/` 3 PDFs (fixture 4 included, 5 now Out),
  `Out/` 3, expected file names, `summary.xlsx` In/Out row counts and totals equal to the month view, README
  `DRAFT` note → `node scripts/ui_p12.mjs` (playwright-core, against the gate UI build) opens `/gst-pack?period=2026-11`
  and asserts party names, the In total text, "Skipped (not invoices)" with the proforma reason, and the three
  labelled stubs.
- How the user tests it: `./run.sh` → http://127.0.0.1:3710 → Company profile (your real GSTIN + legal name) → **GST
  pack** → month November 2026 → **Upload invoices** → drop this month's PDFs (incl. sales invoices sent from
  sai@smalltech.in) → watch rows move from Processing to In/Out → check totals, flip a row, exclude one, enter an FX
  rate on a USD row → **Download ZIP** and open `summary.xlsx`. Labelled stubs (non-functional, badge "Coming in
  P14/P16"): **Collect month from Gmail**, **Share with CA**, **Gap hints**.

## P13 — inbox0: multi-mailbox + invoice finder + MCP + Zer0 sign-in (inbox0 repo)
- Goal and slices: inbox0 `spec/roadmap.md` › Phase 4 (P13). Gate there: `./scripts/gate-p13.sh` (fake Gmail + fake
  Zer0 issuer, one real router0 call) plus the live check after the user connects real mailboxes.
- account0 work: none.

## P14 — Zer0 token exchange + agent links; account0 Zer0 sign-in, MCP and "Collect month" (zer0 + account0)
- Goal: in account0 the user signs in with Google via Zer0, clicks **Collect month**, watches live progress, and the
  month pack fills from the connected inbox0 mailboxes; the same works from Slack ("collect November invoices").
- Zer0 slices: zer0 `spec/roadmap.md` › Phase 4 (token exchange, delegation grants, revocation, agent-link table +
  admin page, discovery update, registration of `account0` and `inbox0` as OIDC clients and MCP servers in local
  config). Gate there.
- account0 slices (disjoint):
  | Slice | Owns | Depends on |
  |---|---|---|
  | `zer0-auth` | `zer0/*` (properties, issuer/JWKS, token verify, login controller, `SessionFilter`, `TokenExchangeClient`, `DelegationStore`), `common/Tenant.java` (request-scoped + `runAs`), `V14__zer0_collection.sql` (tenant.zer0_slug, app_user, web_session, gst_collection_run), `src/test/.../zer0/*` (FakeZer0 incl. token exchange + revoke) | Zer0 v1.1 contract (identity.md) — build against it, integrate at gate |
  | `mcp-server` | `mcp/McpController.java`, `mcp/McpTools.java`, tests | `zer0-auth` (identity verifier interface) |
  | `collection` | `gstpack/CollectionService.java`, `gstpack/CollectionWorker.java`, `gstpack/Inbox0McpClient.java`, `/collect` + `/collections/{id}` in a new `gstpack/CollectionController.java`, tests with a fake inbox0 MCP server | `pack-ingest` (P12), `zer0-auth` (exchange client interface) |
  | `ui-p14` | `frontend/app/login/page.tsx`, `frontend/app/gst-pack/CollectPanel.tsx` (replaces the stub), signed-in header/menu in `frontend/app/layout.tsx`, `next.config.mjs` rewrites for `/auth/*` and `/mcp` | API contract |
  | `e2e-p14` | `fixtures/gst-pack/gmail/` (2 fake mailboxes: `tools@acme.test`, `admin@acme.test`; emails incl. one in Sent, an HTML receipt, a resend of fixture 2 in the other mailbox, a proforma), `scripts/p14/{seed-zer0.sql,mint_identity.py,start-stack.sh}`, `scripts/gate-p14.sh`, `scripts/gate_p14.py` | contracts only |
- Gate: `./scripts/gate-p14.sh` = unit tests (`./gradlew test` incl. FakeZer0: sign-in state/nonce/PKCE, ID token
  checks, delegation exchange at sign-in, MCP identity checks wrong aud/iss/tenant/expired/viewer-vs-editor,
  exchange refusals mapped to plain reasons) + `start-stack.sh`: local Zer0 from `../zer0` on local Postgres
  (`zer0_p14`, signing key generated by the gate), seeded by `seed-zer0.sql` (tenant `acme`, person `u_gate`, roles
  account0 editor + inbox0 viewer, agent link account0→inbox0 with `inbox0:invoices.read`, clients `account0` and
  `inbox0`); local inbox0 from `../inbox0` with `AGENT_GMAIL_FAKE_DIR=$ROOT/fixtures/gst-pack/gmail` and the fake
  mailboxes seeded for `acme`/`u_gate`; account0 on a fresh DB with the real router0 key → `gate_p14.py`: mints an
  `X-Zer0-Identity` (aud `account0`, tenant `acme`, sub `u_gate`, roles `["editor"]`) as Zer0 would for Slack, calls
  account0 `POST /mcp` `collect_month 2026-11` → asserts run DONE, counters (mailboxes 2/2, emails found = fixture
  count, invoices extracted, 1 skipped, 1 duplicate), pack rows with `source.kind=GMAIL`, mailbox and email link,
  the HTML receipt present as a PDF row; `month_summary` figures equal the month view; a second `collect_month`
  fetches 0 documents and makes 0 LLM calls; disabling the link in Zer0 (SQL) → `collect_month` result isError with
  Zer0's link reason and inbox0's `document_fetches` unchanged.
- How the user tests it: run local zer0 (`./mvnw spring-boot:run`, Google sign-in configured), inbox0 and account0
  with the P14 env (`.env.example`). In Zer0 `/admin/t/smalltech`: give yourself account0 editor + inbox0 viewer;
  `/admin/t/smalltech/agent-links`: enable **account0 → inbox0** with "Read invoices". In inbox0 connect
  tools@smalltech.in and admin@smalltech.in (P13). In account0 **Sign in with Google** → GST pack → November 2026
  → **Collect month** → watch "Mailboxes 2/2 · Emails 37 · Invoices 21…" tick up → rows show "Gmail ·
  tools@smalltech.in" with a link that opens the email. Slack (needs Zer0 deployed or tunnelled): "@Zer0 collect
  November invoices" → Confirm → reply with counts and the account0 link. Labelled stubs: **Share with CA**, **Gap
  hints**.

## P15 — Hosted: Postgres + GCS, Terraform, Cloud Run, Zer0 prod registration (infra + account0 + inbox0 + zer0 config)
- Goal: account0 at `https://account0.smalltech.in` and inbox0 at `https://inbox0.smalltech.in` run on Cloud Run with
  Cloud SQL and (account0) a GCS bucket, signed in via production Zer0, and reachable from Slack.
- Slices (disjoint):
  | Slice | Owns | Depends on |
  |---|---|---|
  | `a0-postgres` | translated `db/migration/V1..V15`, `V16__postgres_baseline_check.sql`, datasource config, SQL dialect sweep in repositories, `scripts/sqlite-to-postgres.py`, `scripts/lib.sh` (gate DB = fresh Postgres database per run) | — |
  | `a0-docstore` | `documents/DocumentStore.java`, `LocalFolderStore.java`, `GcsStore.java` (+ test against a fake GCS HTTP server), callers switched in `documents/DocumentService.java` | — |
  | `a0-deploy` | `Dockerfile` (multi-stage: Gradle bootJar + Next standalone; JRE 25 + Node 22.16 runtime), `deploy/deploy.sh`, `.github/workflows/{ci,deploy}.yml`, `deploy/start.sh` | — |
  | `i0-postgres-deploy` | inbox0: see inbox0 roadmap › Phase 5 (P15) | — |
  | `infra` | infra repo: `gcp/ai-agent-boilerplate0/product_account0.tf`, `product_inbox0.tf` (Cloud Run services with `default_uri_disabled`, domain mappings, invoker allUsers, secrets, bucket `account0-documents`, deployer WIF bindings for smallTechOrg/account0 and smallTechOrg/inbox0), `platform_sql.tf` (databases `account0`, `inbox0`; users `account0_app`, `inbox0_app`), `platform_runtime_accounts.tf` (runtime SAs `account0-run`, `inbox0-run` + secret lists; zer0 list gains `zer0-mcp-token-account0`, `zer0-mcp-token-inbox0`, `zer0-oidc-secret-account0`, `zer0-oidc-secret-inbox0`) | — |
  | `zer0-registration` | zer0: `deploy/deploy.sh` `MCP_AGENTS` += `account0|https://account0.smalltech.in/mcp`, `inbox0|https://inbox0.smalltech.in/mcp`; `ZER0_OIDC_CLIENTS` += the two callback URLs; `ZER0_AGENT_LINK_SCOPES` | zer0 Phase 4 merged |
  Secrets (values never in git): account0 — `account0-db-password`, `account0-llm-api-key`, `account0-zer0-client-secret`, `account0-mcp-token`, `account0-secret-key`, and read access to `inbox0-mcp-token-account0`; inbox0 — see inbox0 roadmap.
- Gate: `./scripts/gate-p15.sh` (account0) = `./gradlew compileJava` + boot on a fresh **local Postgres** database
  (`ACCOUNT0_DB_HOST=127.0.0.1`, db `account0_gate_<rand>`): all migrations V1–V16 apply, `/health` UP → the P12
  flow (`gate_p12.py`, real router0) on Postgres + `GcsStore` test → `docker build .` → after the deploy workflow
  ran: `./scripts/smoke-hosted.sh https://account0.smalltech.in` (`/health` UP with db=postgres, `/mcp` without
  bearer → 401, `/auth/zer0/login` → 302 to the production Zer0 issuer). Infra: `terraform -chdir=gcp/ai-agent-boilerplate0
  plan` shows only additions for the two products (no replace/destroy) before `apply`.
- How the user tests it: open https://account0.smalltech.in → Sign in with Google → set the company profile → GST
  pack → upload one invoice → Download ZIP. In https://inbox0.smalltech.in connect the two mailboxes. In Zer0 admin
  enable the agent link. Back in account0 **Collect month**. In Slack: "@Zer0 how many invoices do we have for
  November?" (month_summary) and "@Zer0 collect November invoices".

## P16 — CA share link + gap hints (account0)
- Goal: the user sends the CA a link; the CA opens the month and downloads the ZIP without logging in; the user sees
  who opened it (view / ZIP / single PDF) and revokes it; the month page warns about missing vendor invoices, sales-number
  gaps, expected documents (Google Cloud built in) and body-only receipts whose vendor link has expired.
- Slices (disjoint; contract = architecture.md › GST month pack, P16 rows):
  | Slice | Owns | Depends on |
  |---|---|---|
  | `share-backend` | foundation: `db/migration/V17__ca_share.sql` (all four tables), `common/AppClock.java` (+ offset refusal), `/health` schemaVersion 17 + P15 test/gate expecting V1..V17; `gstpack/ShareLinkService.java`, `gstpack/CaController.java` (incl. `items/{id}/document`, headers, X-Forwarded-For IP), rate limiter, `SessionFilter` `/api/ca/**` carve-out | — |
  | `hints-backend` | `gstpack/GapHintService.java`, `gstpack/ExpectedDocs*` (built-in + CRUD routes), `hints`/`hintsDismissed`/`stubs` in the month view, dismiss route | V17 + `AppClock` (by contract; built in parallel) |
  | `frontend` | `frontend/app/gst-pack/SharePanel.tsx`, `HintsPanel.tsx` (incl. Expected documents editor), stub removal in `gst-pack/page.tsx`, `frontend/app/ca/[token]/page.tsx` | API contract |
  | `gate-p16` | `scripts/p16/seed-packs.sql`, `scripts/gate-p16.sh`, `scripts/gate_p16.py`, `scripts/ui_p16.mjs` | contracts only |
- Gate: `./scripts/gate-p16.sh` (no LLM spend) = unit tests + boot on fresh local Postgres + seed (tenant 1, "Acme
  Analytics Pvt Ltd": In "Cloudly Software Pvt Ltd" INCLUDED Aug/Sep/Oct 2026; In "Google Cloud India Pvt Ltd"
  invoice Aug, Sep, Nov, not Oct; Oct Out INV-0036..0039 and In "Notion Labs Inc" from GMAIL mailbox tools@acme.test,
  `body_render`, email 40 days before collection; Nov Out INV-0040..0042, 0044..0046, In Google Cloud India and
  "Paperstack LLP", no Cloudly) → `gate_p16.py`:
  - hints(2026-11) texts exactly ["No invoice from Cloudly Software Pvt Ltd this month (seen Aug, Sep, Oct)",
    "INV-0043 missing between INV-0042 and INV-0044"]; hints(2026-10) exactly [EXPECTED_DOC `google-cloud` ("…for
    October 2026…"), BODY_ONLY Notion] (Google Cloud recurring hint suppressed); dismiss one → gone, `hintsDismissed` 1.
  - expected docs: disable `google-cloud` → its Oct hint gone, re-enable → back; add a custom entry → its hint
    appears; delete it → gone; delete `google-cloud` → 400.
  - share link: create → `GET /api/ca/{token}` 200 without cookie (X-Forwarded-For + User-Agent sent), figures equal
    the owner's view, no mailbox/email link in the JSON; ZIP entry list = owner's; one `documentUrl` returns the file,
    another month's item → 404; access log shows VIEW, DOWNLOAD, DOCUMENT with the X-Forwarded-For first hop and UA;
    `expiresInDays` 0 and 91 → 400; revoke → 410, nothing new logged.
  - expiry: a link with `expiresInDays=1`, restart with `ACCOUNT0_CLOCK_OFFSET_DAYS=2` → 410; startup with the offset
    and an https `ACCOUNT0_PUBLIC_URL` is refused with the AppClock message.
  - `node scripts/ui_p16.mjs`: `/ca/<token>` shows company, In total, Download ZIP; expired link shows `ca-expired`;
    owner page has `share-panel`/`hints-panel`, no `stub-share`/`stub-hints`.
- How the user tests it: GST pack → November → **Share with CA** → copy the link → open it in a private window (no
  login) → open a row's PDF, Download ZIP → back in account0 the link shows the accesses with time/IP/browser →
  **Revoke** → the private window shows "This link has expired". The Gap hints panel lists the missing Cloudly invoice
  and INV-0043; October shows the Google Cloud and Notion hints; **Dismiss** one; toggle Google Cloud in Expected
  documents.

## Later (stubs only)
- **CA custom Excel template (C22)**: upload once; one LLM call maps template columns to pack fields (Human-in-the-loop:
  user confirms the mapping); ZIP gains the filled template. Gate to be specified when scheduled.
- **Google Workspace domain-wide delegation (C23)**: inbox0 reads an admin-allowlisted set of mailboxes with a
  service account and DWD (admin consent once); per-mailbox consent stays as fallback. Gate to be specified.

- Assumed: P12 gate fixtures are generated by code (PDFBox) with known values, so the expected totals are exact; the
  photo fixture (5) is rendered to PNG with mild rotation/noise to exercise the image path.
- Assumed: P14's gate impersonates Zer0's MCP call by minting the identity with the signing key it gave the local
  Zer0; Slack itself is tested by the user (it needs a public URL).

