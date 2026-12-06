-- P14 (C17 upgrade): where inbox0 got a Gmail document from, so a PDF rendering of the email body can later be
-- upgraded to the vendor's real PDF (inbox0 get_invoice_document `source` / `link_host`).
ALTER TABLE gst_pack_source ADD COLUMN fetch_source TEXT;   -- attachment | hosted_link | body_render | NULL (MANUAL)
ALTER TABLE gst_pack_source ADD COLUMN link_host TEXT;      -- host only, NULL unless hosted_link

-- Backfill: before V15 a 'body' part was always inbox0's rendering of the email body; any other part an attachment.
UPDATE gst_pack_source SET fetch_source = 'body_render' WHERE kind = 'GMAIL' AND attachment_id = 'body';
UPDATE gst_pack_source SET fetch_source = 'attachment' WHERE kind = 'GMAIL' AND attachment_id IS NOT NULL AND attachment_id <> 'body';

-- Re-asked body renderings whose row switched to the vendor document.
ALTER TABLE gst_collection_run ADD COLUMN docs_upgraded INTEGER NOT NULL DEFAULT 0;
