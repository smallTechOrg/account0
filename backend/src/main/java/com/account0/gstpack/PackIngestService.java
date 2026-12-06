package com.account0.gstpack;

import com.account0.common.ApiException;
import com.account0.common.AuditService;
import com.account0.common.Money;
import com.account0.company.CompanyService;
import com.account0.documents.DocumentService;
import com.account0.extraction.ExtractionMapper;
import com.account0.invoice.Flag;
import com.account0.invoice.InvoiceService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.util.*;

/**
 * GST month pack ingest (C16): upload → PROCESSING row → (one extraction call, ExtractionWorker) → afterExtraction:
 * skip kinds → SKIPPED; else draft invoice → direction (deterministic first, AI second) → period → dedupe → INCLUDED.
 * The pack never confirms invoices and never posts to the ledger.
 */
@Service
public class PackIngestService {
    private static final Logger log = LoggerFactory.getLogger(PackIngestService.class);
    public static final String ACTOR = "system:gst-pack";
    public static final List<String> TYPES = List.of("application/pdf", "image/png", "image/jpeg", "image/webp");
    public static final long MAX_BYTES = 25L * 1024 * 1024;
    public static final double AI_MIN_CONFIDENCE = 0.8;

    private final PackRepository repo;
    private final DocumentService docs;
    private final InvoiceService invoices;
    private final CompanyService company;
    private final AuditService audit;
    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final ZoneId zone;

    public PackIngestService(PackRepository repo, DocumentService docs, InvoiceService invoices, CompanyService company, AuditService audit,
                             JdbcTemplate jdbc, ObjectMapper om, @Value("${account0.timezone:Asia/Kolkata}") String tz) {
        this.repo = repo; this.docs = docs; this.invoices = invoices; this.company = company; this.audit = audit; this.jdbc = jdbc; this.om = om;
        this.zone = ZoneId.of(tz);
    }

    public record UploadFile(String filename, String contentType, byte[] bytes) {}
    record Decision(String direction, String source, List<Flag> flags) {}

    public static String checkPeriod(String period) {
        if (period == null || !period.matches("\\d{4}-(0[1-9]|1[0-2])")) throw ApiException.bad("period must be YYYY-MM, got '" + period + "'");
        return period;
    }

    // ---------------------------------------------------------------- upload
    /** Stores the files of one upload into a month. Identical bytes already in a pack row → a MANUAL source on that row, no extraction. */
    public Map<String, Object> upload(String period, List<UploadFile> files) {
        checkPeriod(period);
        if (files == null || files.isEmpty()) throw ApiException.bad("no files");
        List<String> errors = new ArrayList<>();
        List<UploadFile> ok = new ArrayList<>();
        for (UploadFile f : files) {
            String mime = DocumentService.mimeFor(f.filename(), f.contentType());
            if (!TYPES.contains(mime)) errors.add("Unsupported file type " + mime + " (" + f.filename() + "). Use PDF, PNG, JPG or WEBP.");
            else if (f.bytes().length == 0) errors.add("Empty file " + f.filename());
            else if (f.bytes().length > MAX_BYTES) errors.add(f.filename() + " is larger than 25 MB.");
            else ok.add(new UploadFile(f.filename(), mime, f.bytes()));
        }
        if (ok.isEmpty()) throw ApiException.bad(String.join(" ", errors));
        long batch = docs.newBatch("GST_PACK");
        List<Map<String, Object>> items = new ArrayList<>();
        for (UploadFile f : ok) {
            long t0 = System.nanoTime();
            Long existing = repo.itemIdBySha(DocumentService.sha256(f.bytes()));
            if (existing != null) {
                Map<String, Object> it = repo.item(existing);
                long docId = docs.storeUnqueued(f.bytes(), f.filename(), f.contentType(), "GST_PACK_UPLOAD", batch, ((Number) it.get("document_id")).longValue());
                repo.insertManualSource(existing, "you", docId);
                audit.record("user", "gst_pack_item", existing, "add_source", "source", null, "MANUAL document #" + docId, "identical file re-uploaded (" + f.filename() + ")");
                logStep(existing, docId, "upload", "DUPLICATE_BYTES", t0);
                items.add(uploadItem(existing, docId, f.filename(), (String) it.get("status"), true));
            } else {
                long docId = docs.storeUnqueued(f.bytes(), f.filename(), f.contentType(), "GST_PACK_UPLOAD", batch, null);
                long itemId = repo.insertItem(period, docId);
                repo.insertManualSource(itemId, "you", docId);
                audit.record("user", "gst_pack_item", itemId, "create", "status", null, "PROCESSING", "uploaded " + f.filename() + " into " + period);
                logStep(itemId, docId, "upload", "QUEUED", t0);
                docs.requeue(docId);   // after the row exists, so the worker always finds it
                items.add(uploadItem(itemId, docId, f.filename(), "PROCESSING", false));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("batchId", batch);
        out.put("items", items);
        if (!errors.isEmpty()) out.put("errors", errors);
        return out;
    }

    private static Map<String, Object> uploadItem(long id, long docId, String filename, String status, boolean dup) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id); m.put("documentId", docId); m.put("filename", filename); m.put("status", status); m.put("duplicate", dup);
        return m;
    }

    // ---------------------------------------------------------------- after extraction
    /** Called by ExtractionService for GST_PACK_* documents after the extraction row is stored. */
    @Transactional
    public void afterExtraction(long documentId, JsonNode json, ExtractionMapper.Result mapped, String stopReason) {
        long t0 = System.nanoTime();
        Map<String, Object> item = repo.itemByDocument(documentId);
        if (item == null) {
            log.warn("gstpack.ingest item=none doc={} step=after-extraction status=NO_ROW latencyMs=0", documentId);
            docs.setStatus(documentId, "FAILED", "GST pack row for this document no longer exists");
            return;
        }
        long itemId = ((Number) item.get("id")).longValue();
        String skip = mapped != null && mapped.skipReason() != null ? mapped.skipReason() : ExtractionMapper.skipReason(json);
        if (skip != null && !isTrue(item.get("forced_include"))) {
            Map<String, Object> u = new LinkedHashMap<>();
            u.put("status", "SKIPPED"); u.put("skip_reason", skip); u.put("fail_reason", null);
            repo.update(itemId, u);
            docs.setStatus(documentId, "SKIPPED", skip);
            audit.record(ACTOR, "gst_pack_item", itemId, "skip", "status", item.get("status"), "SKIPPED", skip);
            logStep(itemId, documentId, "route", "SKIPPED", t0);
            return;
        }
        buildIncluded(item, json, stopReason);
        logStep(itemId, documentId, "after-extraction", "DONE", t0);
    }

    /** Extraction failed (LLM error, invalid JSON, or an exception): the row becomes FAILED with the reason. */
    public void extractionFailed(long documentId, String reason) {
        Map<String, Object> item = repo.itemByDocument(documentId);
        if (item == null) return;
        long itemId = ((Number) item.get("id")).longValue();
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("status", "FAILED"); u.put("fail_reason", reason == null ? "Extraction failed" : reason);
        repo.update(itemId, u);
        audit.record(ACTOR, "gst_pack_item", itemId, "fail", "status", item.get("status"), "FAILED", reason);
        logStep(itemId, documentId, "extract", "FAILED", System.nanoTime());
    }

    /** Draft → direction → period → dedupe. Returns the id of the surviving pack row (this one, or the row it duplicates). */
    long buildIncluded(Map<String, Object> item, JsonNode json, String stopReason) {
        long t0 = System.nanoTime();
        long itemId = ((Number) item.get("id")).longValue();
        long documentId = ((Number) item.get("document_id")).longValue();
        Map<String, Object> co = company.get();
        String gstin = str(co.get("gstin")), legal = str(co.get("legal_name")), trade = str(co.get("trade_name"));
        Decision dec = decideDirection(json, gstin, legal, trade);
        if (dec.direction() == null) dec = mailboxDirection(repo.mailboxDirectionHint(itemId), dec);
        ExtractionMapper.Result m = ExtractionMapper.map(json, gstin, legal, invoiceDirection(dec.direction()));
        List<Flag> flags = new ArrayList<>(m.flags());
        flags.addAll(dec.flags());
        if ("max_tokens".equals(stopReason)) flags.add(Flag.warn("lines", "TRUNCATED", "Extraction output hit the token limit; some lines may be missing."));
        long invoiceId = invoices.createDraft(documentId, m.header(), m.lines(), flags, ACTOR);
        logStep(itemId, documentId, "draft", "OK", t0);

        String[] per = period((String) m.header().get("invoice_date"), itemId, (String) item.get("period"));
        String key = dedupeKey(dec.direction(), m.header());
        // Collection workers run in parallel: two copies of one invoice (e.g. from two mailboxes) must not both pass
        // the check below. The lock holds until this transaction commits, so the second copy sees the first and merges.
        repo.lockDedupeKey(key);
        Long survivor = repo.itemIdByKey(key, itemId);
        if (survivor != null) {
            mergeInto(itemId, documentId, invoiceId, survivor);
            logStep(itemId, documentId, "dedupe", "DUPLICATE_OF_" + survivor, t0);
            return survivor;
        }
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("status", "INCLUDED"); u.put("direction", dec.direction()); u.put("direction_source", dec.source());
        u.put("period", per[0]); u.put("period_source", per[1]); u.put("invoice_id", invoiceId); u.put("dedupe_key", key);
        u.put("flags_json", json(dec.flags())); u.put("fail_reason", null);
        repo.update(itemId, u);
        docs.setStatus(documentId, "NEEDS_REVIEW", null);
        audit.record(ACTOR, "gst_pack_item", itemId, "include", "status", item.get("status"), "INCLUDED",
                "direction " + (dec.direction() == null ? "needed" : dec.direction() + " (" + dec.source() + ")") + ", period " + per[0] + " (" + per[1] + ")");
        logStep(itemId, documentId, "dedupe", dec.direction() == null ? "NEEDS_DIRECTION" : "INCLUDED", t0);
        return itemId;
    }

    private void mergeInto(long itemId, long documentId, long invoiceId, long survivor) {
        String reason = "duplicate of pack item " + survivor;
        repo.moveSources(itemId, survivor);
        repo.deleteItem(itemId);
        try { invoices.reject(invoiceId, reason); }
        catch (ApiException e) {   // e.g. a locked period: still keep the duplicate out of Review
            jdbc.update("UPDATE invoice SET status='REJECTED' WHERE tenant_id=? AND id=?", com.account0.common.Tenant.current(), invoiceId);
            audit.record(ACTOR, "invoice", invoiceId, "reject", "status", "DRAFT", "REJECTED", reason);
        }
        Object survivorDoc = repo.item(survivor).get("document_id");
        jdbc.update("UPDATE document SET status='DUPLICATE', duplicate_of=?, error=? WHERE tenant_id=? AND id=?",
                survivorDoc, "Same invoice as pack item " + survivor, com.account0.common.Tenant.current(), documentId);
        audit.record(ACTOR, "gst_pack_item", survivor, "merge_duplicate", "source", null, "document #" + documentId, reason + "; draft #" + invoiceId + " rejected; transient row " + itemId + " removed");
    }

    // ---------------------------------------------------------------- upgrade to the vendor PDF (C17)
    /** The row as it was before its body rendering was swapped for the vendor document. */
    public record UpgradeSnapshot(long itemId, long oldDocumentId, Map<String, Object> row, String fxRate, String oldInvoiceNo) {}
    /** upgraded = the row now uses the vendor document; otherwise reason says why the row was kept as it was. */
    public record UpgradeResult(boolean upgraded, String reason, List<String> notes) {}

    /** Points the row at the new document (PROCESSING) and remembers the row so it can be restored or its user choices re-applied. */
    @Transactional
    public UpgradeSnapshot beginUpgrade(long itemId, long newDocumentId) {
        Map<String, Object> row = new LinkedHashMap<>(repo.item(itemId));
        long oldDoc = ((Number) row.get("document_id")).longValue();
        String fx = null;
        if (row.get("invoice_id") != null) {
            Object r = invoices.get(((Number) row.get("invoice_id")).longValue()).get("fx_rate");
            fx = r == null ? null : r.toString();
        }
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("document_id", newDocumentId); u.put("status", "PROCESSING");
        repo.update(itemId, u);
        return new UpgradeSnapshot(itemId, oldDoc, row, fx, extractedInvoiceNo(oldDoc));
    }

    /**
     * After the vendor document's extraction: FAILED → the row is restored; otherwise the previous draft is rejected, the
     * user's choices (excluded, USER direction, FX rate) are re-applied, a changed invoice number adds UPGRADED_DOCUMENT,
     * and the source row follows the new document. One audit entry "upgrade_document". Not one transaction on purpose:
     * a refused re-application (e.g. a closed period) is caught and noted, and must not mark the whole step rollback-only.
     */
    public UpgradeResult finishUpgrade(UpgradeSnapshot snap, long newDocumentId, long sourceId, String fetchSource, String linkHost) {
        long itemId = snap.itemId();
        Map<String, Object> old = snap.row();
        Map<String, Object> item = repo.itemByDocument(newDocumentId);
        if (item != null && !List.of("INCLUDED", "EXCLUDED", "SKIPPED").contains(String.valueOf(item.get("status")))) {
            String why = item.get("fail_reason") == null ? "extraction did not finish" : item.get("fail_reason").toString();
            Map<String, Object> u = new LinkedHashMap<>();
            for (String c : ITEM_RESTORE) u.put(c, old.get(c));
            repo.update(itemId, u);
            audit.record(ACTOR, "gst_pack_item", itemId, "upgrade_document_failed", "document_id", newDocumentId, snap.oldDocumentId(),
                    "vendor PDF could not be read (" + why + "); kept the email-body version");
            return new UpgradeResult(false, "the vendor PDF could not be read (" + why + "); kept the email-body version", List.of());
        }
        List<String> notes = new ArrayList<>();
        Long oldInvoice = old.get("invoice_id") == null ? null : ((Number) old.get("invoice_id")).longValue();
        Long newInvoice = item == null || item.get("invoice_id") == null ? null : ((Number) item.get("invoice_id")).longValue();
        String reason = "replaced by the vendor PDF (document #" + newDocumentId + ")";
        if (oldInvoice != null && !oldInvoice.equals(newInvoice)) {
            try { invoices.reject(oldInvoice, reason); }
            catch (ApiException e) {
                jdbc.update("UPDATE invoice SET status='REJECTED' WHERE tenant_id=? AND id=?", com.account0.common.Tenant.current(), oldInvoice);
                audit.record(ACTOR, "invoice", oldInvoice, "reject", "status", "DRAFT", "REJECTED", reason);
            }
        }
        jdbc.update("UPDATE document SET duplicate_of=?, error=? WHERE tenant_id=? AND id=?", newDocumentId, "Replaced by the vendor PDF (document #" + newDocumentId + ")",
                com.account0.common.Tenant.current(), snap.oldDocumentId());
        repo.updateSourceFetch(sourceId, fetchSource, linkHost, newDocumentId);
        if (item == null) {   // its dedupe key matched another row: merged into it as a source (normal duplicate rule)
            audit.record(ACTOR, "gst_pack_item", itemId, "upgrade_document", "document_id", snap.oldDocumentId(), newDocumentId,
                    "email body → vendor PDF" + (linkHost == null ? "" : " (" + linkHost + ")") + "; same invoice as another row, merged into it");
            return new UpgradeResult(true, null, List.of());
        }
        String status = String.valueOf(item.get("status"));
        if (newInvoice != null) {
            Object oldDir = old.get("direction");
            if ("USER".equals(old.get("direction_source")) && oldDir != null) {
                try { setDirection(itemId, oldDir.toString()); }
                catch (ApiException e) { notes.add("could not keep your In/Out choice: " + e.getMessage()); }
            }
            if (snap.fxRate() != null) {
                Map<String, Object> inv = invoices.get(newInvoice);
                if (inv.get("fx_rate") == null && inv.get("currency") != null && !"INR".equals(inv.get("currency"))) {
                    try { setFx(itemId, snap.fxRate()); }
                    catch (ApiException e) { notes.add("could not keep your FX rate: " + e.getMessage()); }
                }
            }
            if ("EXCLUDED".equals(old.get("status")) && "INCLUDED".equals(repo.item(itemId).get("status"))) {
                Map<String, Object> u = new LinkedHashMap<>(); u.put("status", "EXCLUDED"); u.put("exclude_reason", old.get("exclude_reason"));
                repo.update(itemId, u);
                status = "EXCLUDED";
            }
        }
        String newNo = extractedInvoiceNo(newDocumentId), oldNo = snap.oldInvoiceNo();
        boolean contradicts = oldNo != null && newNo != null && !Objects.equals(normInvoiceNo(oldNo), normInvoiceNo(newNo));
        if (contradicts) {
            Map<String, Object> cur = repo.item(itemId);
            List<Object> fl = new ArrayList<>();
            try { fl.addAll(om.readValue(String.valueOf(cur.get("flags_json")), new TypeReference<List<Object>>() {})); } catch (Exception ignored) { }
            fl.add(Flag.warn("document", "UPGRADED_DOCUMENT", "The vendor PDF shows invoice " + newNo + "; the email body showed " + oldNo
                    + ". Your choices on this row were kept — check."));
            Map<String, Object> u = new LinkedHashMap<>(); u.put("flags_json", json(fl));
            repo.update(itemId, u);
        }
        audit.record(ACTOR, "gst_pack_item", itemId, "upgrade_document", "document_id", snap.oldDocumentId(), newDocumentId,
                "email body → vendor PDF" + (linkHost == null ? " (" + fetchSource + ")" : " (" + linkHost + ")") + "; status " + old.get("status") + " → " + status
                        + (contradicts ? "; invoice number changed " + oldNo + " → " + newNo + " (flagged)" : "")
                        + (notes.isEmpty() ? "" : "; " + String.join("; ", notes)));
        return new UpgradeResult(true, null, notes);
    }

    static final List<String> ITEM_RESTORE = List.of("document_id", "period", "direction", "direction_source", "period_source", "status", "exclude_reason",
            "skip_reason", "fail_reason", "forced_include", "invoice_id", "dedupe_key", "flags_json");

    private String extractedInvoiceNo(long documentId) {
        String raw = repo.latestExtraction(documentId);
        if (raw == null) return null;
        try { return ExtractionMapper.v(om.readTree(raw).get("invoice_no")); } catch (Exception e) { return null; }
    }

    // ---------------------------------------------------------------- rules
    /** agent.md › Direction decision: GSTIN, then our legal/trade name, then the AI's our_role (≥ 0.8). Deterministic beats AI. */
    static Decision decideDirection(JsonNode j, String ourGstin, String legal, String trade) {
        JsonNode sup = j.path("supplier"), rec = j.path("recipient");
        String supG = ExtractionMapper.norm(ExtractionMapper.v(sup.get("gstin"))), recG = ExtractionMapper.norm(ExtractionMapper.v(rec.get("gstin")));
        String supN = ExtractionMapper.v(sup.get("name")), recN = ExtractionMapper.v(rec.get("name"));
        String det = null, src = null;
        String g = ExtractionMapper.norm(ourGstin);
        if (g != null && !g.isEmpty()) {
            if (g.equals(supG)) { det = "OUT"; src = "GSTIN"; }
            else if (g.equals(recG)) { det = "IN"; src = "GSTIN"; }
        }
        if (det == null) for (String n : new String[]{legal, trade}) {
            if (n == null || n.isBlank()) continue;
            if (ExtractionMapper.nameMatch(n, supN)) { det = "OUT"; src = "NAME"; break; }
            if (ExtractionMapper.nameMatch(n, recN)) { det = "IN"; src = "NAME"; break; }
        }
        String role = ExtractionMapper.v(j.get("our_role"));
        double conf = j.path("our_role").path("confidence").asDouble(0);
        String ai = null;
        if (role != null && conf >= AI_MIN_CONFIDENCE) {
            role = role.toUpperCase(Locale.ROOT);
            if (role.equals("SUPPLIER")) ai = "OUT"; else if (role.equals("RECIPIENT")) ai = "IN";
        }
        List<Flag> flags = new ArrayList<>();
        if (det != null) {
            if (src.equals("NAME")) flags.add(Flag.warn("direction", "DIRECTION_BY_NAME", "Direction decided from your company name (your GSTIN is not on the document) — please check."));
            if (ai != null && !ai.equals(det))
                flags.add(Flag.warn("direction", "DIRECTION_CONFLICT", "The AI read this document the other way round (" + ai + "); your " + (src.equals("GSTIN") ? "GSTIN" : "company name") + " on it says " + det + ". Check the direction."));
            return new Decision(det, src, flags);
        }
        if (ai != null) {
            flags.add(Flag.warn("direction", "DIRECTION_AI", "Direction decided by AI — check."));
            return new Decision(ai, "AI", flags);
        }
        return new Decision(null, null, flags);
    }

    /**
     * agent.md › Direction decision, step 4 (Gmail sources only, after GSTIN / name / AI): an email sent from one of the
     * person's mailboxes → OUT, received → IN (source MAILBOX, warn flag). Otherwise the decision is unchanged.
     */
    static Decision mailboxDirection(String hint, Decision dec) {
        if (hint == null) return dec;
        String d = switch (hint.toLowerCase(Locale.ROOT)) { case "sent" -> "OUT"; case "received" -> "IN"; default -> null; };
        if (d == null) return dec;
        List<Flag> flags = new ArrayList<>(dec.flags());
        flags.add(Flag.warn("direction", "DIRECTION_MAILBOX", "Direction taken from the mailbox (the email was " + hint.toLowerCase(Locale.ROOT) + ") — check."));
        return new Decision(d, "MAILBOX", flags);
    }

    static final List<String> COUNTERPARTY_FIELDS = List.of("counterparty_name", "counterparty_gstin", "counterparty_country");

    /**
     * Which side of the document is us: TRUE = supplier, FALSE = recipient, null = neither or both.
     * Our GSTIN decides first; only when it identifies neither side does the legal/trade name match decide.
     */
    static Boolean usIsSupplier(JsonNode j, String ourGstin, String legal, String trade) {
        JsonNode sup = j.path("supplier"), rec = j.path("recipient");
        String g = ExtractionMapper.norm(ourGstin);
        if (g != null && !g.isEmpty()) {
            boolean s = g.equals(ExtractionMapper.norm(ExtractionMapper.v(sup.get("gstin"))));
            boolean r = g.equals(ExtractionMapper.norm(ExtractionMapper.v(rec.get("gstin"))));
            if (s != r) return s;
            if (s) return null;   // our GSTIN on both sides: cannot tell
        }
        String supN = ExtractionMapper.v(sup.get("name")), recN = ExtractionMapper.v(rec.get("name"));
        boolean s = false, r = false;
        for (String n : new String[]{legal, trade}) {
            if (n == null || n.isBlank()) continue;
            s |= ExtractionMapper.nameMatch(n, supN);
            r |= ExtractionMapper.nameMatch(n, recN);
        }
        return s == r ? null : s;
    }

    /** Counterparty fields (name, GSTIN, country) of the side that is NOT us; null when {@link #usIsSupplier} cannot tell. */
    static Map<String, Object> counterpartyNotUs(JsonNode j, String ourGstin, String legal, String trade) {
        Boolean usSup = usIsSupplier(j, ourGstin, legal, trade);
        if (usSup == null) return null;
        ExtractionMapper.Result m = ExtractionMapper.map(j, ourGstin, legal, usSup ? "SALE" : "PURCHASE");
        Map<String, Object> cp = new LinkedHashMap<>();
        for (String f : COUNTERPARTY_FIELDS) cp.put(f, m.header().get(f));
        return cp;
    }

    static String invoiceDirection(String packDir) { return packDir == null ? null : packDir.equals("OUT") ? "SALE" : "PURCHASE"; }

    /** [period, period_source]: invoice date month → email date month (Gmail sources) → upload month. */
    String[] period(String invoiceDate, long itemId, String uploadPeriod) {
        if (invoiceDate != null) {
            try { return new String[]{YearMonth.from(LocalDate.parse(invoiceDate.trim())).toString(), "INVOICE_DATE"}; } catch (Exception ignored) {}
        }
        for (Map<String, Object> s : repo.sources(itemId)) {
            Object ed = s.get("email_date");
            if (ed == null) continue;
            try { return new String[]{YearMonth.from(OffsetDateTime.parse(ed.toString()).atZoneSameInstant(zone)).toString(), "EMAIL_DATE"}; } catch (Exception ignored) {}
            try { return new String[]{YearMonth.from(Instant.parse(ed.toString()).atZone(zone)).toString(), "EMAIL_DATE"}; } catch (Exception ignored) {}
        }
        return new String[]{uploadPeriod, "UPLOAD_MONTH"};
    }

    /** direction|counterparty (GSTIN, else normalised name)|doc type|normalised invoice no; null when any part is unknown. */
    static String dedupeKey(String direction, Map<String, Object> h) {
        if (direction == null) return null;
        String no = normInvoiceNo(str(h.get("invoice_no")));
        if (no == null) return null;
        String g = ExtractionMapper.norm(str(h.get("counterparty_gstin")));
        String party = g != null && !g.isEmpty() ? g : normName(str(h.get("counterparty_name")));
        if (party == null) return null;
        String type = h.get("doc_type") == null ? "INVOICE" : h.get("doc_type").toString();
        return direction + "|" + party + "|" + type + "|" + no;
    }

    static String normInvoiceNo(String s) {
        if (s == null) return null;
        // leading zeros are stripped per number group before punctuation goes ("INV/0042" = "inv-42")
        String t = s.toUpperCase(Locale.ROOT).replaceAll("(?<![0-9])0+(?=[0-9])", "").replaceAll("[^A-Z0-9]", "");
        return t.isEmpty() ? null : t;
    }

    static String normName(String s) {
        if (s == null) return null;
        String t = s.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        return t.isEmpty() ? null : t;
    }

    // ---------------------------------------------------------------- user actions
    @Transactional
    public long exclude(long id, String reason) {
        Map<String, Object> it = repo.item(id);
        String st = (String) it.get("status");
        if (!List.of("INCLUDED", "EXCLUDED").contains(st)) throw ApiException.bad("Only included rows can be excluded (this row is " + st + ").");
        String r = reason == null || reason.isBlank() ? null : reason.trim();
        Map<String, Object> u = new LinkedHashMap<>(); u.put("status", "EXCLUDED"); u.put("exclude_reason", r);
        repo.update(id, u);
        audit.record("user", "gst_pack_item", id, "exclude", "status", st, "EXCLUDED", r);
        return id;
    }

    @Transactional
    public long restore(long id) {
        Map<String, Object> it = repo.item(id);
        String st = (String) it.get("status");
        if ("INCLUDED".equals(st)) return id;
        if (!"EXCLUDED".equals(st)) throw ApiException.bad("Only excluded rows can be restored (this row is " + st + ").");
        Map<String, Object> u = new LinkedHashMap<>(); u.put("status", "INCLUDED"); u.put("exclude_reason", null);
        repo.update(id, u);
        audit.record("user", "gst_pack_item", id, "restore", "status", st, "INCLUDED", it.get("exclude_reason") == null ? null : "was: " + it.get("exclude_reason"));
        return id;
    }

    /** "This is an invoice": builds the draft from the stored extraction (no LLM call). Returns the surviving row id. */
    @Transactional
    public long include(long id) {
        Map<String, Object> it = repo.item(id);
        if (!"SKIPPED".equals(it.get("status"))) throw ApiException.bad("Only skipped rows can be force-included (this row is " + it.get("status") + ").");
        String raw = repo.latestExtraction(((Number) it.get("document_id")).longValue());
        if (raw == null) throw ApiException.bad("No stored extraction for this document — use Retry.");
        JsonNode json;
        try { json = om.readTree(raw); } catch (Exception e) { throw ApiException.bad("Stored extraction is not readable — use Retry."); }
        Map<String, Object> u = new LinkedHashMap<>(); u.put("forced_include", 1);
        repo.update(id, u);
        audit.record("user", "gst_pack_item", id, "force_include", "status", "SKIPPED", "INCLUDED", "was skipped: " + it.get("skip_reason"));
        Map<String, Object> fresh = repo.item(id);
        return buildIncluded(fresh, json, null);
    }

    /**
     * Flip / set In↔Out. The flip means "this row belongs to the other list" — NOT "the other party is the counterparty":
     * the counterparty stays the side of the document that is not us (see {@link #counterpartyNotUs}). A first pick on a
     * needs-direction row (no direction yet) maps the other side of the document from the chosen direction.
     */
    @Transactional
    public long setDirection(long id, String direction) {
        if (!"IN".equals(direction) && !"OUT".equals(direction)) throw ApiException.bad("direction must be IN or OUT");
        Map<String, Object> it = repo.item(id);
        if (it.get("invoice_id") == null) throw ApiException.bad("This row has no invoice yet (" + it.get("status") + ").");
        long invoiceId = ((Number) it.get("invoice_id")).longValue();
        Map<String, Object> inv = invoices.get(invoiceId);
        if ("CONFIRMED".equals(inv.get("status"))) throw new ApiException(HttpStatus.CONFLICT, "Invoice #" + invoiceId + " is confirmed — reopen it in Review first.");
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("direction", invoiceDirection(direction));
        String raw = repo.latestExtraction(((Number) it.get("document_id")).longValue());
        if (raw != null) {
            try {
                Map<String, Object> co = company.get();
                JsonNode doc = om.readTree(raw);
                Map<String, Object> cp;
                if (it.get("direction") == null) {
                    // first pick on a needs-direction row: the user's choice is what tells us which side we are
                    ExtractionMapper.Result m = ExtractionMapper.map(doc, str(co.get("gstin")), str(co.get("legal_name")), invoiceDirection(direction));
                    cp = new LinkedHashMap<>();
                    for (String f : COUNTERPARTY_FIELDS) cp.put(f, m.header().get(f));
                } else {
                    // a flip: the counterparty stays the side that is not us; null = cannot tell → keep the current counterparty
                    cp = counterpartyNotUs(doc, str(co.get("gstin")), str(co.get("legal_name")), str(co.get("trade_name")));
                }
                if (cp != null) change.putAll(cp);
            } catch (Exception e) { throw ApiException.bad("Stored extraction is not readable: " + e.getMessage()); }
        }
        Map<String, Object> keyBasis = new LinkedHashMap<>(inv);
        keyBasis.putAll(change);
        String key = dedupeKey(direction, keyBasis);
        repo.lockDedupeKey(key);
        Long clash = repo.itemIdByKey(key, id);
        if (clash != null) throw new ApiException(HttpStatus.CONFLICT, "Same invoice is already row " + clash);
        invoices.update(invoiceId, change, "user");
        dropDirectionUnknownFlag(invoiceId);
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("direction", direction); u.put("direction_source", "USER"); u.put("dedupe_key", key); u.put("flags_json", "[]");
        repo.update(id, u);
        audit.record("user", "gst_pack_item", id, "direction", "direction", it.get("direction"), direction, "set by user (was " + it.get("direction_source") + ")");
        return id;
    }

    private void dropDirectionUnknownFlag(long invoiceId) {
        String fj = jdbc.queryForObject("SELECT flags_json FROM invoice WHERE tenant_id=? AND id=?", String.class, com.account0.common.Tenant.current(), invoiceId);
        try {
            List<Map<String, Object>> fl = om.readValue(fj, new TypeReference<List<Map<String, Object>>>() {});
            if (fl.removeIf(f -> "DIRECTION_UNKNOWN".equals(f.get("code"))))
                jdbc.update("UPDATE invoice SET flags_json=? WHERE tenant_id=? AND id=?", om.writeValueAsString(fl), com.account0.common.Tenant.current(), invoiceId);
        } catch (Exception ignored) { /* flags are advisory */ }
    }

    /** Sets the draft's fx_rate and INR amounts (foreign × rate, rounded to the paisa) through InvoiceService.update. */
    @Transactional
    public long setFx(long id, String fxRate) {
        BigDecimal rate;
        try { rate = new BigDecimal(fxRate == null ? "" : fxRate.trim()); } catch (Exception e) { throw ApiException.bad("fxRate must be a number like 83.25"); }
        if (rate.signum() <= 0) throw ApiException.bad("fxRate must be greater than 0");
        Map<String, Object> it = repo.item(id);
        if (it.get("invoice_id") == null) throw ApiException.bad("This row has no invoice yet (" + it.get("status") + ").");
        long invoiceId = ((Number) it.get("invoice_id")).longValue();
        Map<String, Object> inv = invoices.get(invoiceId);
        if (inv.get("currency") == null || "INR".equals(inv.get("currency"))) throw ApiException.bad("This row is in INR; no FX rate is needed.");
        BigDecimal foreign = decimal(str(inv.get("foreign_amount")));
        if (foreign == null) throw ApiException.bad("No foreign amount on this invoice — enter the INR amounts in Review.");
        BigDecimal foreignTaxable = null;
        String raw = repo.latestExtraction(((Number) it.get("document_id")).longValue());
        if (raw != null) try { foreignTaxable = decimal(ExtractionMapper.v(om.readTree(raw).path("totals").get("taxable_value"))); } catch (Exception ignored) {}
        if (foreignTaxable == null) foreignTaxable = foreign;
        long total = Money.toPaise(foreign.multiply(rate).setScale(2, RoundingMode.HALF_UP));
        long taxable = Money.toPaise(foreignTaxable.multiply(rate).setScale(2, RoundingMode.HALF_UP));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fx_rate", rate.toPlainString()); body.put("total_paise", total); body.put("taxable_paise", taxable);
        List<Map<String, Object>> lines = invoices.lines(invoiceId);
        if (lines.size() == 1) {
            Map<String, Object> ln = new LinkedHashMap<>(lines.get(0)); ln.put("taxable_paise", taxable);
            body.put("lines", List.of(ln));
        }
        invoices.update(invoiceId, body, "user");
        audit.record("user", "gst_pack_item", id, "fx", "fx_rate", inv.get("fx_rate"), rate.toPlainString(), "INR total ₹" + Money.fmt(total));
        return id;
    }

    @Transactional
    public void retry(long id) {
        Map<String, Object> it = repo.item(id);
        if (!"FAILED".equals(it.get("status"))) throw ApiException.bad("Only failed rows can be retried (this row is " + it.get("status") + ").");
        Map<String, Object> u = new LinkedHashMap<>(); u.put("status", "PROCESSING"); u.put("fail_reason", null);
        repo.update(id, u);
        audit.record("user", "gst_pack_item", id, "retry", "status", "FAILED", "PROCESSING", null);
        docs.requeue(((Number) it.get("document_id")).longValue());
    }

    // ---------------------------------------------------------------- helpers
    private void logStep(long item, long doc, String step, String status, long t0) {
        log.info("gstpack.ingest item={} doc={} step={} status={} latencyMs={}", item, doc, step, status, Math.max(0, (System.nanoTime() - t0) / 1_000_000));
    }
    static String str(Object o) { return o == null ? null : o.toString(); }
    static boolean isTrue(Object o) { return o instanceof Number n && n.intValue() == 1; }
    static BigDecimal decimal(String s) {
        if (s == null) return null;
        String t = s.replaceAll("[^0-9.\\-]", "");
        try { return t.isEmpty() ? null : new BigDecimal(t); } catch (Exception e) { return null; }
    }
    private String json(Object o) { try { return om.writeValueAsString(o); } catch (Exception e) { throw new IllegalStateException(e); } }
}
