-- P12: GST month pack (C16) + router0 ledger columns.

-- router0 response headers X-Router0-Provider / X-Router0-Request-Id (nullable; old rows keep null)
ALTER TABLE llm_call ADD COLUMN provider TEXT;
ALTER TABLE llm_call ADD COLUMN request_id TEXT;

-- One row per invoice in a month pack. Figures are read from the linked invoice (one source of truth).
CREATE TABLE gst_pack_item (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  tenant_id INTEGER NOT NULL REFERENCES tenant(id),
  period TEXT NOT NULL,                       -- YYYY-MM (upload month until extracted, then the invoice date month)
  direction TEXT,                             -- IN | OUT | NULL (needs direction)
  direction_source TEXT,                      -- GSTIN | NAME | AI | MAILBOX | USER
  period_source TEXT NOT NULL DEFAULT 'UPLOAD_MONTH',  -- INVOICE_DATE | EMAIL_DATE | UPLOAD_MONTH
  status TEXT NOT NULL DEFAULT 'PROCESSING',  -- PROCESSING | INCLUDED | EXCLUDED | SKIPPED | FAILED
  exclude_reason TEXT,
  skip_reason TEXT,
  fail_reason TEXT,
  forced_include INTEGER NOT NULL DEFAULT 0,
  document_id INTEGER NOT NULL REFERENCES document(id),
  invoice_id INTEGER REFERENCES invoice(id),  -- NULL when skipped/failed/processing
  dedupe_key TEXT,
  flags_json TEXT NOT NULL DEFAULT '[]',      -- pack-level flags (direction basis warnings)
  created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%SZ','now')),
  updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%SZ','now'))
);
CREATE UNIQUE INDEX ux_gst_pack_item_dedupe ON gst_pack_item(tenant_id, dedupe_key) WHERE dedupe_key IS NOT NULL;
CREATE INDEX ix_gst_pack_item_period ON gst_pack_item(tenant_id, period);
CREATE INDEX ix_gst_pack_item_document ON gst_pack_item(tenant_id, document_id);

-- Where a pack row's document came from. Duplicates add a source row to the surviving item.
CREATE TABLE gst_pack_source (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  tenant_id INTEGER NOT NULL REFERENCES tenant(id),
  item_id INTEGER NOT NULL REFERENCES gst_pack_item(id),
  kind TEXT NOT NULL,                         -- MANUAL | GMAIL
  mailbox TEXT,
  message_id TEXT,
  thread_id TEXT,
  attachment_id TEXT,                         -- inbox0's stable part id, or 'body'
  email_link TEXT,
  email_date TEXT,
  email_subject TEXT,
  email_from TEXT,
  uploaded_by TEXT,
  collection_run_id INTEGER,
  document_id INTEGER REFERENCES document(id),
  collected_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%SZ','now'))
);
CREATE UNIQUE INDEX ux_gst_pack_source_gmail ON gst_pack_source(tenant_id, kind, mailbox, message_id, attachment_id) WHERE kind = 'GMAIL';
CREATE INDEX ix_gst_pack_source_item ON gst_pack_source(tenant_id, item_id);
CREATE INDEX ix_gst_pack_source_document ON gst_pack_source(tenant_id, document_id);
