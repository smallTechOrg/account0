package com.account0.gstpack;

import com.account0.common.Money;
import com.account0.documents.DocumentService;
import com.account0.gst.GstExportService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** The month ZIP for the CA (C16): In/, Out/, summary.xlsx, drafts/ (when computable), README.txt. Built live. */
@Service
public class PackZipService {
    public static final List<String> COLUMNS = List.of("Date", "Party", "GSTIN", "Invoice no", "Type", "Currency", "Foreign amount", "FX rate",
            "Taxable", "CGST", "SGST", "IGST", "Cess", "Total (INR)", "RCM", "Source", "Mailbox", "Email link", "File in ZIP", "Collected at");

    private final PackViewService view;
    private final PackRepository repo;
    private final DocumentService docs;
    private final GstExportService exports;

    public PackZipService(PackViewService view, PackRepository repo, DocumentService docs, GstExportService exports) {
        this.view = view; this.repo = repo; this.docs = docs; this.exports = exports;
    }

    public record Zip(String filename, byte[] bytes) {}

    @SuppressWarnings("unchecked")
    public Zip build(String period) throws Exception {
        Map<String, Object> v = view.month(period);
        Map<String, Object> company = (Map<String, Object>) v.get("company");
        String fname = "GST-pack_" + companyName((String) company.get("legalName")) + "_" + period + ".zip";
        List<Map<String, Object>> in = included((List<Map<String, Object>>) v.get("in")), out = included((List<Map<String, Object>>) v.get("out"));
        List<String> notes = new ArrayList<>();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bos)) {
            Map<Long, String> fileNames = new HashMap<>();
            for (var e : List.of(Map.entry("In", in), Map.entry("Out", out))) {
                Set<String> used = new HashSet<>();
                for (Map<String, Object> it : e.getValue()) {
                    long docId = ((Number) it.get("documentId")).longValue();
                    Map<String, Object> d = docs.get(docId);
                    byte[] bytes = Files.readAllBytes(docs.file(docId));
                    String mime = (String) d.get("mime");
                    String ext = ".pdf";
                    if (!"application/pdf".equals(mime)) {
                        byte[] pdf = imageToPdf(bytes);
                        if (pdf != null) bytes = pdf;
                        else { ext = "." + mime.substring(6); notes.add("Row " + it.get("id") + " (" + d.get("filename") + "): image could not be converted to PDF; included as " + ext.substring(1) + "."); }
                    }
                    String name = unique(fileBase(it), ext, used);
                    fileNames.put(((Number) it.get("id")).longValue(), e.getKey() + "/" + name);
                    zip.putNextEntry(new ZipEntry(e.getKey() + "/" + name));
                    zip.write(bytes);
                    zip.closeEntry();
                }
            }
            zip.putNextEntry(new ZipEntry("summary.xlsx"));
            zip.write(summaryXlsx(v, in, out, fileNames));
            zip.closeEntry();

            int confirmed = repo.confirmedInvoices(period);
            if (confirmed == 0) notes.add("NOT COMPUTED: GSTR-1 JSON and GST workbook drafts — no invoice of " + period + " is CONFIRMED in Review yet.");
            else {
                try {
                    byte[] j = exports.gstr1Json(period);
                    zip.putNextEntry(new ZipEntry("drafts/GSTR-1_" + period + "_DRAFT.json")); zip.write(j); zip.closeEntry();
                } catch (Exception ex) { notes.add("NOT COMPUTED: GSTR-1 JSON draft — " + reason(ex)); }
                try {
                    byte[] x = exports.excel(period);
                    zip.putNextEntry(new ZipEntry("drafts/GST-workbook_" + period + "_DRAFT.xlsx")); zip.write(x); zip.closeEntry();
                } catch (Exception ex) { notes.add("NOT COMPUTED: GST workbook draft — " + reason(ex)); }
            }
            zip.putNextEntry(new ZipEntry("README.txt"));
            zip.write(readme(v, in, out, confirmed, notes).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return new Zip(fname, bos.toByteArray());
    }

    static List<Map<String, Object>> included(List<Map<String, Object>> rows) {
        return rows.stream().filter(r -> "INCLUDED".equals(r.get("status")) && r.get("direction") != null).toList();
    }

    static String reason(Exception ex) {
        if (ex instanceof org.springframework.web.server.ResponseStatusException r && r.getReason() != null) return r.getReason();
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    // ---------------------------------------------------------------- names
    static String companyName(String legal) {
        String s = party(legal);
        return s.isEmpty() ? "company" : s;
    }

    /** ASCII letters, digits and '-' (spaces → '-'), ≤ 40 chars. */
    static String party(String s) {
        if (s == null) return "";
        String t = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .trim().replaceAll("\\s+", "-").replaceAll("[^A-Za-z0-9-]", "").replaceAll("-{2,}", "-").replaceAll("^-|-$", "");
        if (t.length() > 40) t = t.substring(0, 40).replaceAll("-$", "");
        return t;
    }

    static String invoiceNo(String s) {
        if (s == null) return "";
        return s.trim().replace('/', '-').replace('\\', '-').replaceAll("[^A-Za-z0-9._-]", "");
    }

    static String fileBase(Map<String, Object> it) {
        String d = (String) it.get("invoiceDate");
        String date = d != null && d.matches("\\d{4}-\\d{2}-\\d{2}") ? d : "undated";
        String p = party((String) it.get("party")); if (p.isEmpty()) p = "unknown";
        String n = invoiceNo((String) it.get("invoiceNo")); if (n.isEmpty()) n = "no-number";
        return date + "_" + p + "_" + n;
    }

    static String unique(String base, String ext, Set<String> used) {
        String name = base + ext;
        for (int i = 2; !used.add(name.toLowerCase(Locale.ROOT)); i++) name = base + "_" + i + ext;
        return name;
    }

    /** One-page PDF holding the image (fit to A4, aspect kept). null when the image cannot be decoded. */
    static byte[] imageToPdf(byte[] img) {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDImageXObject x;
            try { x = PDImageXObject.createFromByteArray(doc, img, "image"); }
            catch (Exception e) {
                BufferedImage bi = ImageIO.read(new ByteArrayInputStream(img));
                if (bi == null) return null;
                x = LosslessFactory.createFromImage(doc, bi);
            }
            PDRectangle a4 = PDRectangle.A4;
            boolean landscape = x.getWidth() > x.getHeight();
            PDRectangle box = landscape ? new PDRectangle(a4.getHeight(), a4.getWidth()) : a4;
            PDPage page = new PDPage(box);
            doc.addPage(page);
            float margin = 18, maxW = box.getWidth() - 2 * margin, maxH = box.getHeight() - 2 * margin;
            float scale = Math.min(maxW / x.getWidth(), maxH / x.getHeight());
            float w = x.getWidth() * scale, h = x.getHeight() * scale;
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(x, (box.getWidth() - w) / 2, (box.getHeight() - h) / 2, w, h);
            }
            doc.save(out);
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- summary.xlsx
    @SuppressWarnings("unchecked")
    byte[] summaryXlsx(Map<String, Object> v, List<Map<String, Object>> in, List<Map<String, Object>> out, Map<Long, String> files) throws Exception {
        Map<String, Object> totals = (Map<String, Object>) v.get("totals");
        Map<String, Object> g = (Map<String, Object>) v.get("gstSummary");
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            CellStyle bold = wb.createCellStyle(); Font f = wb.createFont(); f.setBold(true); bold.setFont(f);
            CellStyle money = wb.createCellStyle(); money.setDataFormat(wb.createDataFormat().getFormat("#,##0.00"));
            CellStyle moneyBold = wb.createCellStyle(); moneyBold.cloneStyleFrom(money); moneyBold.setFont(f);
            for (var e : List.of(Map.entry("In", in), Map.entry("Out", out))) {
                Sheet s = wb.createSheet(e.getKey());
                Row h = s.createRow(0);
                for (int i = 0; i < COLUMNS.size(); i++) { Cell c = h.createCell(i); c.setCellValue(COLUMNS.get(i)); c.setCellStyle(bold); }
                int rn = 1;
                for (Map<String, Object> it : e.getValue()) {
                    Row r = s.createRow(rn++);
                    List<Map<String, Object>> srcs = (List<Map<String, Object>>) it.get("sources");
                    Map<String, Object> gmail = srcs.stream().filter(x -> "GMAIL".equals(x.get("kind"))).findFirst().orElse(null);
                    text(r, 0, it.get("invoiceDate")); text(r, 1, it.get("party")); text(r, 2, it.get("gstin")); text(r, 3, it.get("invoiceNo"));
                    text(r, 4, it.get("docType")); text(r, 5, it.get("currency")); decimal(r, 6, it.get("foreignAmount")); decimal(r, 7, it.get("fxRate"));
                    String[] keys = {"taxablePaise", "cgstPaise", "sgstPaise", "igstPaise", "cessPaise", "totalPaise"};
                    for (int i = 0; i < keys.length; i++) if (it.get(keys[i]) != null) { Cell c = r.createCell(8 + i); c.setCellValue(rupees(it.get(keys[i]))); c.setCellStyle(money); }
                    text(r, 14, Boolean.TRUE.equals(it.get("rcm")) ? "Yes" : "");
                    text(r, 15, sourceLabel(srcs));
                    text(r, 16, gmail == null ? null : gmail.get("mailbox"));
                    text(r, 17, gmail == null ? null : gmail.get("emailLink"));
                    text(r, 18, files.get(((Number) it.get("id")).longValue()));
                    text(r, 19, it.get("collectedAt"));
                }
                Map<String, Object> t = (Map<String, Object>) totals.get(e.getKey().toLowerCase(Locale.ROOT));
                Row tr = s.createRow(rn);
                Cell tc = tr.createCell(0); tc.setCellValue("Total"); tc.setCellStyle(bold);
                String[] keys = {"taxablePaise", "cgstPaise", "sgstPaise", "igstPaise", "cessPaise", "totalPaise"};
                for (int i = 0; i < keys.length; i++) { Cell c = tr.createCell(8 + i); c.setCellValue(rupees(t.get(keys[i]))); c.setCellStyle(moneyBold); }
                for (int i = 0; i < COLUMNS.size(); i++) s.setColumnWidth(i, i == 1 ? 9000 : i == 17 || i == 18 ? 12000 : 4200);
            }
            Sheet s = wb.createSheet("Summary");
            int rn = 0;
            Map<String, Object> ti = (Map<String, Object>) totals.get("in"), to = (Map<String, Object>) totals.get("out");
            rn = label(s, rn, bold, null, "GST month pack " + v.get("period") + " — DRAFT for your CA", null);
            rn = label(s, rn, null, null, "Company", Objects.toString(((Map<String, Object>) v.get("company")).get("legalName"), "") + " " + Objects.toString(((Map<String, Object>) v.get("company")).get("gstin"), ""));
            rn++;
            for (var e : List.of(Map.entry("In (purchases)", ti), Map.entry("Out (sales)", to))) {
                rn = label(s, rn, bold, null, e.getKey(), null);
                rn = label(s, rn, null, null, "Rows with INR value", ((Number) e.getValue().get("count")).longValue());
                rn = label(s, rn, null, money, "Taxable", rupees(e.getValue().get("taxablePaise")));
                rn = label(s, rn, null, money, "CGST", rupees(e.getValue().get("cgstPaise")));
                rn = label(s, rn, null, money, "SGST", rupees(e.getValue().get("sgstPaise")));
                rn = label(s, rn, null, money, "IGST", rupees(e.getValue().get("igstPaise")));
                rn = label(s, rn, null, money, "Cess", rupees(e.getValue().get("cessPaise")));
                rn = label(s, rn, null, money, "Total (INR)", rupees(e.getValue().get("totalPaise")));
                rn++;
            }
            Map<String, Object> rcm = (Map<String, Object>) g.get("rcm");
            rn = label(s, rn, null, money, "GST paid (In: CGST+SGST+IGST+cess printed)", rupees(g.get("paidPaise")));
            rn = label(s, rn, null, money, "GST collected (Out: CGST+SGST+IGST+cess printed)", rupees(g.get("collectedPaise")));
            rn = label(s, rn, null, money, "Difference (collected − paid) — indicative — not your GSTR-3B", rupees(g.get("differencePaise")));
            rn = label(s, rn, null, null, "RCM-marked rows (RCM tax not included)", ((Number) rcm.get("count")).longValue());
            rn = label(s, rn, null, money, "RCM-marked rows INR value", rupees(rcm.get("inrValuePaise")));
            rn = label(s, rn, null, null, "Rows missing an INR value", ((Number) ((Map<String, Object>) g.get("missingInr")).get("count")).longValue());
            label(s, rn, null, null, "Rows needing a direction (not in this pack)", ((Number) ((Map<String, Object>) g.get("needsDirection")).get("count")).longValue());
            s.setColumnWidth(0, 18000); s.setColumnWidth(1, 6000);
            wb.write(bos);
            return bos.toByteArray();
        }
    }

    static String sourceLabel(List<Map<String, Object>> srcs) {
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> x : srcs)
            parts.add("GMAIL".equals(x.get("kind")) ? "Gmail" + (x.get("mailbox") == null ? "" : " " + x.get("mailbox")) : "Manual upload (" + Objects.toString(x.get("uploadedBy"), "you") + ")");
        return String.join("; ", new LinkedHashSet<>(parts));
    }

    private static int label(Sheet s, int rn, CellStyle labelStyle, CellStyle valueStyle, String label, Object value) {
        Row r = s.createRow(rn);
        Cell a = r.createCell(0); a.setCellValue(label); if (labelStyle != null) a.setCellStyle(labelStyle);
        if (value != null) {
            Cell b = r.createCell(1);
            if (value instanceof Number n) b.setCellValue(n.doubleValue()); else b.setCellValue(value.toString());
            if (valueStyle != null) b.setCellStyle(valueStyle);
        }
        return rn + 1;
    }

    private static void text(Row r, int i, Object v) { if (v != null) r.createCell(i).setCellValue(v.toString()); }
    private static void decimal(Row r, int i, Object v) {
        if (v == null) return;
        try { r.createCell(i).setCellValue(new BigDecimal(v.toString().replace(",", "").trim()).doubleValue()); }
        catch (Exception e) { r.createCell(i).setCellValue(v.toString()); }
    }
    static double rupees(Object paise) { return Money.toRupees(paise instanceof Number n ? n.longValue() : 0).doubleValue(); }

    // ---------------------------------------------------------------- README
    @SuppressWarnings("unchecked")
    static String readme(Map<String, Object> v, List<Map<String, Object>> in, List<Map<String, Object>> out, int confirmed, List<String> notes) {
        StringBuilder b = new StringBuilder();
        String period = (String) v.get("period");
        Map<String, Object> co = (Map<String, Object>) v.get("company");
        b.append("GST month pack ").append(period).append(" — ").append(Objects.toString(co.get("legalName"), "(company profile not set)"))
                .append(co.get("gstin") == null ? "" : " (GSTIN " + co.get("gstin") + ")").append("\n");
        b.append("Generated by Account0 at ").append(Instant.now()).append(". This is a DRAFT working pack for your CA.\n\n");
        b.append("Contents\n");
        b.append("  In/            ").append(in.size()).append(" purchase invoice(s) (original files, renamed Date_Party_InvoiceNo)\n");
        b.append("  Out/           ").append(out.size()).append(" sales invoice(s)\n");
        b.append("  summary.xlsx   tabs In, Out, Summary (totals and an indicative GST summary — not your GSTR-3B)\n");
        b.append("  drafts/        Account0's GSTR-1 JSON and GST workbook for the month, built from CONFIRMED invoices only\n\n");
        List<Map<String, Object>> all = new ArrayList<>(in); all.addAll(out);
        long notConfirmed = all.stream().filter(r -> !"CONFIRMED".equals(r.get("invoiceStatus"))).count();
        b.append("Review status\n");
        b.append("  ").append(notConfirmed).append(" of ").append(all.size()).append(" pack row(s) are not yet confirmed in Review, so they are NOT in the drafts.\n");
        b.append("  ").append(confirmed).append(" invoice(s) of ").append(period).append(" are CONFIRMED.\n");
        long missing = all.stream().filter(r -> !Boolean.TRUE.equals(r.get("inrKnown"))).count();
        if (missing > 0) b.append("  ").append(missing).append(" row(s) have no INR value yet (foreign currency without an FX rate); they are in the folders but not in the INR totals.\n");
        b.append("\nRows left out of this ZIP\n");
        int left = 0;
        for (Map<String, Object> r : (List<Map<String, Object>>) v.get("needsDirection")) {
            left++; b.append("  - Needs direction (In or Out not decided): ").append(describe(r)).append("\n");
        }
        for (String list : List.of("in", "out")) for (Map<String, Object> r : (List<Map<String, Object>>) v.get(list))
            if ("EXCLUDED".equals(r.get("status"))) {
                left++; b.append("  - Excluded: ").append(describe(r)).append(" — reason: ").append(Objects.toString(r.get("excludeReason"), "(none given)")).append("\n");
            }
        for (Map<String, Object> r : (List<Map<String, Object>>) v.get("skipped")) {
            left++; b.append("  - Skipped (not an invoice): ").append(describe(r)).append(" — ").append(Objects.toString(r.get("skipReason"), "")).append("\n");
        }
        for (Map<String, Object> r : (List<Map<String, Object>>) v.get("failed")) {
            left++; b.append("  - Could not be read: ").append(describe(r)).append("\n");
        }
        for (Map<String, Object> r : (List<Map<String, Object>>) v.get("processing")) {
            left++; b.append("  - Still processing: ").append(describe(r)).append("\n");
        }
        if (left == 0) b.append("  (none)\n");
        if (!notes.isEmpty()) {
            b.append("\nNotes\n");
            for (String n : notes) b.append("  ").append(n).append("\n");
        }
        b.append("\nThe files in drafts/ are DRAFTS prepared by software from confirmed invoices. They are not filed returns;\n");
        b.append("the GST summary is a plain sum of tax printed on the invoices (no ITC eligibility, RCM or time-of-supply rules).\n");
        return b.toString();
    }

    static String describe(Map<String, Object> r) {
        return "row " + r.get("id") + " " + Objects.toString(r.get("filename"), "") +
                (r.get("party") == null ? "" : ", " + r.get("party")) + (r.get("invoiceNo") == null ? "" : " #" + r.get("invoiceNo"));
    }
}
