-- P16 gate seed (scripts/gate-p16.sh): GST month packs Aug-Nov 2026 for tenant 1 "Acme Analytics Pvt Ltd" written
-- directly as rows (no upload, no extraction, no LLM spend). Every document is NEEDS_REVIEW so ExtractionWorker never
-- picks it up; stored_path is a key 'p16-doc-<id>.pdf' whose file (and real sha256/size) scripts/p16/make_docs.py
-- writes into the gate data dir afterwards.
--
--   Aug, Sep 2026: In Cloudly Software Pvt Ltd, In Google Cloud India Pvt Ltd
--   Oct 2026:      In Cloudly; In Notion Labs Inc (GMAIL tools@acme.test, body_render, email 40 days before collection);
--                  Out INV-0036..INV-0039; NO Google Cloud
--   Nov 2026:      In Google Cloud India; In Paperstack LLP; Out INV-0040..0042, 0044..0046 (0043 missing); NO Cloudly
\set ON_ERROR_STOP on
BEGIN;

UPDATE company_profile
   SET legal_name = 'Acme Analytics Pvt Ltd', trade_name = 'Acme Analytics', gstin = '29AAJCA4821K1ZF', state_code = '29',
       pan = 'AAJCA4821K', address = '4th Floor, 18 Residency Road, Bengaluru, Karnataka 560025',
       updated_at = '2026-08-01T00:00:00Z'
 WHERE tenant_id = 1;

INSERT INTO doc_batch (tenant_id, source, created_at) VALUES (1, 'GST_PACK', '2026-08-01T00:00:00Z');

-- One INCLUDED pack row: document (NEEDS_REVIEW) + DRAFT invoice + gst_pack_item + MANUAL source (unless p_manual = false).
-- p_tax: 'intra' = CGST+SGST 9% each, 'inter' = IGST 18%, 'none' = no GST. Returns the pack item id.
CREATE FUNCTION pg_temp.p16_row(p_dir TEXT, p_party TEXT, p_gstin TEXT, p_no TEXT, p_date DATE, p_taxable BIGINT, p_tax TEXT,
                                p_manual BOOLEAN DEFAULT TRUE) RETURNS BIGINT LANGUAGE plpgsql AS $$
DECLARE
  v_doc BIGINT; v_inv BIGINT; v_item BIGINT;
  v_cgst BIGINT := 0; v_sgst BIGINT := 0; v_igst BIGINT := 0;
  v_period TEXT := to_char(p_date, 'YYYY-MM');
  v_at TEXT := to_char(p_date + 2, 'YYYY-MM-DD') || 'T06:30:00Z';
  v_batch BIGINT := (SELECT max(id) FROM doc_batch WHERE tenant_id = 1 AND source = 'GST_PACK');
  v_slug TEXT := trim(both '-' from regexp_replace(lower(p_party), '[^a-z0-9]+', '-', 'g'));
BEGIN
  IF p_tax = 'intra' THEN v_cgst := p_taxable * 9 / 100; v_sgst := v_cgst;
  ELSIF p_tax = 'inter' THEN v_igst := p_taxable * 18 / 100; END IF;

  INSERT INTO document (tenant_id, batch_id, filename, mime, sha256, stored_path, size_bytes, source, status, created_at)
  VALUES (1, v_batch, v_slug || '_' || p_no || '.pdf', 'application/pdf', 'pending', 'pending', 0,
          CASE WHEN p_manual THEN 'GST_PACK_UPLOAD' ELSE 'GST_PACK_GMAIL' END, 'NEEDS_REVIEW', v_at)
  RETURNING id INTO v_doc;
  UPDATE document SET stored_path = 'p16-doc-' || v_doc || '.pdf' WHERE id = v_doc;

  INSERT INTO invoice (tenant_id, document_id, status, direction, doc_type, invoice_no, invoice_date, period,
                       counterparty_name, counterparty_gstin, counterparty_country, place_of_supply, supply_type,
                       reverse_charge, itc_eligible, currency, taxable_paise, cgst_paise, sgst_paise, igst_paise, cess_paise,
                       total_paise, flags_json, created_at)
  VALUES (1, v_doc, 'DRAFT', CASE WHEN p_dir = 'IN' THEN 'PURCHASE' ELSE 'SALE' END, 'INVOICE', p_no, to_char(p_date, 'YYYY-MM-DD'),
          v_period, p_party, p_gstin, CASE WHEN p_gstin IS NULL AND p_tax = 'none' THEN 'United States' ELSE 'India' END,
          CASE WHEN p_gstin IS NULL THEN '29' ELSE substr(p_gstin, 1, 2) END,
          CASE WHEN p_dir = 'OUT' THEN 'B2B' WHEN p_gstin IS NULL THEN 'UNREGISTERED' ELSE 'DOMESTIC' END,
          0, CASE WHEN p_dir = 'IN' AND p_gstin IS NOT NULL THEN 1 ELSE 0 END, 'INR',
          p_taxable, v_cgst, v_sgst, v_igst, 0, p_taxable + v_cgst + v_sgst + v_igst, '[]', v_at)
  RETURNING id INTO v_inv;

  INSERT INTO gst_pack_item (tenant_id, period, direction, direction_source, period_source, status, document_id, invoice_id,
                             dedupe_key, flags_json, created_at, updated_at)
  VALUES (1, v_period, p_dir, CASE WHEN p_gstin IS NULL THEN 'NAME' ELSE 'GSTIN' END, 'INVOICE_DATE', 'INCLUDED', v_doc, v_inv,
          p_dir || '|' || COALESCE(upper(p_gstin), v_slug) || '|INVOICE|' || regexp_replace(upper(p_no), '[^A-Z0-9]', '', 'g'),
          '[]', v_at, v_at)
  RETURNING id INTO v_item;

  IF p_manual THEN
    INSERT INTO gst_pack_source (tenant_id, item_id, kind, uploaded_by, document_id, collected_at)
    VALUES (1, v_item, 'MANUAL', 'local', v_doc, v_at);
  END IF;
  RETURN v_item;
END $$;

-- Our sales go to one B2B customer in Maharashtra (inter-state, IGST).
-- ---------------------------------------------------------------- August 2026
SELECT pg_temp.p16_row('IN', 'Cloudly Software Pvt Ltd',    '29AAHCC5512M1Z3', 'CL/26-27/0412', DATE '2026-08-04', 4500000, 'intra');
SELECT pg_temp.p16_row('IN', 'Google Cloud India Pvt Ltd',  '29AAGCG8213Q1ZJ', '5124800311',    DATE '2026-08-02', 1250000, 'intra');
-- ---------------------------------------------------------------- September 2026
SELECT pg_temp.p16_row('IN', 'Cloudly Software Pvt Ltd',    '29AAHCC5512M1Z3', 'CL/26-27/0533', DATE '2026-09-04', 4500000, 'intra');
SELECT pg_temp.p16_row('IN', 'Google Cloud India Pvt Ltd',  '29AAGCG8213Q1ZJ', '5124911876',    DATE '2026-09-02', 1310000, 'intra');
-- ---------------------------------------------------------------- October 2026 (no Google Cloud)
SELECT pg_temp.p16_row('IN', 'Cloudly Software Pvt Ltd',    '29AAHCC5512M1Z3', 'CL/26-27/0655', DATE '2026-10-04', 4500000, 'intra');
SELECT pg_temp.p16_row('OUT', 'Brightpath Retail Pvt Ltd',  '27AAKCB7731H1Z2', 'INV-0036',      DATE '2026-10-06', 20000000, 'inter');
SELECT pg_temp.p16_row('OUT', 'Brightpath Retail Pvt Ltd',  '27AAKCB7731H1Z2', 'INV-0037',      DATE '2026-10-13', 15000000, 'inter');
SELECT pg_temp.p16_row('OUT', 'Brightpath Retail Pvt Ltd',  '27AAKCB7731H1Z2', 'INV-0038',      DATE '2026-10-20', 12500000, 'inter');
SELECT pg_temp.p16_row('OUT', 'Brightpath Retail Pvt Ltd',  '27AAKCB7731H1Z2', 'INV-0039',      DATE '2026-10-27', 18000000, 'inter');

-- Notion: collected by a "Collect month" run from tools@acme.test as a PDF rendering of the email body (body_render);
-- the email is dated 40 days before it was collected, so the vendor's receipt link has expired (BODY_ONLY hint).
INSERT INTO gst_collection_run (tenant_id, period, trigger, started_by_sub, status, mailboxes_total, mailboxes_searched,
                                emails_found, docs_fetched, invoices_extracted, message, started_at, finished_at)
VALUES (1, '2026-10', 'UI', 'local', 'DONE', 1, 1, 1, 1, 1, 'p16 gate seed', '2026-11-12T08:29:00Z', '2026-11-12T08:31:00Z');

DO $$
DECLARE v_item BIGINT; v_doc BIGINT;
BEGIN
  v_item := pg_temp.p16_row('IN', 'Notion Labs Inc', NULL, 'NTN-2026-10-118', DATE '2026-10-03', 800000, 'none', FALSE);
  SELECT document_id INTO v_doc FROM gst_pack_item WHERE id = v_item;
  UPDATE document SET filename = 'email-body_Your-Notion-receipt.pdf' WHERE id = v_doc;
  INSERT INTO gst_pack_source (tenant_id, item_id, kind, mailbox, message_id, thread_id, attachment_id, email_link, email_date,
                               email_subject, email_from, collection_run_id, document_id, direction_hint, fetch_source, collected_at)
  VALUES (1, v_item, 'GMAIL', 'tools@acme.test', 'p16-msg-notion-oct', 'p16-thr-notion-oct', 'body',
          'https://mail.google.com/mail/u/0/#all/p16notionoct18f2c', '2026-10-03T08:30:00Z',
          'Your Notion receipt #NTN-2026-10-118', 'receipts@notion-billing.test',
          (SELECT max(id) FROM gst_collection_run WHERE tenant_id = 1 AND period = '2026-10'),
          v_doc, 'received', 'body_render', '2026-11-12T08:30:00Z');
END $$;

-- ---------------------------------------------------------------- November 2026 (no Cloudly; INV-0043 missing)
SELECT pg_temp.p16_row('IN', 'Google Cloud India Pvt Ltd',  '29AAGCG8213Q1ZJ', '5125022409',    DATE '2026-11-02', 1290000, 'intra');
SELECT pg_temp.p16_row('IN', 'Paperstack LLP',              '29AAQFP3390L1Z8', 'PS-1187',       DATE '2026-11-09', 650000, 'intra');
SELECT pg_temp.p16_row('OUT', 'Brightpath Retail Pvt Ltd',  '27AAKCB7731H1Z2', 'INV-0040',      DATE '2026-11-03', 21000000, 'inter');
SELECT pg_temp.p16_row('OUT', 'Brightpath Retail Pvt Ltd',  '27AAKCB7731H1Z2', 'INV-0041',      DATE '2026-11-06', 9000000, 'inter');
SELECT pg_temp.p16_row('OUT', 'Brightpath Retail Pvt Ltd',  '27AAKCB7731H1Z2', 'INV-0042',      DATE '2026-11-10', 14000000, 'inter');
SELECT pg_temp.p16_row('OUT', 'Brightpath Retail Pvt Ltd',  '27AAKCB7731H1Z2', 'INV-0044',      DATE '2026-11-17', 16500000, 'inter');
SELECT pg_temp.p16_row('OUT', 'Brightpath Retail Pvt Ltd',  '27AAKCB7731H1Z2', 'INV-0045',      DATE '2026-11-21', 11000000, 'inter');
SELECT pg_temp.p16_row('OUT', 'Brightpath Retail Pvt Ltd',  '27AAKCB7731H1Z2', 'INV-0046',      DATE '2026-11-26', 13250000, 'inter');

COMMIT;
