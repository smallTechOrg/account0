-- P14: Zer0 sign-in (tenants, people, sessions) + "Collect month" runs (C17, C18).

-- The Zer0 tenant slug an account0 tenant belongs to. Tenant 1 is claimed by ACCOUNT0_ZER0_DEFAULT_TENANT at startup.
ALTER TABLE tenant ADD COLUMN zer0_slug TEXT;
CREATE UNIQUE INDEX ux_tenant_zer0_slug ON tenant(zer0_slug) WHERE zer0_slug IS NOT NULL;

-- One row per (tenant, Zer0 person). Keyed on sub only (never on email); role refreshed at every sign-in.
CREATE TABLE app_user (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  tenant_id INTEGER NOT NULL REFERENCES tenant(id),
  zer0_sub TEXT NOT NULL,
  email TEXT,
  name TEXT,
  role TEXT NOT NULL,                          -- viewer | editor | admin
  created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%SZ','now')),
  last_login_at TEXT
);
CREATE UNIQUE INDEX ux_app_user_sub ON app_user(tenant_id, zer0_sub);

-- account0's own web session (cookie account0_session). Only the SHA-256 of the cookie value is stored.
CREATE TABLE web_session (
  id_hash TEXT PRIMARY KEY,
  tenant_id INTEGER NOT NULL REFERENCES tenant(id),
  user_id INTEGER NOT NULL REFERENCES app_user(id),
  role TEXT NOT NULL,
  delegation_enc TEXT,                         -- Zer0 delegation token, AES-GCM (TokenCrypto); NULL when the exchange failed
  delegation_expires_at TEXT,
  created_at TEXT NOT NULL,
  last_seen_at TEXT NOT NULL,
  expires_at TEXT NOT NULL                     -- absolute (12 h); idle limit 8 h is checked against last_seen_at
);
CREATE INDEX ix_web_session_user ON web_session(tenant_id, user_id);

-- One "Collect month" run. Counters are the single source of truth for the UI, Slack and restarts.
CREATE TABLE gst_collection_run (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  tenant_id INTEGER NOT NULL REFERENCES tenant(id),
  period TEXT NOT NULL,                        -- YYYY-MM
  trigger TEXT NOT NULL,                       -- UI | MCP
  started_by_sub TEXT,
  status TEXT NOT NULL DEFAULT 'RUNNING',      -- RUNNING | DONE | FAILED | INTERRUPTED
  mailboxes_total INTEGER NOT NULL DEFAULT 0,
  mailboxes_searched INTEGER NOT NULL DEFAULT 0,
  emails_found INTEGER NOT NULL DEFAULT 0,
  docs_fetched INTEGER NOT NULL DEFAULT 0,
  docs_skipped_known INTEGER NOT NULL DEFAULT 0,
  invoices_extracted INTEGER NOT NULL DEFAULT 0,
  skipped_non_invoice INTEGER NOT NULL DEFAULT 0,
  duplicates INTEGER NOT NULL DEFAULT 0,
  failed INTEGER NOT NULL DEFAULT 0,
  not_fetched_limit INTEGER NOT NULL DEFAULT 0,
  message TEXT,
  started_at TEXT NOT NULL,
  finished_at TEXT
);
CREATE UNIQUE INDEX ux_gst_collection_running ON gst_collection_run(tenant_id, period) WHERE status = 'RUNNING';
CREATE INDEX ix_gst_collection_period ON gst_collection_run(tenant_id, period, id);

-- GMAIL sources: inbox0's direction_hint (sent | received) for direction rule 4 (agent.md › Direction decision).
ALTER TABLE gst_pack_source ADD COLUMN direction_hint TEXT;
