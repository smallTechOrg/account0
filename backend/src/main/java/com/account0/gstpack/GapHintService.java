package com.account0.gstpack;

import com.account0.common.ApiException;
import com.account0.common.AppClock;
import com.account0.common.Tenant;
import com.account0.common.Timestamps;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * C21 gap hints for a month (architecture.md › Hint). A month view costs five queries: pack rows of this month and the
 * previous three, body-rendered sources of this month, DONE collection runs, expected documents, dismissals.
 */
@Service
public class GapHintService {
    public static final String EXPECTED_DOC = "EXPECTED_DOC", RECURRING_VENDOR = "RECURRING_VENDOR", SERIES_GAP = "SERIES_GAP", BODY_ONLY = "BODY_ONLY";
    static final Pattern KEY = Pattern.compile("[a-z0-9:._-]{1,500}");
    static final Pattern TRAILING_NUMBER = Pattern.compile("^(.*?)(\\d{1,18})$");
    static final Duration BODY_AGE = Duration.ofDays(25);

    public record Hint(String key, String kind, String text, String party, Long itemId) {
        public Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", key); m.put("kind", kind); m.put("text", text); m.put("party", party); m.put("itemId", itemId);
            return m;
        }
    }

    /** Hints to show (dismissed removed) + how many dismissed hints would otherwise show. */
    public record Result(List<Hint> hints, int dismissed) {}

    private final JdbcTemplate jdbc;
    private final ExpectedDocs expected;
    private final AppClock clock;

    public GapHintService(JdbcTemplate jdbc, ExpectedDocs expected, AppClock clock) { this.jdbc = jdbc; this.expected = expected; this.clock = clock; }

    /** A pack row reduced to what the rules need. */
    record Row(long id, String period, String direction, String status, String party, String gstin, String invoiceNo, String docType) {
        boolean present() { return "INCLUDED".equals(status) || "EXCLUDED".equals(status); }
        boolean invoice() { return docType != null && "INVOICE".equalsIgnoreCase(docType.trim()); }
        String counterpartyKey() { return GapHintService.counterpartyKey(party, gstin); }
    }

    public Result forMonth(String period) {
        PackIngestService.checkPeriod(period);
        YearMonth month = YearMonth.parse(period);
        List<String> periods = List.of(month.minusMonths(3).toString(), month.minusMonths(2).toString(), month.minusMonths(1).toString(), period);
        List<Row> rows = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT p.id, p.period, p.direction, p.status, i.counterparty_name, i.counterparty_gstin, i.invoice_no, i.doc_type
                FROM gst_pack_item p LEFT JOIN invoice i ON i.id=p.invoice_id AND i.tenant_id=p.tenant_id
                WHERE p.tenant_id=? AND p.period IN (?,?,?,?) ORDER BY p.period, COALESCE(i.invoice_date, ''), p.id""",
                Tenant.current(), periods.get(0), periods.get(1), periods.get(2), periods.get(3))) {
            rows.add(new Row(((Number) r.get("id")).longValue(), (String) r.get("period"), (String) r.get("direction"), (String) r.get("status"),
                    (String) r.get("counterparty_name"), (String) r.get("counterparty_gstin"), (String) r.get("invoice_no"), (String) r.get("doc_type")));
        }
        List<Row> thisMonth = rows.stream().filter(r -> r.period().equals(period)).toList();

        List<Hint> all = new ArrayList<>();
        // (c) expected documents
        List<ExpectedDocs.Entry> missingDocs = new ArrayList<>();
        if (month.isBefore(clock.currentMonth()) && !thisMonth.isEmpty()) {
            List<String> presentInvoiceParties = thisMonth.stream().filter(r -> "IN".equals(r.direction()) && r.present() && r.invoice() && r.party() != null)
                    .map(r -> normName(r.party())).toList();
            for (ExpectedDocs.Entry e : expected.active()) {
                if (presentInvoiceParties.stream().noneMatch(p -> matches(p, e.matchNames()))) missingDocs.add(e);
            }
            missingDocs.sort(Comparator.comparing(ExpectedDocs.Entry::label, String.CASE_INSENSITIVE_ORDER).thenComparing(ExpectedDocs.Entry::key));
            for (ExpectedDocs.Entry e : missingDocs) all.add(new Hint(key("expected:" + e.key()), EXPECTED_DOC, e.textFor(month), null, null));
        }
        // (a) recurring vendors
        all.addAll(recurring(month, rows, missingDocs));
        // (b) series gaps
        List<String> outThis = new ArrayList<>(), outLast = new ArrayList<>();
        String last = month.minusMonths(1).toString();
        for (Row r : rows) {
            if (!"OUT".equals(r.direction()) || !r.present() || !r.invoice() || r.invoiceNo() == null) continue;
            if (r.period().equals(period)) outThis.add(r.invoiceNo()); else if (r.period().equals(last)) outLast.add(r.invoiceNo());
        }
        all.addAll(seriesGaps(outThis, outLast));
        // (d) body-only receipts
        all.addAll(bodyOnly(period));

        Set<String> dismissed = new HashSet<>(jdbc.queryForList("SELECT hint_key FROM gst_pack_hint_dismissal WHERE tenant_id=? AND period=?",
                String.class, Tenant.current(), period));
        List<Hint> shown = new ArrayList<>();
        int hidden = 0;
        Set<String> seen = new HashSet<>();
        for (Hint h : all) {
            if (!seen.add(h.key())) continue;
            if (dismissed.contains(h.key())) hidden++; else shown.add(h);
        }
        return new Result(shown, hidden);
    }

    public void dismiss(String period, String hintKey, String by) {
        PackIngestService.checkPeriod(period);
        if (hintKey == null || !KEY.matcher(hintKey).matches()) throw ApiException.bad("hint key must use only a-z 0-9 : . _ -");
        jdbc.update("INSERT INTO gst_pack_hint_dismissal(tenant_id, period, hint_key, dismissed_by, at) VALUES (?,?,?,?,?) ON CONFLICT (tenant_id, period, hint_key) DO NOTHING",
                Tenant.current(), period, hintKey, by, Timestamps.format(clock.now()));
    }

    // ------------------------------------------------------------------ (a) recurring vendors

    private List<Hint> recurring(YearMonth month, List<Row> rows, List<ExpectedDocs.Entry> missingDocs) {
        String period = month.toString();
        Set<String> presentKeys = new HashSet<>(), presentNames = new HashSet<>();
        for (Row r : rows) {
            if (!r.period().equals(period) || !"IN".equals(r.direction()) || !r.present()) continue;
            String k = r.counterpartyKey();
            if (k != null) presentKeys.add(k);
            if (r.party() != null) presentNames.add(normName(r.party()));
        }
        // counterparty key -> months seen (previous 3, INCLUDED In rows) and its latest row's party name
        Map<String, TreeSet<YearMonth>> seen = new HashMap<>();
        Map<String, String> latestName = new HashMap<>();
        for (Row r : rows) {   // ordered by period, invoice date, id: the last one wins as "most recent"
            if (r.period().equals(period) || !"IN".equals(r.direction()) || !"INCLUDED".equals(r.status())) continue;
            String k = r.counterpartyKey();
            if (k == null) continue;
            seen.computeIfAbsent(k, x -> new TreeSet<>()).add(YearMonth.parse(r.period()));
            if (r.party() != null && !r.party().isBlank()) latestName.put(k, r.party().trim());
        }
        List<Hint> out = new ArrayList<>();
        for (var e : seen.entrySet()) {
            if (e.getValue().size() < 2 || presentKeys.contains(e.getKey())) continue;
            String party = latestName.getOrDefault(e.getKey(), e.getKey());
            String norm = normName(party);
            if (presentNames.contains(norm)) continue;
            if (missingDocs.stream().anyMatch(d -> matches(norm, d.matchNames()))) continue;   // the EXPECTED_DOC hint covers it
            List<String> names = e.getValue().stream().map(m -> m.getMonth().getDisplayName(TextStyle.SHORT, Locale.ENGLISH)).toList();
            out.add(new Hint(key("vendor:" + e.getKey()), RECURRING_VENDOR,
                    "No invoice from " + party + " this month (seen " + String.join(", ", names) + ")", party, null));
        }
        out.sort(Comparator.comparing(Hint::party, String.CASE_INSENSITIVE_ORDER).thenComparing(Hint::key));
        return out;
    }

    // ------------------------------------------------------------------ (b) series gaps

    private record Num(long value, String digits) {}

    /**
     * Missing invoice numbers per prefix: inside this month's lowest..highest, and between last month's highest and this
     * month's lowest. One hint per contiguous run, numbers zero-padded to the lower neighbour's width.
     */
    static List<Hint> seriesGaps(Collection<String> thisMonth, Collection<String> lastMonth) {
        Map<String, TreeMap<Long, String>> cur = bySeries(thisMonth), prev = bySeries(lastMonth);
        List<Hint> out = new ArrayList<>();
        for (String prefix : new TreeSet<>(cur.keySet())) {
            TreeMap<Long, String> nums = new TreeMap<>(cur.get(prefix));
            TreeMap<Long, String> p = prev.get(prefix);
            if (p != null && !p.isEmpty() && p.lastKey() < nums.firstKey()) nums.put(p.lastKey(), p.lastEntry().getValue());
            Map.Entry<Long, String> before = null;
            for (Map.Entry<Long, String> e : nums.entrySet()) {
                if (before != null && e.getKey() - before.getKey() > 1) {
                    long first = before.getKey() + 1, lastMissing = e.getKey() - 1;
                    int width = before.getValue().length();
                    String a = prefix + pad(first, width), b = prefix + pad(lastMissing, width);
                    String text = (first == lastMissing ? a : a + " to " + b) + " missing between " + prefix + before.getValue() + " and " + prefix + e.getValue();
                    out.add(new Hint(key("series:" + prefix + ":" + pad(first, width) + "-" + pad(lastMissing, width)), SERIES_GAP, text, null, null));
                }
                before = e;
            }
        }
        return out;   // already ordered by prefix, then first missing number
    }

    private static Map<String, TreeMap<Long, String>> bySeries(Collection<String> invoiceNos) {
        Map<String, TreeMap<Long, String>> m = new HashMap<>();
        for (String no : invoiceNos) {
            if (no == null) continue;
            Matcher x = TRAILING_NUMBER.matcher(no.trim());
            if (!x.matches()) continue;
            m.computeIfAbsent(x.group(1), k -> new TreeMap<>()).putIfAbsent(Long.parseLong(x.group(2)), x.group(2));
        }
        return m;
    }

    private static String pad(long n, int width) {
        String s = Long.toString(n);
        return s.length() >= width ? s : "0".repeat(width - s.length()) + s;
    }

    // ------------------------------------------------------------------ (d) body-only receipts

    private List<Hint> bodyOnly(String period) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT p.id, i.counterparty_name, i.invoice_no, s.email_date, s.collected_at
                FROM gst_pack_item p
                JOIN gst_pack_source s ON s.item_id=p.id AND s.tenant_id=p.tenant_id AND s.document_id=p.document_id
                LEFT JOIN invoice i ON i.id=p.invoice_id AND i.tenant_id=p.tenant_id
                WHERE p.tenant_id=? AND p.period=? AND p.direction='IN' AND p.status='INCLUDED' AND s.kind='GMAIL'
                  AND (s.fetch_source='body_render' OR (s.fetch_source IS NULL AND s.attachment_id='body'))
                ORDER BY p.id, s.id""", Tenant.current(), period);
        if (rows.isEmpty()) return List.of();
        Instant lastDoneRun = null;
        for (String s : jdbc.queryForList("SELECT started_at FROM gst_collection_run WHERE tenant_id=? AND status='DONE'", String.class, Tenant.current())) {
            Instant t = instant(s);
            if (t != null && (lastDoneRun == null || t.isAfter(lastDoneRun))) lastDoneRun = t;
        }
        List<Hint> out = new ArrayList<>();
        Set<Long> done = new HashSet<>();
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            if (done.contains(id)) continue;
            Instant collected = instant((String) r.get("collected_at")), emailed = instant((String) r.get("email_date"));
            if (collected == null) continue;
            boolean old = emailed != null && Duration.between(emailed, collected).compareTo(BODY_AGE) > 0;
            boolean retried = lastDoneRun != null && lastDoneRun.isAfter(collected);
            if (!old && !retried) continue;
            done.add(id);
            String party = (String) r.get("counterparty_name"), no = (String) r.get("invoice_no");
            String who = String.join(" ", java.util.stream.Stream.of(party, no).filter(x -> x != null && !x.isBlank()).map(String::trim).toList());
            if (who.isEmpty()) who = "Pack row " + id;
            out.add(new Hint(key("body:" + id), BODY_ONLY, who + ": collected from the email body only — the vendor's receipt link has expired;"
                    + " download the PDF from the vendor's billing page if your CA needs it.", party, id));
        }
        return out;
    }

    /** ISO instant / offset date-time / RFC 1123 / local date-time or date (in the app zone); null when unparseable. */
    Instant instant(String s) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        try { return Instant.parse(t); } catch (Exception ignored) { }
        try { return OffsetDateTime.parse(t).toInstant(); } catch (Exception ignored) { }
        try { return ZonedDateTime.parse(t, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant(); } catch (Exception ignored) { }
        try { return LocalDateTime.parse(t.replace(' ', 'T')).atZone(clock.zone()).toInstant(); } catch (Exception ignored) { }
        try { return LocalDate.parse(t).atStartOfDay(clock.zone()).toInstant(); } catch (Exception ignored) { }
        return null;
    }

    // ------------------------------------------------------------------ helpers

    /** Upper-case GSTIN when present, else the name lower-cased with non-alphanumeric runs collapsed to '-'; null when neither. */
    static String counterpartyKey(String party, String gstin) {
        if (gstin != null && !gstin.isBlank()) return gstin.trim().toUpperCase(Locale.ROOT);
        if (party == null || party.isBlank()) return null;
        return party.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
    }

    /** Lower-case, non-alphanumerics → space, spaces collapsed, trimmed. */
    static String normName(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    static boolean matches(String normalisedParty, List<String> matchNames) {
        for (String n : matchNames) {
            String m = normName(n);
            if (!m.isEmpty() && normalisedParty.contains(m)) return true;
        }
        return false;
    }

    /** Hint key: lower-case, anything outside [a-z0-9:._-] → '-'. */
    static String key(String raw) {
        return raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9:._-]", "-");
    }
}
