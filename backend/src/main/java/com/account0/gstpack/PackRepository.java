package com.account0.gstpack;

import com.account0.common.ApiException;
import com.account0.common.Tenant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.*;

/** SQL for gst_pack_item / gst_pack_source. Every statement is scoped by {@link Tenant#current()}. */
@Repository
public class PackRepository {
    private final JdbcTemplate jdbc;
    public PackRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    static final Set<String> ITEM_COLUMNS = Set.of("period", "direction", "direction_source", "period_source", "status", "exclude_reason",
            "skip_reason", "fail_reason", "forced_include", "invoice_id", "dedupe_key", "flags_json", "document_id");

    public long insertItem(String period, long documentId) {
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("INSERT INTO gst_pack_item(tenant_id, period, period_source, status, document_id) VALUES (?,?,'UPLOAD_MONTH','PROCESSING',?)", new String[]{"id"});
            ps.setLong(1, Tenant.current()); ps.setString(2, period); ps.setLong(3, documentId); return ps; }, kh);
        return kh.getKey().longValue();
    }

    public long insertManualSource(long itemId, String uploadedBy, long documentId) {
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("INSERT INTO gst_pack_source(tenant_id, item_id, kind, uploaded_by, document_id, collected_at) VALUES (?,?,'MANUAL',?,?,?)", new String[]{"id"});
            ps.setLong(1, Tenant.current()); ps.setLong(2, itemId); ps.setString(3, uploadedBy); ps.setLong(4, documentId); ps.setString(5, Instant.now().toString()); return ps; }, kh);
        return kh.getKey().longValue();
    }

    /** A Gmail document part (inbox0 candidate) for {@link #insertGmailSource}. attachmentId = inbox0's stable part id or "body". */
    public record GmailPart(String mailbox, String messageId, String threadId, String attachmentId, String filename, String emailLink,
                            String emailDate, String subject, String from, String directionHint) {}

    /**
     * The GMAIL source row of this exact part with what the upgrade check needs (its row's document, status and invoice
     * status), or null when the part was never collected.
     */
    public Map<String, Object> gmailSource(String mailbox, String messageId, String attachmentId) {
        List<Map<String, Object>> r = jdbc.queryForList("""
                SELECT s.id, s.item_id, s.document_id, s.fetch_source, s.link_host, i.document_id AS item_document_id, i.status AS item_status,
                       inv.status AS invoice_status, d.sha256 AS document_sha
                FROM gst_pack_source s
                JOIN gst_pack_item i ON i.id=s.item_id AND i.tenant_id=s.tenant_id
                LEFT JOIN invoice inv ON inv.id=i.invoice_id AND inv.tenant_id=i.tenant_id
                LEFT JOIN document d ON d.id=s.document_id AND d.tenant_id=s.tenant_id
                WHERE s.tenant_id=? AND s.kind='GMAIL' AND s.mailbox=? AND s.message_id=? AND s.attachment_id=? ORDER BY s.id LIMIT 1""",
                Tenant.current(), mailbox, messageId, attachmentId);
        return r.isEmpty() ? null : r.get(0);
    }

    /**
     * True when a collected part is a PDF rendering of the email body that may now be available as the vendor's own
     * document: part {@code body}, fetch_source body_render (or NULL = pre-V15), still its row's own document, the row
     * not PROCESSING and its invoice not CONFIRMED (architecture.md › Upgrade of body renderings).
     */
    public static boolean upgradable(Map<String, Object> src) {
        if (src == null) return false;
        Object fs = src.get("fetch_source");
        if (fs != null && !"body_render".equals(fs)) return false;
        if (src.get("document_id") == null || !Objects.equals(num(src.get("document_id")), num(src.get("item_document_id")))) return false;
        if ("PROCESSING".equals(src.get("item_status"))) return false;
        return !"CONFIRMED".equals(src.get("invoice_status"));
    }

    private static Long num(Object o) { return o instanceof Number n ? n.longValue() : null; }

    public void updateSourceFetch(long sourceId, String fetchSource, String linkHost, long documentId) {
        jdbc.update("UPDATE gst_pack_source SET fetch_source=?, link_host=?, document_id=? WHERE tenant_id=? AND id=?",
                fetchSource, linkHost, documentId, Tenant.current(), sourceId);
    }

    public long insertGmailSource(long itemId, GmailPart p, long documentId, long runId) { return insertGmailSource(itemId, p, documentId, runId, null, null); }

    public long insertGmailSource(long itemId, GmailPart p, long documentId, long runId, String fetchSource, String linkHost) {
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO gst_pack_source(tenant_id, item_id, kind, mailbox, message_id, thread_id, attachment_id, email_link, email_date,
                      email_subject, email_from, collection_run_id, document_id, direction_hint, collected_at, fetch_source, link_host)
                    VALUES (?,?,'GMAIL',?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                    new String[]{"id"});
            ps.setLong(1, Tenant.current()); ps.setLong(2, itemId); ps.setString(3, p.mailbox()); ps.setString(4, p.messageId()); ps.setString(5, p.threadId());
            ps.setString(6, p.attachmentId()); ps.setString(7, p.emailLink()); ps.setString(8, p.emailDate()); ps.setString(9, p.subject()); ps.setString(10, p.from());
            ps.setLong(11, runId); ps.setLong(12, documentId); ps.setString(13, p.directionHint()); ps.setString(14, Instant.now().toString());
            ps.setString(15, fetchSource); ps.setString(16, linkHost); return ps; }, kh);
        return kh.getKey().longValue();
    }

    /** inbox0's direction_hint of the item's first Gmail source (sent | received), or null. */
    public String mailboxDirectionHint(long itemId) {
        List<String> r = jdbc.queryForList("SELECT direction_hint FROM gst_pack_source WHERE tenant_id=? AND item_id=? AND kind='GMAIL' AND direction_hint IS NOT NULL ORDER BY id LIMIT 1",
                String.class, Tenant.current(), itemId);
        return r.isEmpty() ? null : r.get(0);
    }

    public Map<String, Object> item(long id) {
        List<Map<String, Object>> r = jdbc.queryForList("SELECT * FROM gst_pack_item WHERE tenant_id=? AND id=?", Tenant.current(), id);
        if (r.isEmpty()) throw ApiException.notFound("pack item " + id);
        return r.get(0);
    }

    public Map<String, Object> itemByDocument(long documentId) {
        List<Map<String, Object>> r = jdbc.queryForList("SELECT * FROM gst_pack_item WHERE tenant_id=? AND document_id=? ORDER BY id DESC LIMIT 1", Tenant.current(), documentId);
        return r.isEmpty() ? null : r.get(0);
    }

    /** The pack item that already holds a file with these bytes (as its own document or as any source's document). */
    public Long itemIdBySha(String sha) {
        List<Long> r = jdbc.queryForList("""
                SELECT i.id FROM gst_pack_item i JOIN document d ON d.id=i.document_id WHERE i.tenant_id=? AND d.sha256=?
                UNION
                SELECT s.item_id FROM gst_pack_source s JOIN document d ON d.id=s.document_id WHERE s.tenant_id=? AND d.sha256=?
                ORDER BY 1 LIMIT 1""", Long.class, Tenant.current(), sha, Tenant.current(), sha);
        return r.isEmpty() ? null : r.get(0);
    }

    /** Transaction-scoped lock on (tenant, dedupe key); released at commit/rollback. No-op for a null key. */
    public void lockDedupeKey(String key) {
        if (key == null) return;
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Tenant.current() + "|" + key);
    }

    public Long itemIdByKey(String key, long exceptItemId) {
        if (key == null) return null;
        List<Long> r = jdbc.queryForList("SELECT id FROM gst_pack_item WHERE tenant_id=? AND dedupe_key=? AND id<>? ORDER BY id LIMIT 1", Long.class, Tenant.current(), key, exceptItemId);
        return r.isEmpty() ? null : r.get(0);
    }

    /** Updates the given columns (whitelisted) + updated_at. Null values are written as NULL. */
    public void update(long id, Map<String, Object> cols) {
        if (cols.isEmpty()) return;
        StringBuilder sql = new StringBuilder("UPDATE gst_pack_item SET ");
        List<Object> args = new ArrayList<>();
        for (var e : cols.entrySet()) {
            if (!ITEM_COLUMNS.contains(e.getKey())) throw new IllegalArgumentException("column " + e.getKey());
            sql.append(e.getKey()).append("=?, "); args.add(e.getValue());
        }
        sql.append("updated_at=? WHERE tenant_id=? AND id=?");
        args.add(Instant.now().toString()); args.add(Tenant.current()); args.add(id);
        jdbc.update(sql.toString(), args.toArray());
    }

    public void moveSources(long fromItem, long toItem) {
        jdbc.update("UPDATE gst_pack_source SET item_id=? WHERE tenant_id=? AND item_id=?", toItem, Tenant.current(), fromItem);
    }

    public void deleteItem(long id) {
        jdbc.update("DELETE FROM gst_pack_source WHERE tenant_id=? AND item_id=?", Tenant.current(), id);
        jdbc.update("DELETE FROM gst_pack_item WHERE tenant_id=? AND id=?", Tenant.current(), id);
    }

    /** Pack rows of a month joined with their invoice figures and original document. */
    public List<Map<String, Object>> itemsForPeriod(String period) {
        return jdbc.queryForList("""
                SELECT p.*, i.status AS invoice_status, i.counterparty_name, i.counterparty_gstin, i.invoice_no, i.invoice_date, i.doc_type,
                       i.currency, i.foreign_amount, i.fx_rate, i.taxable_paise, i.cgst_paise, i.sgst_paise, i.igst_paise, i.cess_paise, i.total_paise,
                       i.reverse_charge, i.supply_type, i.flags_json AS invoice_flags_json, d.filename, d.mime
                FROM gst_pack_item p
                LEFT JOIN invoice i ON i.id=p.invoice_id AND i.tenant_id=p.tenant_id
                JOIN document d ON d.id=p.document_id AND d.tenant_id=p.tenant_id
                WHERE p.tenant_id=? AND p.period=?
                ORDER BY COALESCE(i.invoice_date, '9999'), p.id""", Tenant.current(), period);
    }

    public List<Map<String, Object>> itemRow(long id) {
        return jdbc.queryForList("""
                SELECT p.*, i.status AS invoice_status, i.counterparty_name, i.counterparty_gstin, i.invoice_no, i.invoice_date, i.doc_type,
                       i.currency, i.foreign_amount, i.fx_rate, i.taxable_paise, i.cgst_paise, i.sgst_paise, i.igst_paise, i.cess_paise, i.total_paise,
                       i.reverse_charge, i.supply_type, i.flags_json AS invoice_flags_json, d.filename, d.mime
                FROM gst_pack_item p
                LEFT JOIN invoice i ON i.id=p.invoice_id AND i.tenant_id=p.tenant_id
                JOIN document d ON d.id=p.document_id AND d.tenant_id=p.tenant_id
                WHERE p.tenant_id=? AND p.id=?""", Tenant.current(), id);
    }

    public List<Map<String, Object>> sourcesForItems(Collection<Long> itemIds) {
        if (itemIds.isEmpty()) return List.of();
        String in = String.join(",", Collections.nCopies(itemIds.size(), "?"));
        List<Object> args = new ArrayList<>(); args.add(Tenant.current()); args.addAll(itemIds);
        return jdbc.queryForList("SELECT * FROM gst_pack_source WHERE tenant_id=? AND item_id IN (" + in + ") ORDER BY id", args.toArray());
    }

    public List<Map<String, Object>> sources(long itemId) {
        return jdbc.queryForList("SELECT * FROM gst_pack_source WHERE tenant_id=? AND item_id=? ORDER BY id", Tenant.current(), itemId);
    }

    public List<Map<String, Object>> months() {
        return jdbc.queryForList("""
                SELECT period,
                       SUM(CASE WHEN direction='IN' AND status IN ('INCLUDED','EXCLUDED') THEN 1 ELSE 0 END) AS in_count,
                       SUM(CASE WHEN direction='OUT' AND status IN ('INCLUDED','EXCLUDED') THEN 1 ELSE 0 END) AS out_count,
                       SUM(CASE WHEN direction IS NULL AND status IN ('INCLUDED','EXCLUDED') THEN 1 ELSE 0 END) AS needs_direction,
                       SUM(CASE WHEN status='SKIPPED' THEN 1 ELSE 0 END) AS skipped,
                       SUM(CASE WHEN status='PROCESSING' THEN 1 ELSE 0 END) AS processing
                FROM gst_pack_item WHERE tenant_id=? GROUP BY period ORDER BY period DESC""", Tenant.current());
    }

    /** Latest stored extraction JSON for a document, or null. */
    public String latestExtraction(long documentId) {
        List<String> r = jdbc.queryForList("SELECT raw_json FROM extraction WHERE tenant_id=? AND document_id=? ORDER BY id DESC LIMIT 1", String.class, Tenant.current(), documentId);
        return r.isEmpty() ? null : r.get(0);
    }

    public int confirmedInvoices(String period) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM invoice WHERE tenant_id=? AND period=? AND status='CONFIRMED'", Integer.class, Tenant.current(), period);
        return n == null ? 0 : n;
    }

    public String documentSha(long documentId) {
        return jdbc.queryForObject("SELECT sha256 FROM document WHERE tenant_id=? AND id=?", String.class, Tenant.current(), documentId);
    }
}
