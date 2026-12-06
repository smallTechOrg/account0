-- GST portal sync (receiving side): every import is stored raw; normalised rows are upserted from it (idempotent).
CREATE TABLE gst_portal_import (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  tenant_id INTEGER NOT NULL REFERENCES tenant(id),
  content_hash TEXT NOT NULL,          -- sha256 of the canonical JSON without captured_at
  source TEXT NOT NULL,                -- PORTAL_SYNC
  captured_at TEXT NOT NULL,
  gstin TEXT NOT NULL,
  raw_json TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%SZ','now')),
  UNIQUE (tenant_id, content_hash)
);
CREATE TABLE gst_portal_filing (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  tenant_id INTEGER NOT NULL REFERENCES tenant(id),
  return_type TEXT NOT NULL,           -- GSTR1 | GSTR3B | GSTR9 | GSTR9C | ...
  period TEXT NOT NULL,                -- YYYY-MM, or FYyyyy-yy for annual returns
  status TEXT NOT NULL,                -- FILED | NOT_FILED | SUBMITTED
  arn TEXT, filed_on TEXT, mode TEXT,
  import_id INTEGER NOT NULL REFERENCES gst_portal_import(id),
  captured_at TEXT NOT NULL,
  updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%SZ','now')),
  UNIQUE (tenant_id, return_type, period)
);
CREATE TABLE gst_portal_payment (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  tenant_id INTEGER NOT NULL REFERENCES tenant(id),
  pay_key TEXT NOT NULL,               -- cpin, else cin, else hash of the row
  cpin TEXT, cin TEXT, brn TEXT, paid_on TEXT, mode TEXT,
  period TEXT,                         -- YYYY-MM the payment is attributed to (given, or derived)
  amounts_json TEXT NOT NULL,          -- {"igst":{"tax":paise,"interest":..,"fee":..,"penalty":..,"other":..},...}
  import_id INTEGER NOT NULL REFERENCES gst_portal_import(id),
  UNIQUE (tenant_id, pay_key)
);
CREATE TABLE gst_portal_cash_entry (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  tenant_id INTEGER NOT NULL REFERENCES tenant(id),
  row_key TEXT NOT NULL,               -- hash of the canonical row
  entry_date TEXT, description TEXT, ref TEXT,
  period TEXT,                         -- attributed return period (given, via ARN, or derived)
  debit_json TEXT NOT NULL, credit_json TEXT NOT NULL, balance_json TEXT,
  import_id INTEGER NOT NULL REFERENCES gst_portal_import(id),
  UNIQUE (tenant_id, row_key)
);
