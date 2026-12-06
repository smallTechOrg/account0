# Account0

Local-first AI back-office and compliance co-pilot for a small Indian Private Limited company
(GST monthly filer, LUT exports, RCM imports of services). Organise books, independently recompute
what your CA files, and learn the process.

## Prerequisites
- JDK 25 (`java -version`); no Maven/Gradle install needed (wrapper committed).
- Node 22.16.0 via asdf (`.tool-versions`): `asdf install nodejs 22.16.0`.
- `.env` in repo root (see `.env.example`): `ACCOUNT0_LLM_API_KEY` (a router0 `r0-sk-…` service token); optional
  `ACCOUNT0_LLM_BASE_URL` (default `https://api.router0.smalltech.in/v1`), `ACCOUNT0_LLM_MODEL` (`claude-sonnet-5-5`),
  `ACCOUNT0_LLM_CHEAP_MODEL` (`claude-haiku-5-5`), `ACCOUNT0_LLM_MAX_PDF_PAGES` (`8`), `ACCOUNT0_TIMEZONE` (`Asia/Kolkata`).
  Every LLM call goes through router0 (OpenAI-compatible chat completions; PDFs are sent as page images plus their
  text layer). `ACCOUNT0_ANTHROPIC_*` are no longer read.

## Run
```bash
./run.sh            # backend http://127.0.0.1:8710 + UI http://127.0.0.1:3710
./run.sh backend    # backend only
```
Data lives in `data/` (SQLite `data/account0.db`, documents, watched inbox `data/inbox/`).

## Gates (per phase)
```bash
./scripts/gate-p0.sh   # tests, build, fresh-DB boot, /health, real LLM key check
./scripts/gate-p1.sh   # + real extraction of fixture invoices, review/confirm, ledger
./scripts/gate-p2.sh   # + GSTR-3B/GSTR-1 recompute, exports, CA pack
./scripts/gate-p3.sh   # + CA scrutiny (real PDF transcription), 2B ITC match, alerts
./scripts/gate-p4.sh   # + TDS register/26Q, payroll Sec 192/24Q
./scripts/gate-p5.sh   # + bank statement import & reconciliation
./scripts/gate-p6.sh   # + compliance calendar & month-close checklist
./scripts/gate-p7.sh   # + learning layer (real grounded Q&A, walkthroughs, DIY coaching)
./scripts/gate-p8.sh   # + Google Gmail/Drive (unconnected; OAuth flow tested with a mock)
./scripts/gate-p9.sh   # + ledger postings for bank/TDS/payroll, headless-browser UI flow (stubbed extraction, no LLM spend)
./scripts/gate-p10.sh  # + tax-audit fixes: set-off, 2B-limited 4A(5), RCM time of supply, 194I monthly, DIR-3 KYC cycle (no LLM spend)
./scripts/gate-p11.sh  # + ITC claimed once, 2B decisions, advances, portal sync (no LLM spend)
./scripts/gate-p12.sh   # + GST month pack: real router0 extraction of 9 fixtures, In/Out, dedupe, flip/exclude, ZIP, browser check
```
The P9 UI gate drives headless Chromium via `playwright-core`; it uses a cached Playwright Chromium (`npx playwright-core install chromium` if none is present, or set `PLAYWRIGHT_CHROMIUM` to a Chrome binary).
Backend tests only: `cd backend && ./gradlew test`. Frontend: `cd frontend && npm test && npx next build`.

## GST month pack
Open http://127.0.0.1:3710/gst-pack (nav **GST pack**) after setting your Company profile (GSTIN + legal name). Pick
the month, **Upload invoices** (PDFs/images, purchase and sales), and each file is read by the model through router0
and lands in **In** (purchases) or **Out** (sales) with totals and a GST summary; duplicates merge into one row with
several sources, non-invoices (proformas, quotes) are listed under "Skipped (not invoices)". Flip In/Out, exclude or
restore a row, enter an FX rate for foreign-currency rows, then **Download ZIP** (`In/`, `Out/`, `summary.xlsx`,
README) for your CA. Collect from Gmail, Share with CA and Gap hints are labelled stubs for later phases.

## Docs
`spec/capabilities.md`, `spec/architecture.md`, `spec/agent.md`, `spec/roadmap.md`, `NOTES.md` (build journal).

## Gmail / Google Drive (optional)
Add `ACCOUNT0_GOOGLE_CLIENT_ID` / `ACCOUNT0_GOOGLE_CLIENT_SECRET` to `.env` (see `.env.example`), restart, then Inbox -> "Connect Google (read-only)". Built and tested against a mock only.
