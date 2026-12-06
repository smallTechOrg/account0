# NOTES — harness-friction journal
Run start: 2026-11-10 03:47 (autonomous overnight build, branch feature/account0-20261110-0347-v0.1)

- 03:50 `gradle wrapper` failed URL validation of services.gradle.org (307 redirect); used `--no-validate-url` with the cached 9.8.1 distribution. Wrapper works.
- 03:52 A Bash heredoc containing regex (`\B(?=...)`) tripped the harness rm-safety parser; switched to the Write tool for TS files.
- 03:55 Flyway (Boot 3.5.7 managed) handles SQLite with flyway-core alone — no extra module needed.
- 03:58 P0 gate green incl. real Haiku 5.5 ping with workspace header.
- 04:10 P1: first real extraction run on 4 generated fixtures (B2B sale, LUT export in USD with INR equivalent, inter-state purchase, foreign SaaS vendor) — all fields matched expected on first attempt; ~$0.02/document with Sonnet 5.5, ~7 s/document.
- 04:10 Decision: RCM invoices store OUR tax liability in the tax columns and keep total = amount payable to vendor; checks + ledger handle this explicitly.
- 04:25 P2: 3B set-off implemented per Sec 49/49A + Rule 88A (IGST credit first → IGST, CGST, SGST). Assumed: 17(5)-blocked ITC is reported in 4A then reversed in 4B(1) per Circular 170/02/2022. GSTR-1 JSON shape is best-effort (offline tool); flagged in UI.
- 04:25 Next.js rewrites are resolved at build time, so the gate's UI smoke test only checks pages render (200), not proxying to the gate's alternate backend port.

- 04:15 P3 compile fix: added DocumentService.ingestReference (source/status REFERENCE, never queued for extraction). Gate P3 green first try incl. real Claude transcription of a generated filed-3B PDF.
- 04:35 P4: first payroll test caught my own off-by-one (months remaining from April is 12, not 11) - good reason to keep hand-computed expectations in tests.
- 04:50 macOS `sed -i`/`;`-chained substitutions repeatedly failed ("unescaped newline"); used small python3 edit scripts instead.
- 05:05 P7 retrieval: plural stemming made "good" match "goods" (194Q) so an off-topic question reached the LLM; fixed with a query-coverage rule (>=2 of >=3 typed words must hit). Off-topic now declines with zero LLM spend (asserted in gate-p7).
- 05:20 P8: no Google credentials exist, so the Gmail/Drive HTTP transport is UNVERIFIED against live Google; OAuth flow, token encryption, dedupe, refresh and disconnect are tested against an in-memory fake.
- Gate cost for a full re-run of gates 0-8 is roughly $0.15 (P1 extraction of 4 invoices dominates; P3 one PDF transcription; P7 two Q&A calls).

- P9 (08:2x): first browser run of the real UI found no app bugs (my selectors only: "Review" matched the sidebar link, "Tax treatment" matched a flag). One real bug found by reading the UI while adding postings: the Ledger journal always linked `/review/<ref_id>` — wrong for bank/TDS/payroll journals; now links by ref type.
- P9: `next build` rewrites are fixed at build time, so the gates now build the UI into `.next-gate` with `ACCOUNT0_BACKEND_URL` = the gate backend; this also means a gate run never overwrites the `.next` of a running `./run.sh` UI. Real UI->API proxy is therefore tested end to end.
- P9: extraction is stubbed in the UI gate by env `ACCOUNT0_LLM_STUB_FIXTURE` (a `@Primary` transport returning a fixed JSON). Gate P9 spends no tokens; gates P1/P3/P7 still spend (~$0.15 total for 0-9).
- Cosmetic: macOS `sed -i` again needed `''`; python edit scripts used instead.

- P10 (08:4x-09:3x): fixed the independent tax-correctness audit. WebSearch verified the UNCERTAIN items: Form 131 = old 16A (official FAQ), s.397(2) no-PAN rule (5% floor for 194Q kept, exact mapping marked "verify with CA"), DIR-3 KYC 3-year cycle by 30 June (first-cycle anchoring unclear in sources -> UI says verify with CA), Code on Social Security in force 21 Nov 2025 (due dates unverified -> citation only). s.393 payment codes come from secondary blogs -> labelled verify with CA. Item numbering (#27) left unchanged.
- P10: the RCM time-of-supply fix moves an unpaid RCM invoice to invoice+61 days; the fixture Atlas invoice is now seeded with `rcm_paid_on` = invoice date in the gates/tests (assertions unchanged). gate_p6 count 85 -> 94 (new calendar items + one 15CA event).
- P10: all gates p0-p10 green on the first full run after the changes; P1 extraction cost $0.079.

## HANDOFF (final, phases 0-10 built)
- Done and gated GREEN (last full run 2026-11-10, p0 with unit tests + UI build, p1-p10 with SKIP_UNIT=1): P0-P10. Run `./scripts/gate-pN.sh` (SKIP_UNIT=1 skips tests/build).
- Run: `./run.sh` -> UI http://127.0.0.1:3710, API http://127.0.0.1:8710. Flyway migrations V1..V10. After pulling this phase RESTART the backend (new V10 migration: invoice.rcm_paid_on / nil_type / buyer_kind) and rebuild the UI (`cd frontend && npx next build`).
- P10 (tax audit) changed numbers: 3B set-off now minimises cash; 4A(5) comes from matched GSTR-2B lines when 2B is imported (else PROVISIONAL); RCM tax goes to the month of its time of supply (enter the payment date on RCM invoices!); 194I is per month (₹50k); 194J_DIR new; no-PAN 5%/20%; DIR-3 KYC needs directors recorded (Calendar > Directors); GSTR-1 JSON is refused while an HSN/SAC is missing. Details: the "Assumed (P10)" lines in spec/capabilities.md; regression tests in P10AuditFixesTest.
- Known gaps / ideas for next session:
  1. Gmail/Drive transport never run against live Google; needs a real OAuth client to verify (see README).
  2. Tax assumptions are the `Assumed:` lines in spec/capabilities.md - have the CA review them (esp. P10: s.393 codes, DIR-3 first cycle, no-PAN mapping, RCM +61 days).
  3. Not computed (notes only): Rules 42/43 common-credit reversal, Rule 37 180-day reversal (note when bank data exists), GSTR-1 Table 11 advances, Sec 195 TDS, old-regime salary, surcharge >50L, professional tax. QRMP only warns.
  4. 2B: POSSIBLE_MATCH / AMOUNT_MISMATCH lines cannot be "accepted" by the user yet (they are left out of 4A(5)); an invoice claimed provisionally (no 2B) and later matched in another month's 2B can be double counted.
  5. Ledger (#22 rest): no PF/ESI postings, salary payable not cleared by bank, no forex gain/loss or bank charges, challan suspense not reconciled with bank lines.
  6. GSTR-1 JSON is best-effort portal shape - validate in the offline tool. UI e2e covers one happy path; P10 UI changes are only smoke-tested (HTTP 200).

## Build: GST invoice pack (SMA-155) — run start 2026-12-06 13:45 IST, branch feature/gst-invoice-pack-20261206-1345-v0.1 (also in inbox0, zer0)
- Intake: question tool worked for all rounds. Answers redirected scope twice (In/Out are in all mailboxes; Cloud Run in this build) — the "Direction" follow-up was worth asking: the first message and round-1 answer contradicted each other.
- router0 accepts text + image_url only, no PDF parts -> account0 must rasterise PDF pages (PDFBox) before LLM calls. Lesson: check the gateway's content-part support before speccing document extraction through it.
- gcloud CLI and Chrome were both signed out at start; user re-authenticated. Lesson: probe `gcloud sql instances list` and the dashboard login in the preflight, before intake ends.
- Secrets: Claude created router0 tokens in Chrome but the user pasted values into .env (Claude never handles token values); validated with a real call printing only OK.
- P12 (14:00-14:50): 4 slices built in parallel (router0 transport, pack backend, pack UI, fixtures+gate). Parallel generators sharing one tree hit a transient compile break (ExtractionService referenced PackIngestService before it existed); router0 slice tested in an isolated copy, fixtures slice compiled its generator with plain javac meanwhile. Lesson: when slices touch a shared compile unit, land the interface first.
- P12 real gate found one real bug on the first run: flipping a bill IN->OUT re-mapped the counterparty to our own company (party/ZIP name "Acme..."). Fixed: a flip keeps the side that is not us (GSTIN, then name); unit + API tests added.
- P12 gate brittleness: ZIP file names embed the model's party text, whose case varies by run ("SRI LAKSHMI STATIONERS" vs "Sri Lakshmi Stationers" from the photo fixture). Gate now checks names exactly against the naming rule applied to the API rows, and case-insensitively against expected.json.
- P12 cost: one gate run = 10 router0 calls (9 Sonnet extractions + 1 Haiku ping) = $0.2255; 3 runs needed. router0 reports provider "meshapi" in X-Router0-Provider.
- `next build` into a new dist dir name rewrites frontend/tsconfig.json (adds `<dist>/types/**/*.ts`); restore it after ad-hoc builds.
- WIP ItcReversals.java + V12__gst_portal_sync.sql: compile and migrate on a fresh DB (V1-V13 apply in every gate boot); untouched.
- P12 push: first `git push` failed with "RPC failed; HTTP 400" (binary fixtures ~3 MB); `git -c http.postBuffer=524288000 push` worked.
- P14 (zer0 + account0): 4 generators in parallel (zer0 all slices; account0 backend zer0-auth+mcp+collection in ONE generator to avoid the P12 shared-compile-unit race; UI; e2e/gate). Shared contracts written once to a scratch file before fan-out — UI, backend and gate lined up on the first integration run except one spec conflict.
- P14 friction: zer0 identity.md says ID tokens carry `typ: zer0-identity`, but zer0 code mints them WITHOUT typ (older fix, now an Assumed line). account0 followed the spec and sign-in failed at the gate's real callback. Fixed in account0 (ID token: typ absent or zer0-identity; MCP identity still requires it). Lesson: run the real counterpart (local zer0) early, not only the fake.
- P14 friction: zer0_test DB had a V7 from another unmerged zer0 branch (feature/agents-notify, V7__agent_notification) -> Flyway checksum mismatch; the zer0 builder reset zer0_test's schema. Whichever branch merges second must renumber its V7.
- P14: inbox0 P13 was built concurrently, so the gate uses a node fake inbox0 MCP server (scripts/p14/fake_inbox0.mjs) verifying act/scope against the real local Zer0's JWKS, reading fixtures in inbox0's FakeGmailAdapter format (shared dir fixtures/gst-pack/gmail) so the real inbox0 can use the same fixtures. python3 here has no cryptography/jwt: RS256 minting via `openssl dgst` subprocess, verification in node crypto.
- P14: removing the P12 "Collect month" stub broke scripts/ui_p12.mjs (expected stub-collect) — cross-slice test coupling; fixed. Gate cost P14: $0.1486 (6 router0 calls); P12 regression $0.2255.
- P14: local zer0 is built from a private copy into a temp dir and run from a temp cwd so ../zer0/.env (real keys) is never loaded by the gate.
- Real three-app wiring found what both gates missed: Java's HttpClient defaults to HTTP/2 and sends an h2c upgrade on plain http://; uvicorn (inbox0) then drops the POST body -> "Parse error" 400. The P14 gate used a Node fake inbox0 (handles h2c) and zer0's tests use Java fakes, so neither saw it. Fix: pin MCP clients to HTTP/1.1. Lesson: cross-language seams need one real-peer smoke test, not only contract fakes.
