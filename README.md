# Account0

Local-first AI back-office and compliance co-pilot for a small Indian Private Limited company
(GST monthly filer, LUT exports, RCM imports of services). Organise books, independently recompute
what your CA files, and learn the process.

## Prerequisites
- JDK 25 (`java -version`); no Maven/Gradle install needed (wrapper committed).
- Node 22.16.0 via asdf (`.tool-versions`): `asdf install nodejs 22.16.0`.
- PostgreSQL (from P15; local 14+ works, hosted is 17) on `127.0.0.1:5432` with trust auth for your OS user
  (Homebrew: `brew install postgresql@14 && brew services start postgresql@14`). Databases:
  `createdb account0` (the app; `./run.sh` creates it when missing) and `createdb account0_test` (unit tests; also
  created on the first `./gradlew test`). Override with `ACCOUNT0_DB_HOST/PORT/NAME/USER/PASSWORD/SSLMODE`
  (see `.env.example`).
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
Data lives in the local Postgres database `account0` (Flyway migrates it on start) and in `data/` (documents under
`data/documents/`, watched inbox `data/inbox/`). Before P15 the data was in the SQLite file `data/account0.db`; it is
no longer read. To bring it over once (the file is opened read-only and left as is):
```bash
./run.sh backend                 # once, so Flyway creates the schema in the (new, empty) account0 database; then Ctrl-C
uv run --with 'psycopg[binary]' python scripts/sqlite-to-postgres.py data/account0.db
```
It copies every table (ids kept, sequences reset), turns `document.stored_path` into the document-store key
(`<sha256>.<ext>`, the files stay in `data/documents/`), prints SQLite vs Postgres row counts per table and refuses a
target that already holds data. Connection: `ACCOUNT0_DB_*` (default local `account0`) or `--dsn postgresql://…`.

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
./scripts/gate-p15.sh   # Postgres: compile + tests, V1..V16 on a fresh DB, /health db=postgres, P12 flow (real router0), GcsStore test, docker build, HOSTED_URL smoke
```
Every gate boots the backend on a fresh local Postgres database `account0_gate_<random>` (dropped when the gate ends;
`KEEP_DB=1` keeps it) and a temp data dir, on port `GATE_PORT` (default 8799).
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

## Deploy (Cloud Run)
Hosted at https://account0.smalltech.in: Cloud Run service `account0` (project `ai-agent-boilerplate0`, `us-central1`),
one container built from `Dockerfile` — the Next.js standalone server on `$PORT` 8080 proxies `/api/**`, `/mcp`,
`/auth/**`, `/health` to the Spring Boot backend on `127.0.0.1:8710` (`deploy/start.sh` starts the backend, waits for
`/health` ok, then starts Next; SIGTERM stops both; if either dies the container exits). Database: Cloud SQL
`ai-agent-db` (db `account0`, user `account0_app`, private IP, `sslmode=require`); documents: bucket
`account0-documents`. The service account, secrets, database/user, bucket, domain mapping and public invoker are
Terraform (infra repo `gcp/ai-agent-boilerplate0/product_account0.tf`).

- Secrets (Secret Manager, values set by hand, never in git): `account0-db-password`, `account0-llm-api-key`,
  `account0-secret-key` (required), `account0-zer0-client-secret`, `account0-mcp-token`, `inbox0-mcp-token-account0`
  (mounted when they exist).
- Dry run (default; prints the gcloud commands, changes nothing): `bash deploy/deploy.sh --step deploy`
- Deploy: `bash deploy/deploy.sh --apply` (steps `deploy verify`), or from GitHub: CI green on `main` triggers
  `.github/workflows/deploy.yml`; or Actions → Deploy → Run workflow (any branch, optional dry run). Optional
  overrides as repository variables: `ACCOUNT0_ZER0_ISSUER`, `ACCOUNT0_LLM_BASE_URL`, `ACCOUNT0_LLM_MODEL`,
  `ACCOUNT0_LLM_CHEAP_MODEL`, `ACCOUNT0_INBOX0_MCP_URL`, `ACCOUNT0_ZER0_TENANT`, …
- Production Zer0: OIDC client `account0` with redirect URI `https://account0.smalltech.in/auth/zer0/callback`; MCP
  agent `account0|https://account0.smalltech.in/mcp`.
- Smoke test (read-only): `bash scripts/smoke-hosted.sh https://account0.smalltech.in` — `/health` ok (`{"status":"ok","version":"<short sha>",...}`; `version` = `ACCOUNT0_VERSION`, set by `deploy/deploy.sh`) with
  `db=postgres`, `POST /mcp` without a bearer → 401, `/auth/zer0/login` → 302 to `https://zer0.smalltech.in`.
- Rollback: `gcloud run revisions list --service account0 --region us-central1 --project ai-agent-boilerplate0`, then
  `gcloud run services update-traffic account0 --region us-central1 --project ai-agent-boilerplate0 --to-revisions <REVISION>=100`.
- Build the image locally (needs Docker): `docker build -t account0 .`
