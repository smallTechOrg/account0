# AI-native design

Principle: **the LLM reads and explains; code computes and decides; the user confirms tax treatment.**

## Where the LLM is used
| Use | Model | Shape | Phase |
|---|---|---|---|
| Invoice field extraction | claude-sonnet-5-5 | 1 call per document (PDF/image block + instructions) → JSON with per-field `confidence` + `evidence` | P1 |
| Category best-guess (expense/income head) | same call as extraction | `category_guess` + confidence; always shown as "suggested" | P1 |
| Plain-language explanation of a filed return / CA questions wording | claude-sonnet-5-5 | 1 call per comparison, given the deterministic diff as input | P3 |
| Parsing CA's filed 3B PDF into figures | claude-sonnet-5-5 | 1 call per PDF, then user confirms figures | P3 |
| Q&A with citations, walkthrough narration | claude-sonnet-5-5 / haiku for short | grounded on a curated local corpus of sections/rules/circulars | P7 |
| Key check | claude-haiku-5-5 | "Reply OK" | P0 |
| GST month pack: extraction + kind + `our_role` (all of the above now via router0, PDF pages as PNG + text layer) | `ACCOUNT0_LLM_MODEL` = claude-sonnet-5-5 | 1 call per document, same JSON + 3 additive fields | P12 |

## Where the LLM is NOT used (deterministic code)
- Any arithmetic: totals, tax, 3B/GSTR-1 tables, set-off, TDS amounts, reconciliation matching scores.
- Tax treatment decisions: supply type, RCM, GST rate, ITC eligibility, TDS section. The model may report
  what the document *says* (e.g. "Reverse charge: Yes" printed), never decide it. Fields are marked
  `requiresUserConfirmation`.
- Validation: GSTIN checksum, PAN/state derivation, sum checks, duplicate detection, period locks.
- Ledger posting.

## Confidence handling
- Model returns `confidence` ∈ [0,1] per field. Deterministic checks can only *lower* it (e.g. GSTIN checksum
  fail → 0.2, totals mismatch → flag on totals).
- Field < 0.85 or failed check → highlighted in review; invoice cannot be confirmed until the user has
  touched/acknowledged the flagged fields (acknowledge = the explicit "I have checked the highlighted fields" tick, recorded in the audit note on confirm).
- Tax-treatment fields are always unconfirmed on a new invoice regardless of confidence.
- Nothing extracted ever reaches the ledger or GST computation until status = CONFIRMED.

## Tool use
Extraction is a single structured-output style call (JSON in the text response, validated & parsed in Java;
if the JSON is invalid the document is marked FAILED with the reason and the user can click Retry — no silent automatic re-spend). No agent loop — task is fully specified. Future Q&A (P7)
may use client tools (`lookup_invoice`, `get_3b_figure`, `search_law_corpus`) through a manual loop bounded
to 4 turns, still through `LlmGateway` so spend is capped.

## GST month pack (C16–C17, P12–P14)

### Patterns chosen (agentic-ai.md catalogue)
| # | Pattern | Use here |
|---|---|---|
| 1 | Prompt chaining (as a fixed pipeline) | per document: render → ONE extraction call → deterministic checks → direction → month → dedupe → pack row. The order is code, not model-planned. |
| 2 | Routing | on the extracted `document_kind`: invoice-like → pack row; quotation / proforma / PO / statement / not-an-invoice → SKIPPED with reason (no draft, no further spend). |
| 5 / 10 | Tool use over MCP | account0's **code** (not a model) calls inbox0's MCP tools `find_invoices` and `get_invoice_document`; account0 exposes `collect_month` / `month_summary` to Zer0's model. |
| 15 | Inter-agent communication (A2A) | account0 → inbox0 calls are sanctioned by Zer0's token exchange (identity.md v1.1): the person's delegation + an agent link enabled by a tenant admin + scope `inbox0:invoices.read`. |
| 18 | Guardrails | direction: deterministic GSTIN/name checks always beat the AI's `our_role`; tax treatment never decided (unchanged principle); inbox0 never sees our LLM output and our LLM never sees email metadata beyond the document itself. |
| 13 | Human-in-the-loop | auto-include, then the user excludes/restores/flips/enters FX; the CA pack drafts use CONFIRMED invoices only. |
| 12 | Exception handling & recovery | one document's failure never stops the month (FAILED row + Retry); a collection interrupted (expired delegation, inbox0 down, cap) is resumable because collected sources are keyed. |
| 16 | Resource-aware optimisation | dedupe BEFORE spend: SHA-256 of bytes and the Gmail source key are checked before any LLM call; text layer + ≤ 8 pages; cap per run; one call per document; cheap model is NOT used for extraction (accuracy of totals matters more). |
Not used: planning/agent loop (the task is fully specified — a model-planned loop would add cost and nondeterminism);
reflection (deterministic checks are the critic); RAG (no corpus needed); multi-agent debate.

### Extraction call (one per document)
- Model `ACCOUNT0_LLM_MODEL` (default `claude-sonnet-5-5`) via router0. Input parts: the page PNGs, the PDF text layer,
  and the existing `ExtractionPrompt.user(ourGstin, ourName)` — the tenant's own profile values, never constants.
- Prompt additions (additive JSON fields; the existing review pipeline ignores them):
  - `document_kind` gains `PROFORMA_INVOICE`, `QUOTATION`, `PURCHASE_ORDER`, `STATEMENT`, `PAYMENT_CONFIRMATION`.
  - `our_role`: field, one of `SUPPLIER`, `RECIPIENT`, `NEITHER`, `UNKNOWN` — "which party on this document is the
    business using this tool".
  - `skip_reason`: string|null — one sentence when the document is not a tax invoice / credit note / debit note /
    numbered receipt.
  - The text layer instruction: "The text layer below is the PDF's embedded text; prefer it for digits when it agrees
    with the page image; it may be empty or garbled for scanned pages."
- Output parsing unchanged (JSON in text, invalid → FAILED + Retry; no silent re-spend).

### Direction decision (deterministic first, AI second)
1. Our GSTIN equals the printed supplier GSTIN → OUT (`GSTIN`); equals the recipient GSTIN → IN (`GSTIN`).
2. Our legal or trade name matches supplier / recipient name (existing `nameMatch`) → OUT / IN (`NAME`, warn flag).
3. `our_role` SUPPLIER/RECIPIENT with confidence ≥ 0.8 → OUT / IN (`AI`, warn flag "decided by AI — check").
4. Gmail source only: the email was sent by one of the person's mailboxes (inbox0 `direction_hint = sent`) → OUT;
   received → IN (`MAILBOX`, warn flag).
5. Else direction null → "Needs direction".
If 1/2 and 3 disagree, 1/2 wins and a `DIRECTION_CONFLICT` warn flag is shown. A user flip sets `USER` and is never
overridden by re-extraction. No company profile → steps 1–2 are skipped and the page shows "Set your company
profile so In/Out can be decided".

### Collection orchestration (P14) — a code workflow, not an agent loop
```
collect(tenant, period, trigger, subject):          # subject = session delegation (UI) or MCP identity (Slack)
  run = start_or_get_running(tenant, period)          # one RUNNING per (tenant, period)
  delegation = session.delegation if UI else exchange(subject → delegation, 30 min)
  tok = TokenCache(lambda: exchange(delegation → identity aud=inbox0 scope=inbox0:invoices.read))
  found = inbox0.find_invoices(month=period, days_before=5, days_after=15, timezone=ACCOUNT0_TIMEZONE)  # pages
  run.update(mailboxes_total, mailboxes_searched, emails_found)
  todo = [c for each candidate c, each document part p (attachments, or body when body_candidate)
          if not source_exists(GMAIL, c.mailbox, c.message_id, p.id)]       # keyed → re-run fetches nothing
  recheck = [known body parts still fetch_source=body_render (or NULL) and their row's own document]  # architecture.md
  for part in recheck (after todo, within ACCOUNT0_COLLECT_MAX_DOCS): get_invoice_document(body=true);
      hosted_link|attachment with new bytes → swap the row's document, extract once, keep user choices, docs_upgraded++
      else → docs_skipped_known (no LLM call)
  for part in todo[:ACCOUNT0_COLLECT_MAX_DOCS] with ACCOUNT0_COLLECT_CONCURRENCY workers:
      bytes = inbox0.get_invoice_document(c.mailbox, c.message_id, attachment_id=p.id | body=true)  # tok() fresh
      doc  = DocumentService.store(bytes)            # SHA-256 duplicate → add source to existing item, count duplicate
      item = PROCESSING with source(email link, date, subject, from, direction_hint)
      extract(doc) → PackIngestService.afterExtraction (same as manual upload)
      run.increment(...)
  finalize(run): DONE (message "Found 41 emails in 2 mailboxes; 23 invoices (14 In, 9 Out), 3 skipped, 2 duplicates")
on error:
  ExchangeRefused(link/role/scope)  → FAILED with Zer0's plain reason; nothing fetched
  delegation expired mid-run        → INTERRUPTED "authorization expired — click Collect month again" (resumable)
  inbox0 unreachable / gmail_reconnect for one mailbox → that mailbox reported in message; others continue
  per-document error                → that item FAILED; run continues
```
State: `gst_collection_run` (counters) + `gst_pack_source` (what was collected). Concurrency: ≤ 3 documents in flight
(router0 and inbox0 calls); DB writes serialised. Finalize always runs (finally block).
No LLM is used to search mail: candidate detection is inbox0's job (its rule/sender-history/metadata-LLM tiers).

### Zer0's model and account0 tools
`month_summary` returns figures computed by code; Zer0's model only phrases them. `collect_month` is a change and goes
through Zer0's Confirm/Cancel card. Account0 adds no model of its own to the Slack path.

## Cost controls
Per-call usage logged with model, tokens, cost; monthly cap setting; batches processed sequentially by a single
worker so a big upload can't burst; extraction prompt is short and stable.
