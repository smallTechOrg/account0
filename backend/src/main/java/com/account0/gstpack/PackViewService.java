package com.account0.gstpack;

import com.account0.company.CompanyService;
import com.account0.extraction.ExtractionMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.*;

/** Month view (C16): lists, totals and the indicative GST summary. Figures come from the linked invoice drafts. */
@Service
public class PackViewService {
    private final PackRepository repo;
    private final CompanyService company;
    private final ObjectMapper om;
    private final CollectionRuns runs;
    private final GapHintService hints;

    public PackViewService(PackRepository repo, CompanyService company, ObjectMapper om, CollectionRuns runs, GapHintService hints) {
        this.repo = repo; this.company = company; this.om = om; this.runs = runs; this.hints = hints;
    }

    static final List<String> MONEY = List.of("taxablePaise", "cgstPaise", "sgstPaise", "igstPaise", "cessPaise", "totalPaise");

    public List<Map<String, Object>> months() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : repo.months()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("period", r.get("period"));
            m.put("in", n(r.get("in_count"))); m.put("out", n(r.get("out_count"))); m.put("needsDirection", n(r.get("needs_direction")));
            m.put("skipped", n(r.get("skipped"))); m.put("processing", n(r.get("processing")));
            out.add(m);
        }
        return out;
    }

    /** One pack row in the API shape (architecture.md › Item). */
    public Map<String, Object> item(long id) {
        List<Map<String, Object>> rows = repo.itemRow(id);
        if (rows.isEmpty()) repo.item(id); // throws 404
        return toItems(rows).get(0);
    }

    public Map<String, Object> month(String period) {
        PackIngestService.checkPeriod(period);
        List<Map<String, Object>> items = toItems(repo.itemsForPeriod(period));
        List<Map<String, Object>> in = new ArrayList<>(), out = new ArrayList<>(), needs = new ArrayList<>(), skipped = new ArrayList<>(), processing = new ArrayList<>(), failed = new ArrayList<>();
        for (Map<String, Object> it : items) {
            String st = (String) it.get("status");
            switch (st) {
                case "SKIPPED" -> skipped.add(it);
                case "PROCESSING" -> processing.add(it);
                case "FAILED" -> failed.add(it);
                default -> {
                    Object d = it.get("direction");
                    if ("IN".equals(d)) in.add(it); else if ("OUT".equals(d)) out.add(it); else needs.add(it);
                }
            }
        }
        Map<String, Object> tIn = totals(in), tOut = totals(out);
        long paid = tax(tIn), collected = tax(tOut);
        long rcmCount = 0, rcmValue = 0;
        for (Map<String, Object> it : in)
            if ("INCLUDED".equals(it.get("status")) && Boolean.TRUE.equals(it.get("rcm"))) {
                rcmCount++;
                if (Boolean.TRUE.equals(it.get("inrKnown"))) rcmValue += l(it.get("totalPaise"));
            }
        long missing = items.stream().filter(it -> "INCLUDED".equals(it.get("status")) && !Boolean.TRUE.equals(it.get("inrKnown"))).count();
        long needsCount = needs.stream().filter(it -> "INCLUDED".equals(it.get("status"))).count();

        Map<String, Object> co = company.get();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("period", period);
        Map<String, Object> c = new LinkedHashMap<>(); c.put("legalName", co.get("legal_name")); c.put("gstin", co.get("gstin"));
        view.put("company", c);
        view.put("profileSet", co.get("gstin") != null || co.get("legal_name") != null);
        view.put("in", in); view.put("out", out); view.put("needsDirection", needs); view.put("skipped", skipped); view.put("processing", processing); view.put("failed", failed);
        view.put("totals", map("in", tIn, "out", tOut));
        view.put("gstSummary", map("paidPaise", paid, "collectedPaise", collected, "differencePaise", collected - paid,
                "rcm", map("count", rcmCount, "inrValuePaise", rcmValue), "missingInr", map("count", missing), "needsDirection", map("count", needsCount)));
        view.put("latestCollection", runs.latest(period));
        GapHintService.Result h = hints.forMonth(period);   // C21 (P16)
        view.put("hints", h.hints().stream().map(GapHintService.Hint::json).toList());
        view.put("hintsDismissed", h.dismissed());
        view.put("stubs", map("collect", false, "share", false, "hints", false));   // P16: everything built
        return view;
    }

    /** Totals over INCLUDED rows with a known INR value. */
    static Map<String, Object> totals(List<Map<String, Object>> rows) {
        Map<String, Object> t = new LinkedHashMap<>();
        long count = 0;
        long[] sums = new long[MONEY.size()];
        for (Map<String, Object> it : rows) {
            if (!"INCLUDED".equals(it.get("status")) || !Boolean.TRUE.equals(it.get("inrKnown"))) continue;
            count++;
            for (int i = 0; i < MONEY.size(); i++) sums[i] += l(it.get(MONEY.get(i)));
        }
        t.put("count", count);
        for (int i = 0; i < MONEY.size(); i++) t.put(MONEY.get(i), sums[i]);
        return t;
    }

    static long tax(Map<String, Object> t) { return l(t.get("cgstPaise")) + l(t.get("sgstPaise")) + l(t.get("igstPaise")) + l(t.get("cessPaise")); }

    List<Map<String, Object>> toItems(List<Map<String, Object>> rows) {
        Map<Long, List<Map<String, Object>>> sources = new HashMap<>();
        List<Long> ids = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        for (Map<String, Object> s : repo.sourcesForItems(ids)) sources.computeIfAbsent(((Number) s.get("item_id")).longValue(), k -> new ArrayList<>()).add(s);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) out.add(toItem(r, sources.getOrDefault(((Number) r.get("id")).longValue(), List.of())));
        return out;
    }

    Map<String, Object> toItem(Map<String, Object> r, List<Map<String, Object>> srcs) {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean hasInvoice = r.get("invoice_id") != null && r.get("invoice_status") != null;
        String direction = (String) r.get("direction");
        String currency = hasInvoice ? Objects.toString(r.get("currency"), "INR") : null;
        boolean inrKnown = hasInvoice && ("INR".equals(currency) || r.get("fx_rate") != null || l(r.get("total_paise")) != 0);
        List<Map<String, Object>> invFlags = hasInvoice ? flags((String) r.get("invoice_flags_json")) : List.of();
        boolean rcm = hasInvoice && "IN".equals(direction) && (l(r.get("reverse_charge")) == 1 || !"INR".equals(currency)
                || invFlags.stream().anyMatch(f -> List.of("FOREIGN_VENDOR", "RCM_PRINTED").contains(f.get("code"))));

        m.put("id", r.get("id"));
        m.put("direction", direction);
        m.put("directionSource", r.get("direction_source"));
        m.put("status", r.get("status"));
        String party = (String) r.get("counterparty_name"), gstin = (String) r.get("counterparty_gstin"), invNo = (String) r.get("invoice_no"),
                invDate = (String) r.get("invoice_date"), docType = (String) r.get("doc_type");
        if (!hasInvoice) {   // skipped / failed rows: show what the document says, from the stored extraction
            JsonNode j = extraction(((Number) r.get("document_id")).longValue());
            if (j != null) {
                party = ExtractionMapper.v(j.path("supplier").get("name"));
                gstin = ExtractionMapper.v(j.path("supplier").get("gstin"));
                invNo = ExtractionMapper.v(j.get("invoice_no"));
                invDate = ExtractionMapper.v(j.get("invoice_date"));
                docType = ExtractionMapper.v(j.get("document_kind"));
            }
        }
        m.put("party", party); m.put("gstin", gstin); m.put("invoiceNo", invNo); m.put("invoiceDate", invDate); m.put("docType", docType);
        m.put("currency", currency);
        m.put("foreignAmount", hasInvoice && !"INR".equals(currency) ? r.get("foreign_amount") : null);
        m.put("fxRate", hasInvoice ? r.get("fx_rate") : null);
        m.put("inrKnown", inrKnown);
        m.put("taxablePaise", inrKnown ? l(r.get("taxable_paise")) : null);
        m.put("cgstPaise", inrKnown ? l(r.get("cgst_paise")) : null);
        m.put("sgstPaise", inrKnown ? l(r.get("sgst_paise")) : null);
        m.put("igstPaise", inrKnown ? l(r.get("igst_paise")) : null);
        m.put("cessPaise", inrKnown ? l(r.get("cess_paise")) : null);
        m.put("totalPaise", inrKnown ? l(r.get("total_paise")) : null);
        m.put("rcm", rcm);
        m.put("periodSource", r.get("period_source"));
        m.put("excludeReason", r.get("exclude_reason"));
        m.put("skipReason", r.get("skip_reason"));
        m.put("invoiceId", hasInvoice ? r.get("invoice_id") : null);
        m.put("invoiceStatus", hasInvoice ? r.get("invoice_status") : null);
        m.put("documentId", r.get("document_id"));
        m.put("filename", r.get("filename"));
        m.put("collectedAt", srcs.isEmpty() ? r.get("created_at") : srcs.get(0).get("collected_at"));
        List<Map<String, Object>> sl = new ArrayList<>();
        for (Map<String, Object> s : srcs) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("kind", s.get("kind")); x.put("mailbox", s.get("mailbox")); x.put("emailLink", s.get("email_link")); x.put("emailDate", s.get("email_date"));
            x.put("subject", s.get("email_subject")); x.put("uploadedBy", s.get("uploaded_by")); x.put("collectedAt", s.get("collected_at"));
            x.put("fetchSource", s.get("fetch_source")); x.put("linkHost", s.get("link_host"));
            sl.add(x);
        }
        m.put("sources", sl);
        List<Map<String, Object>> fl = new ArrayList<>(flags((String) r.get("flags_json")));
        String st = (String) r.get("status");
        if (hasInvoice && !inrKnown && List.of("INCLUDED", "EXCLUDED").contains(st))
            fl.add(flag("fxRate", "WARN", "INR_VALUE_NEEDED", "INR value needed — enter the FX rate (Rule 34) for this " + currency + " invoice."));
        if (rcm) fl.add(flag("rcm", "INFO", "RCM_MARKED", "Reverse charge / import of service — RCM tax is not included in the pack."));
        if (direction == null && List.of("INCLUDED", "EXCLUDED").contains(st))
            fl.add(flag("direction", "WARN", "NEEDS_DIRECTION", "Could not tell whether this is a purchase (In) or a sale (Out) — pick one."));
        if ("FAILED".equals(st)) fl.add(flag("document", "ERROR", "EXTRACTION_FAILED", Objects.toString(r.get("fail_reason"), "Extraction failed") + " — click Retry."));
        if (hasInvoice && "UPLOAD_MONTH".equals(r.get("period_source")))
            fl.add(flag("invoiceDate", "WARN", "NO_INVOICE_DATE", "No invoice date could be read — filed under the month it was uploaded into."));
        m.put("flags", fl);
        return m;
    }

    private JsonNode extraction(long documentId) {
        String raw = repo.latestExtraction(documentId);
        if (raw == null) return null;
        try { return om.readTree(raw); } catch (Exception e) { return null; }
    }

    private List<Map<String, Object>> flags(String json) {
        if (json == null) return List.of();
        try { return om.readValue(json, new TypeReference<List<Map<String, Object>>>() {}); } catch (Exception e) { return List.of(); }
    }

    static Map<String, Object> flag(String field, String severity, String code, String message) {
        return map("field", field, "severity", severity, "code", code, "message", message);
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
    static long l(Object o) { return o instanceof Number n ? n.longValue() : 0; }
    static long n(Object o) { return o instanceof Number x ? x.longValue() : 0; }
}
