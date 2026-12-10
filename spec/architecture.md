# Architecture

## Stack
| Layer | Choice | Rationale |
|---|---|---|
| Backend | Java 25 runtime (bytecode target 21), Spring Boot 3.5.7, Gradle 9.8.1 wrapper (committed) | User preference (Java). No global Maven/Gradle on the machine → wrapper. Boot 3.5 is the latest 3.x line. |
| Persistence | SQLite (xerial sqlite-jdbc) + Flyway migrations, Spring `JdbcTemplate` | Local-first single file DB (`data/account0.db`). JdbcTemplate over JPA: explicit SQL, no dialect issues with SQLite, easy audit. Pool size 1 + WAL + busy_timeout avoids SQLITE_BUSY. |
| Frontend | Next.js 15 (App Router, client components), React 19, TypeScript, plain CSS | User preference. Node 22.16.0 pinned via `.tool-versions` (asdf). `/api/*` and `/health` proxied to backend via `next.config.mjs` rewrites — one origin, no CORS. |
| LLM (P0–P11, replaced in P12) | Anthropic Messages API over raw HTTP (`java.net.http`) | User asked for HTTP. Header `anthropic-workspace-id` is sent on every request (required by this key). |
| LLM (from P12) | **router0** OpenAI-compatible `POST {ACCOUNT0_LLM_BASE_URL}/chat/completions` over raw HTTP (`llm/Router0HttpTransport`), bearer `ACCOUNT0_LLM_API_KEY` (an `r0-sk-…` service token). Model `ACCOUNT0_LLM_MODEL` (default `claude-sonnet-5-5`), cheap model `ACCOUNT0_LLM_CHEAP_MODEL` (default `claude-haiku-5-5`). `AnthropicHttpTransport` is deleted. | User decision: every smallTech agent's AI goes through router0 (one key ledger, failover, budgets). Raw HTTP keeps the existing no-SDK rule. |
| Documents (P0–P11) | Original files stored under `data/documents/<sha256>.<ext>`; PDFs sent to Claude as `document` blocks, images as `image` blocks | No local OCR needed. |
| Documents to the model (from P12) | router0 accepts only `text` and `image_url` parts (no PDF/file parts), so `llm/PdfPageRenderer` turns a PDF into PNG pages (PDFBox, 150 DPI, long side ≤ 2000 px, at most `ACCOUNT0_LLM_MAX_PDF_PAGES`=8) **plus** the PDF text layer (PDFBox `PDFTextStripper`, per page, ≤ 30 000 chars in total) as a text part. Images go as base64 `data:` URLs. | Page images keep layout/scans readable; the text layer gives exact digits for born-digital PDFs at almost no cost. |
| Document storage (from P15) | `documents/DocumentStore` interface: `LocalFolderStore` (`ACCOUNT0_DATA_DIR/documents`, default and local dev) or `GcsStore` (bucket `ACCOUNT0_DOCUMENTS_BUCKET`, Google Cloud Storage JSON API with the Cloud Run service account) | Cloud Run has no durable disk. |
| Persistence (from P15) | PostgreSQL 17 (Cloud SQL `ai-agent-db`, database `account0`, user `account0_app`; local dev: local Postgres) + Flyway; SQLite dropped | User decision (hosted, multi-tenant). |
| Auth (from P14) | Zer0 identity contract v1 (+ v1.1 token exchange): OIDC auth-code + PKCE sign-in, own session cookie; `X-Zer0-Identity` on MCP; RS256 verification with Nimbus JOSE + JWT | Same contract as tools0/sales0; Nimbus is what Zer0 and tools0 use. |
| Excel/PDF | Apache POI (xlsx export), PDFBox (test-fixture generation; from P12 also page rendering, text layer, image→PDF wrapping for the ZIP) | |

Ports: backend `127.0.0.1:8710`, frontend `127.0.0.1:3710` (localhost only).

## Layout
```
run.sh                     start backend + frontend
.tool-versions             nodejs 22.16.0
backend/
  build.gradle, gradlew    Gradle wrapper
  src/main/java/com/account0/
    common/                Tenant, Money (paise), AuditService, SettingsService, SystemController (/health: status ok | error (503), version = ACCOUNT0_VERSION, db, schemaVersion)
    llm/                   LlmGateway (cap + usage ledger), AnthropicHttpTransport, LlmController
    company/               company profile + GSTIN validation
    documents/             upload, storage, watched folder, batches, Google source stubs
    extraction/            prompt, Claude call, JSON parsing, deterministic checks
    invoice/               invoices, review/confirm, counterparty rules, locks
    ledger/                double-entry posting + trial balance + CSV
    gst/                   Gstr3bCalculator, Gstr1Calculator, explain, exports, CA pack, filings
  src/main/resources/db/migration/V*__*.sql
  src/test/java/...        JUnit (fake LLM transport) + fixtures generator
frontend/
  app/<route>/page.tsx     one folder per screen
  lib/                     api(), format (paise→₹)
  tests/*.test.ts          node:test unit checks
fixtures/invoices/         generated fake Indian GST invoices (PDF) used by gates
scripts/gate-*.sh          phase gate scripts (boot app, curl, assert)
spec/                      this folder
data/                      runtime (gitignored): db, documents, inbox
```

Additions for the GST month pack (P12–P16):
```
backend/src/main/java/com/account0/
  llm/        Router0HttpTransport (P12, replaces AnthropicHttpTransport), PdfPageRenderer (P12)
  gstpack/    PackRepository, PackIngestService (month, direction, dedupe), PackController (/api/gst-pack/**),
              PackViewService (lists, totals, GST summary), PackZipService (ZIP, summary.xlsx, README)   (P12)
              CollectionService + CollectionWorker (P14), Inbox0McpClient (P14)
              ShareLinkService + CaController (/api/ca/**) (P16), GapHintService + ExpectedDocs (P16)
  common/     AppClock (P16: now/today/currentMonth, test-only day offset)
  zer0/       Zer0Properties, Zer0Issuer (discovery+JWKS), Zer0Tokens (verify), Zer0LoginController
              (/auth/zer0/*), SessionFilter (tenant + role per request), TokenExchangeClient, DelegationStore (P14)
  mcp/        McpController (POST /mcp), McpTools (collect_month, month_summary) (P14)
  documents/  DocumentStore, LocalFolderStore (P15), GcsStore (P15)
backend/src/main/resources/
  db/migration/V13__gst_pack.sql (P12), V14__zer0_collection.sql (P14), V15__gst_pack_fetch_source.sql (P14 upgrade),
               V17__ca_share.sql (P16)
  prompts/    (unchanged: prompts stay Java text blocks in extraction/ExtractionPrompt.java)
frontend/app/gst-pack/page.tsx         month pack (P12), collect progress (P14), share panel (P16)
frontend/app/ca/[token]/page.tsx        CA's read-only month view (P16)
frontend/app/login/page.tsx             "Sign in with Google" via Zer0 (P14)
fixtures/gst-pack/                      generated gate fixtures (P12) + fake-Gmail emails for P14 (fixtures/gst-pack/gmail/)
scripts/gate-p12.sh .. gate-p16.sh      phase gates (+ gate_p12.py, gate_p14.py, gate_p16.py)
scripts/p14/                            local e2e helpers: seed-zer0.sql, mint_identity.py, start-stack.sh
Dockerfile, deploy/deploy.sh, .github/workflows/{ci,deploy}.yml   (P15)
```
Assumed: V15 went to the P14 vendor-PDF upgrade (fetch source on Gmail sources), so the P15 Postgres marker is V16 and
P16 uses V17.

## GST month pack (C16–C21)

### Data (V13, V14, V15, V17)
| Table | Columns | Notes |
|---|---|---|
| `gst_pack_item` (V13) | `id`, `tenant_id`, `period` (YYYY-MM), `direction` (`IN`/`OUT`/null), `direction_source` (`GSTIN`/`NAME`/`AI`/`MAILBOX`/`USER`), `period_source` (`INVOICE_DATE`/`EMAIL_DATE`/`UPLOAD_MONTH`), `status` (`PROCESSING`/`INCLUDED`/`EXCLUDED`/`SKIPPED`/`FAILED`), `exclude_reason`, `skip_reason`, `forced_include` (0/1), `document_id` → document, `invoice_id` → invoice (null when skipped/failed), `dedupe_key`, `created_at`, `updated_at` | UNIQUE (`tenant_id`, `dedupe_key`) where `dedupe_key` is not null. Figures are read from the linked `invoice` (one source of truth). |
| `gst_pack_source` (V13) | `id`, `tenant_id`, `item_id`, `kind` (`MANUAL`/`GMAIL`), `mailbox`, `message_id`, `thread_id`, `attachment_id` (inbox0's stable part id, or `body`), `email_link`, `email_date`, `email_subject`, `email_from`, `uploaded_by`, `collection_run_id`, `document_id`, `collected_at`; V14 `direction_hint`; V15 `fetch_source` (`attachment`/`hosted_link`/`body_render`, NULL for MANUAL), `link_host` (host only, NULL unless `hosted_link`) | UNIQUE (`tenant_id`, `kind`, `mailbox`, `message_id`, `attachment_id`) for GMAIL. Duplicates add a source row to the surviving item. On a vendor-PDF upgrade `document_id`, `fetch_source`, `link_host` are updated in place. |
| `llm_call` (V13 adds) | `provider`, `request_id` (from `X-Router0-Provider` / `X-Router0-Request-Id`) | nullable; old rows keep null. |
| `tenant` (V14 adds) | `zer0_slug` (unique, nullable) | tenant 1 is claimed by `ACCOUNT0_ZER0_DEFAULT_TENANT` (default `smalltech`). |
| `app_user` (V14) | `id`, `tenant_id`, `zer0_sub`, `email`, `name`, `role`, `last_login_at` | UNIQUE (`tenant_id`, `zer0_sub`); role refreshed every sign-in. |
| `web_session` (V14) | `id_hash` (SHA-256 of the cookie), `tenant_id`, `user_id`, `role`, `delegation_enc` (AES-GCM, `TokenCrypto`), `delegation_expires_at`, `created_at`, `last_seen_at`, `expires_at` | 8 h idle, 12 h absolute (= delegation lifetime). |
| `gst_collection_run` (V14) | `id`, `tenant_id`, `period`, `trigger` (`UI`/`MCP`), `started_by_sub`, `status` (`RUNNING`/`DONE`/`FAILED`/`INTERRUPTED`), `mailboxes_total`, `mailboxes_searched`, `emails_found`, `docs_fetched`, `docs_skipped_known`, `invoices_extracted`, `skipped_non_invoice`, `duplicates`, `failed`, `not_fetched_limit`, V15 `docs_upgraded`, `message`, `started_at`, `finished_at` | one RUNNING per (tenant, period) (partial unique index). |
| `ca_share_link` (V17) | `id`, `tenant_id`, `period`, `token_hash` (UNIQUE, hex SHA-256), `label`, `created_by` (session sub, else `local`), `created_at`, `expires_at`, `revoked_at` | index (`tenant_id`, `period`). Token = 32 SecureRandom bytes base64url without padding; only its hash stored. |
| `ca_share_access` (V17) | `id`, `link_id`, `at`, `ip`, `user_agent` (≤ 300 chars, truncated by code), `action` CHECK IN (`VIEW`,`DOWNLOAD`,`DOCUMENT`) | index (`link_id`). |
| `gst_pack_hint_dismissal` (V17) | `tenant_id`, `period`, `hint_key`, `dismissed_by`, `at` | PK (`tenant_id`, `period`, `hint_key`). |
| `gst_pack_expected_doc` (V17) | `id`, `tenant_id`, `doc_key`, `label`, `match_names` (JSON array text), `hint_text`, `enabled` (BOOLEAN, default true), `builtin` (BOOLEAN, default false), `created_at` | UNIQUE (`tenant_id`, `doc_key`). The built-in `google-cloud` entry lives in code; a `builtin` row exists only once the tenant toggled it. Custom keys `custom-<id>`. |

V17 timestamps are ISO TEXT (as V14); ids `BIGINT GENERATED BY DEFAULT AS IDENTITY`. `/health` `schemaVersion` = `"17"`
(P15 test + `gate-p15.sh` expect V1..V17).

Upload batches reuse `doc_batch` with `source = 'GST_PACK'` and `document.source = 'GST_PACK_UPLOAD'` /
`'GST_PACK_GMAIL'`; the upload month is kept on the item (`period` before re-filing).

### Ingest flow (P12; the Gmail path in P14 enters at step 2)
1. `POST /api/gst-pack/{period}/upload` stores files (`DocumentService`, SHA-256 dedupe: an identical file adds a
   MANUAL source to the existing item and stops) and creates one `PROCESSING` item per new document.
2. The existing single `ExtractionWorker` extracts (one router0 call per document, agent.md › GST month pack).
3. `PackIngestService.afterExtraction(documentId)`: skip kinds → `SKIPPED` + reason (no draft); else draft invoice
   (existing `InvoiceService.createDraft`) → direction (agent.md rule order) → period (invoice date → email date →
   upload month) → `dedupe_key` → if the key exists: add this document as a source of the existing item, mark the
   document `DUPLICATE`, reject the new draft with reason "duplicate of pack item N" (audited); else `INCLUDED`.
4. Extraction failure → `FAILED` with the reason; `POST /api/gst-pack/items/{id}/retry` re-queues (no automatic re-spend).

### API (JSON under `/api/**`, errors `{ "error": "..." }`, money in paise)
| Method Path | Does | Phase |
|---|---|---|
| `GET /api/gst-pack/months` | months with counts `{period, in, out, needsDirection, skipped, processing}` | P12 |
| `POST /api/gst-pack/{period}/upload` (multipart `files[]`) | → `{batchId, items:[{id, documentId, filename, status}]}`; PDF/PNG/JPG/WEBP, ≤ 25 MB each | P12 |
| `GET /api/gst-pack/{period}` | month view: `{period, company:{legalName,gstin}, in:[Item], out:[Item], needsDirection:[Item], skipped:[Item], processing:[Item], failed:[Item], totals:{in:Totals, out:Totals}, gstSummary:{paidPaise, collectedPaise, differencePaise, rcm:{count, inrValuePaise}, missingInr:{count}, needsDirection:{count}}, latestCollection: Run|null, hints:[Hint], hintsDismissed, stubs:{collect, share, hints}}` (from P16 all stubs `false`) | P12 (collection P14, hints P16) |
| `POST /api/gst-pack/items/{id}/exclude` `{reason?}` · `/restore` · `/include` (force-include a skipped item: builds the draft from the stored extraction, no new LLM call) | state changes, audited | P12 |
| `POST /api/gst-pack/items/{id}/direction` `{direction:"IN"\|"OUT"}` | flip; 409 when the linked invoice is CONFIRMED, or when the new `dedupe_key` already belongs to another row ("Same invoice is already row N") | P12 |
| `PATCH /api/gst-pack/items/{id}/fx` `{fxRate:"83.25"}` | sets the draft's `fx_rate` + INR amounts through `InvoiceService.update` | P12 |
| `POST /api/gst-pack/items/{id}/retry` | re-queue a FAILED item | P12 |
| `GET /api/gst-pack/items/{id}/document` | the original file | P12 |
| `GET /api/gst-pack/{period}/zip` | the ZIP (C16) | P12 |
| `POST /api/gst-pack/{period}/collect` | start (or return the running) collection → `{runId}`; editor; needs a Zer0 session with a delegation | P14 |
| `GET /api/gst-pack/collections/{runId}` | progress counters + status + message (polled every 1.5 s) | P14 |
| `POST /api/gst-pack/{period}/share-links` `{label?, expiresInDays?}` (integer 1..90, default 30, else 400) | → `{id, label, url, expiresAt, status:"ACTIVE"}`; `url` = `ACCOUNT0_PUBLIC_URL` (trailing `/` trimmed) + `/ca/` + token, returned only here; audit `ca_link_create` (never the token); editor | P16 |
| `GET /api/gst-pack/{period}/share-links` | `[{id, label, createdBy, createdAt, expiresAt, revokedAt, status:"ACTIVE"\|"EXPIRED"\|"REVOKED", accessCount, accesses:[{at, ip, userAgent, action}]}]` newest link first, accesses newest first (≤ 50) | P16 |
| `POST /api/gst-pack/share-links/{id}/revoke` | → the link JSON (status `REVOKED`); idempotent; 404 if not this tenant's; audit `ca_link_revoke`; editor | P16 |
| `GET /api/ca/{token}` | public (no session). → `{period, company:{legalName, gstin}, link:{label, expiresAt}, in:[CaItem], out:[CaItem], totals:{in, out}, gstSummary:{paidPaise, collectedPaise, differencePaise, rcm, missingInr}}` = the owner's month values; logs `VIEW` | P16 |
| `GET /api/ca/{token}/zip` | same bytes + filename header as the owner's `GET /api/gst-pack/{period}/zip` (`PackZipService.build` under the link's tenant); logs `DOWNLOAD` | P16 |
| `GET /api/ca/{token}/items/{itemId}/document` | the item's original file, only when the item is the link's tenant + period, direction IN/OUT, status INCLUDED; else 404; logs `DOCUMENT` | P16 |
| `POST /api/gst-pack/{period}/hints/{hintKey}/dismiss` | → `{ok:true}`; idempotent upsert (`dismissed_by` = sub or `local`) | P16 |
| `GET /api/gst-pack/expected-docs` | `[{key, label, matchNames:[…], hintText, builtin, enabled}]`, built-ins first | P16 |
| `POST /api/gst-pack/expected-docs` `{label, matchNames:[≥ 1 non-empty], hintText?}` | → the entry (key `custom-<id>`); 400 on bad input | P16 |
| `POST /api/gst-pack/expected-docs/{key}/enabled` `{enabled}` | → the entry (built-in: upserts the override row) | P16 |
| `DELETE /api/gst-pack/expected-docs/{key}` | → `{ok:true}`; built-in → 400 "Built-in entries can be disabled, not deleted"; unknown → 404 | P16 |

`/api/ca/**`: token looked up by SHA-256 → link → runs as the link's tenant (`Tenant.callAs`). Unknown token → 404
`{error:"not found"}`; expired (`now >= expires_at`, `AppClock`) or revoked → 410 `{error:"expired", company:<legal
name or null>}`; neither is logged. `CaItem` = `Item` minus `invoiceId`, `invoiceStatus`, `documentId`, `filename`;
its `sources[]` drop `mailbox`, `emailLink`, `subject`, `uploadedBy` (and any from-address) and gain `label`
(`Gmail`/`Manual`); plus `documentUrl` = `/api/ca/{token}/items/{id}/document` for INCLUDED rows, else null. No
mailbox address or email link anywhere in the JSON. Client IP = first comma-separated `X-Forwarded-For` entry
(trimmed), else `getRemoteAddr()` (Cloud Run puts the client first). `SessionFilter` lets `/api/ca/**` through
without a session in Zer0 mode and ignores any cookie there.

`Hint` = `{key, kind:"EXPECTED_DOC"|"RECURRING_VENDOR"|"SERIES_GAP"|"BODY_ONLY", text, party|null, itemId|null}`,
ordered as capabilities.md › C21. `key` (charset `[a-z0-9:._-]`, anything else → `-`, stable): `expected:<docKey>`,
`vendor:<counterparty key>`, `series:<prefix>:<firstMissing>-<lastMissing>`, `body:<itemId>`. Counterparty key =
upper-case GSTIN, else the party name lower-cased with non-alphanumeric runs → `-`. `view.hints` excludes dismissed
hints; `view.hintsDismissed` counts dismissed hints that would otherwise show. GapHintService rules:
- Present = IN row (OUT for series) with status INCLUDED or EXCLUDED.
- EXPECTED_DOC: entries = code built-ins (unless a disabled override row) + enabled custom rows; only when
  `period < AppClock.currentMonth()` and the period has ≥ 1 pack row; present when a present In invoice-type row's
  normalised party (lower-case, non-alphanumerics → space, spaces collapsed) contains a normalised `matchName`.
  Built-in: key `google-cloud`, label "Google Cloud tax invoice", matchNames ["Google Cloud India", "Google Cloud"],
  text per C21 (c); custom text `{month}` → "October 2026".
- RECURRING_VENDOR: INCLUDED In rows in ≥ 2 of the previous 3 months, no present In row this month; suppressed when
  an EXPECTED_DOC hint this month matches the party.
- SERIES_GAP: present Out invoice-type rows; invoice no = prefix + trailing digits (none → ignored); gaps inside this
  month and from last month's highest; one hint per contiguous run, zero-padded to the neighbours' width.
- BODY_ONLY: INCLUDED In row whose current document (`source.document_id = item.document_id`) came from a GMAIL
  source with `fetch_source='body_render'`, and (`collected_at − email_date` > 25 days, or a tenant collection run
  with status DONE started after that source's `collected_at`).

`AppClock` (`common/AppClock.java`): `now()`, `today()` (`ACCOUNT0_TIMEZONE`), `currentMonth()`; `now()` is shifted by
`ACCOUNT0_CLOCK_OFFSET_DAYS`. Startup fails with "ACCOUNT0_CLOCK_OFFSET_DAYS is a test-only setting and is refused
when ACCOUNT0_PUBLIC_URL is https" when the offset ≠ 0 and the public URL starts with `https`. Used by
`ShareLinkService` (creation, expiry, access times) and `GapHintService` (month ended?).

`Item` = `{id, direction, directionSource, status, party, gstin, invoiceNo, invoiceDate, docType, currency,
foreignAmount, fxRate, inrKnown, taxablePaise, cgstPaise, sgstPaise, igstPaise, cessPaise, totalPaise, rcm,
periodSource, excludeReason, skipReason, invoiceId, invoiceStatus, documentId, filename, collectedAt,
sources:[{kind, mailbox, emailLink, emailDate, subject, uploadedBy, collectedAt, fetchSource, linkHost}], flags}`.
`Totals` = `{count, taxablePaise, cgstPaise, sgstPaise, igstPaise, cessPaise, totalPaise}` over INCLUDED rows with
`inrKnown`.

### ZIP (`PackZipService`)
Streams a `ZipOutputStream`: `In/`, `Out/` (file name `YYYY-MM-DD_<Party>_<InvoiceNo>.pdf`; Party = ASCII letters,
digits and `-` (spaces → `-`), ≤ 40 chars; InvoiceNo with `/` and `\` → `-`, other unsafe characters removed;
images wrapped to a one-page PDF with PDFBox), `summary.xlsx` (POI; tabs In, Out, Summary; columns Date, Party,
GSTIN, Invoice no, Type, Currency, Foreign amount, FX rate, Taxable, CGST, SGST, IGST, Cess, Total (INR), RCM,
Source, Mailbox, Email link, File in ZIP, Collected at), `drafts/GSTR-1_<YYYY-MM>_DRAFT.json` and
`drafts/GST-workbook_<YYYY-MM>_DRAFT.xlsx` from `GstExportService.gstr1Json/excel` when the period has ≥ 1 CONFIRMED
invoice and the export does not throw (else a NOT-COMPUTED line in README with the reason), `README.txt`.

### Collection (P14) — see agent.md › GST month pack for the orchestration
Progress is **polled** (`GET /api/gst-pack/collections/{runId}` every 1.5 s), not SSE: counters live in the
`gst_collection_run` row (one source of truth for UI, Slack and restarts), and polling passes unchanged through the
Next.js rewrite proxy and Cloud Run without buffering issues.

**Upgrade of body renderings (vendor PDF).** inbox0's `get_invoice_document` says where a document came from
(`source` = `attachment` | `hosted_link` | `body_render`, `link_host`); account0 stores it on the GMAIL source
(`fetch_source`, `link_host`). The "already collected" check skips a known part **unless** it is a `body` part whose
`fetch_source` is `body_render` (or NULL: pre-V15 rows) and whose document is still its row's document, the row is not
PROCESSING and its invoice is not CONFIRMED. Such a part is re-asked with `body: true`:
- still `body_render` (any bytes), or the same SHA-256 → `docs_skipped_known`, nothing changes (a non-body_render answer
  with the same bytes only corrects `fetch_source`/`link_host`); bytes already elsewhere in the pack → known, unchanged.
- `hosted_link`/`attachment` with new bytes → `DocumentService.storeUnqueued` → the row's `document_id` points at the new
  document (PROCESSING) → one extraction (`ExtractionService.extract`, the same path as any collected document →
  `PackIngestService.afterExtraction`) → the previous draft is rejected ("replaced by the vendor PDF") and the old
  document marked `duplicate_of` the new one → user choices re-applied: `EXCLUDED` + reason, a `USER` direction
  (through the normal direction flip), the draft's FX rate when the new draft is foreign and has none; `forced_include`
  stays on the row → invoice-number check: normalised old ≠ new → item flag `UPGRADED_DOCUMENT` (warn) → source row
  `document_id`, `fetch_source`, `link_host` updated → audit `upgrade_document` (actor `system:gst-pack`) →
  `docs_upgraded` + 1. If the new extraction FAILS, the row is restored to its previous document/state (note in the run
  message). If its dedupe key matches another row, the normal merge applies (the row becomes a source of that row).
Item `sources[]` gains `fetchSource` and `linkHost`; Run JSON gains `docsUpgraded`.

### Zer0 integration (P14)
- **Sign-in** (contract v1 part B, the tools0 pattern): `GET /auth/zer0/login` → Zer0 authorize (`scope=openid email
  profile`, state, nonce, PKCE S256, `tenant` when `ACCOUNT0_ZER0_TENANT` is set); `GET /auth/zer0/callback` →
  code exchange (client_secret_basic) → verify the ID token → map `tenant` (C18) → upsert `app_user` → **exchange the
  ID token at once for a delegation token** (identity.md v1.1 C.1, `requested_token_type =
  urn:zer0:params:oauth:token-type:delegation`, 12 h) → store it encrypted on the `web_session` → session cookie
  `account0_session` (HttpOnly, Secure when https, SameSite=Lax). A failed delegation exchange does not block
  sign-in; "Collect month" then says "Sign out and in again to allow collection".
  Logout: `POST /api/auth/logout` revokes the delegation at Zer0 (`POST /oauth2/revoke`) and deletes the session.
- **Why a delegation token**: the Zer0 ID token lives 300 s and a collection runs for minutes and may be started
  hours after sign-in. A refresh token would let account0 mint new ID tokens for any purpose; the delegation token
  is narrower — usable only at Zer0's token exchange, only by account0's client credentials, bound to (account0,
  person, tenant), 12 h, revocable, and Zer0 re-checks roles and the agent link at every exchange.
- **MCP** (`POST /mcp`, tools0 transport rules: Streamable HTTP, stateless, JSON only, JSON-RPC 2.0 `initialize`,
  `notifications/initialized`, `ping`, `tools/list`, `tools/call`; `GET /mcp` 405). Bearer `ACCOUNT0_MCP_TOKEN`
  (constant-time compare; unset = endpoint disabled). `X-Zer0-Identity` always required on `tools/call` (no legacy
  mode: new endpoint), verified per contract A with `aud` = `account0`; `tenant` maps to an existing account0 tenant.
  | Tool | Args | Result | Role |
  |---|---|---|---|
  | `month_summary` | `month` (`YYYY-MM`; also accepts "November", "last month" resolved by code in Asia/Kolkata) | `period`, `in`/`out` {count, totals}, `gstSummary`, `needsDirection`, `skipped`, `missingInr`, `latestCollection` {status, counters, startedAt}, `url` (month page) | viewer; `readOnlyHint: true` |
  | `collect_month` | `month`, `wait_seconds?` (0–60, default 45), injected `asker_slack_id` | `runId`, `status`, counters, `message`, `url` | editor; not read-only (Zer0 shows Confirm/Cancel) |
  `collect_month` exchanges the received `X-Zer0-Identity` (aud `account0`) for a **30-minute** delegation (v1.1
  C.1) before starting, then returns when the run ends or `wait_seconds` pass ("still running — 23 invoices so far;
  see <url>").
- **Calling inbox0**: `Inbox0McpClient` → `ACCOUNT0_INBOX0_MCP_URL` with `Authorization: Bearer
  ACCOUNT0_INBOX0_MCP_TOKEN` and `X-Zer0-Identity` = a token from the exchange (`audience=inbox0`,
  `scope=inbox0:invoices.read`), cached until 30 s before `exp`, re-exchanged from the delegation as needed. Tools
  used: `find_invoices`, `get_invoice_document` (inbox0 spec/capabilities/mcp-server.md).

### Settings (new)
| Env | Default | Phase |
|---|---|---|
| `ACCOUNT0_LLM_BASE_URL` | `https://api.router0.smalltech.in/v1` | P12 |
| `ACCOUNT0_LLM_API_KEY` | none (required for any LLM call; `r0-sk-…`) | P12 |
| `ACCOUNT0_LLM_MODEL` | `claude-sonnet-5-5` | P12 |
| `ACCOUNT0_LLM_CHEAP_MODEL` | `claude-haiku-5-5` | P12 |
| `ACCOUNT0_LLM_MAX_PDF_PAGES` | `8` | P12 |
| `ACCOUNT0_TIMEZONE` | `Asia/Kolkata` | P12 |
| `ACCOUNT0_PUBLIC_URL` | `http://127.0.0.1:3710` | P14 |
| `ACCOUNT0_ZER0_ISSUER`, `ACCOUNT0_ZER0_CLIENT_ID` (`account0`), `ACCOUNT0_ZER0_CLIENT_SECRET`, `ACCOUNT0_ZER0_TENANT` (optional), `ACCOUNT0_ZER0_DEFAULT_TENANT` (`smalltech`) | unset = local single-tenant mode, only on a developer machine (http loopback `ACCOUNT0_PUBLIC_URL`, `K_SERVICE` unset); anywhere else startup fails (SMA-176) | P14 |
| `ACCOUNT0_MCP_TOKEN` | unset = `/mcp` disabled | P14 |
| `ACCOUNT0_INBOX0_MCP_URL` (`http://127.0.0.1:8001/mcp` locally), `ACCOUNT0_INBOX0_MCP_TOKEN` | unset = Collect month disabled with reason | P14 |
| `ACCOUNT0_COLLECT_MAX_DOCS` (`150`), `ACCOUNT0_COLLECT_CONCURRENCY` (`3`) | | P14 |
| `ACCOUNT0_DB_HOST`, `ACCOUNT0_DB_PORT` (`5432`), `ACCOUNT0_DB_NAME` (`account0`), `ACCOUNT0_DB_USER`, `ACCOUNT0_DB_PASSWORD`, `ACCOUNT0_DB_SSLMODE` (`disable` local, `require` hosted) | | P15 |
| `ACCOUNT0_DOCUMENTS_BUCKET` | unset = local folder | P15 |
| `ACCOUNT0_CLOCK_OFFSET_DAYS` (`account0.clock-offset-days`) | `0`; test-only, refused at startup with an https `ACCOUNT0_PUBLIC_URL` | P16 |
`ACCOUNT0_ANTHROPIC_*` are no longer read from P12 (a startup warning names them if still set).

### Postgres move (P15)
- Flyway gets **one Postgres migration set**: `db/migration/V1..V15` are translated to Postgres in place
  (`INTEGER PRIMARY KEY AUTOINCREMENT` → `BIGINT GENERATED BY DEFAULT AS IDENTITY`, `strftime(...)` defaults →
  `to_char(now() at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')` so stored text timestamps keep their format,
  0/1 INTEGER flags stay INTEGER, TEXT stays TEXT) and `V16__postgres_baseline_check.sql` asserts nothing (marker).
  Rewriting applied migrations is safe only because no Postgres database exists yet and the SQLite file is retired.
- SQL in Java that is SQLite-only (`INSERT OR IGNORE/REPLACE`, `strftime`, `last_insert_rowid()`, `CAST(x AS TEXT)`
  comparisons, `||` on non-text) is swept with a grep list in the P15 slice and rewritten portably (`ON CONFLICT`,
  `GeneratedKeyHolder`, Java-side timestamps).
- `scripts/sqlite-to-postgres.py` copies an existing `data/account0.db` into an empty migrated Postgres database
  table by table (ids kept, identity sequences reset) — optional, for the user's local data.
- Assumed: existing features beyond boot are not gated on Postgres (user scope note); their SQL is swept on a
  best-effort basis and failures outside the GST-pack path are reported, not blocking.

### Deployment (P15)
One Cloud Run service `account0` (us-central1, domain `account0.smalltech.in`, no run.app URL), one container: the
Next.js standalone server on `$PORT` 8080 proxies `/api/**`, `/mcp`, `/auth/**`, `/health` to the Spring Boot
backend on `127.0.0.1:8710` (as today's rewrites). Runtime service account `account0-run` (own secrets, bucket
objectAdmin on `account0-documents`, Cloud SQL via private IP). CPU always allocated (`--no-cpu-throttling`),
`max-instances=1`, `min-instances=0`, timeout 900 s, because the extraction and collection workers run in-process
after the request returns. Deploy: `deploy/deploy.sh` + `.github/workflows/deploy.yml` (workload identity
`github-actions-deployer`, like sales0). Terraform: infra repo `gcp/ai-agent-boilerplate0/product_account0.tf`,
database/user in `platform_sql.tf`, secrets list in `platform_runtime_accounts.tf`.
Assumed: one container running both processes (Next.js + JVM, 1 CPU / 2 GiB) is simpler than two services and keeps
the single origin the frontend already relies on.

## Conventions
- Every table has `tenant_id`; every query filters on `Tenant.current()`.
- Money: integer paise (`*_paise` columns / JSON fields). GST rates: percent as decimal (e.g. `18`), validated against the slab list {0, 0.1, 0.25, 1.5, 3, 5, 12, 18, 28, 40}.
- Tax computation is pure functions over confirmed invoices (`gst/*Calculator`), unit-tested, with each output figure carrying `rule`, `ref` (legal citation) and `sourceInvoiceIds`.
- LLM: only via `LlmGateway.call`; one call per document; usage row written for every attempt (OK / ERROR / BLOCKED_CAP).
- Audit: every user/system change of a figure goes through `AuditService` (old → new).
- Stubs: code and UI label them `STUB:`; API responses include `"stub": true`.
- REST JSON under `/api/**`; errors `{ "error": "..." }`.
- Commits: `phase-N: <desc>`; tests + gate script must pass before commit.
- (P12) LLM transport: `LlmRequest.content` keeps the internal block shape (`text`; `image`/`document` with a base64
  `source`). `Router0HttpTransport` translates: `text` → text part; `image` → `image_url` data URL (`detail: high`);
  `document` (PDF) → `PdfPageRenderer` page PNGs + one text part "PDF text layer (may be empty for scans): …".
  So existing callers (extraction, 3B PDF parse, Q&A) are unchanged. Response: `choices[0].message.content` →
  text; `usage.prompt_tokens/completion_tokens` → the usage ledger; `finish_reason` `length` → stop reason
  `max_tokens`, `content_filter` → refusal error; `X-Router0-Request-Id`/`X-Router0-Provider` → `llm_call`. Retries:
  429 (honour `Retry-After`, ≤ 30 s) and 503, up to 3 attempts; 401 → "router0 rejected ACCOUNT0_LLM_API_KEY";
  402 → "router0 budget/credits exhausted"; 404 `model_not_found` → "Model '<m>' not available on router0 — check
  ACCOUNT0_LLM_MODEL"; 413 → re-render at 110 DPI once, then FAILED "document too large for the model". Body
  ≤ 18 MiB is checked before sending. No `temperature`/`top_p` are sent.
- (P12) Logging: one structured line per LLM call (`llm.call purpose model provider requestId latencyMs inTok outTok
  status`) and per pack step (`gstpack.ingest item doc step status latencyMs`); never document bytes, never tokens.
- (P14) Tenant: `Tenant.current()` reads a request-scoped value set by `SessionFilter` (Zer0 mode) or 1 (local mode);
  background jobs run inside `Tenant.runAs(tenantId, …)` and carry the tenant on their rows. The folder watcher
  and C15 Google pollers stay tenant 1 only.
- (P14) Tokens (ID tokens, identity headers, delegation tokens, MCP bearer, CA link tokens) are never logged;
  logs carry `sub`, `tenant`, tool/endpoint and decision.
- (P16) Every `/api/ca/**` response sets `Cache-Control: no-store`, `Referrer-Policy: no-referrer`,
  `X-Robots-Tag: noindex`; `/api/ca/**` is rate-limited in memory to 60 requests/min per client IP → 429
  `{error:"Too many requests"}`. The `/ca/[token]` page has no app nav/sign-in chrome and never redirects to `/login`.
