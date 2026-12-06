package com.account0.fixtures;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;

/**
 * Generates the P12 GST month pack gate fixtures (fixtures/gst-pack/*.pdf|png + expected.json).
 * Fictional tenant "Acme Analytics Pvt Ltd" (Karnataka, state 29); every party is fictional and every GSTIN is
 * synthetic with a valid check digit. All amounts are computed here in paise and printed from the same numbers, so
 * expected.json is the single source of truth for the gate.
 * Run: cd backend && ./gradlew generateGstPackFixtures
 */
public class GstPackFixtures {
    static final String OUR_NAME = "Acme Analytics Pvt Ltd";
    static final String OUR_GSTIN = withCheck("29AAJCA4821K1Z");
    static final String[] OUR_ADDR = {"4th Floor, 18 Residency Road", "Bengaluru, Karnataka 560025"};
    static final String KAVERI_GSTIN = withCheck("29AABCK7316M1Z");
    static final String BRIGHTLINE_GSTIN = withCheck("27AAECB2290Q1Z");
    static final String LAKSHMI_GSTIN = withCheck("29ACXPL5521D1Z");
    static final String TARANG_GSTIN = withCheck("33AADCT6604R1Z");
    static final String PIXELFORGE_GSTIN = withCheck("29AAPFP3315N1Z");
    static final String DECCAN_GSTIN = withCheck("29AADCD8812H1Z");

    private static final String CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    /** Same mod-36 check character as com.account0.company.Gstin (kept local so the generator compiles standalone). */
    static String withCheck(String first14) {
        int sum = 0;
        for (int i = 0; i < 14; i++) {
            int v = CHARS.indexOf(first14.charAt(i)) * ((i % 2 == 0) ? 1 : 2);
            sum += v / 36 + v % 36;
        }
        return first14 + CHARS.charAt((36 - sum % 36) % 36);
    }

    // ---------------------------------------------------------------- money
    /** Indian grouping of paise: 12345678 -> "1,23,456.78". */
    static String inr(long paise) {
        String r = Long.toString(Math.abs(paise) / 100);
        String p = String.format("%02d", Math.abs(paise) % 100);
        if (r.length() > 3) {
            String last3 = r.substring(r.length() - 3), rest = r.substring(0, r.length() - 3);
            StringBuilder sb = new StringBuilder();
            int lead = rest.length() % 2;
            if (lead == 1) sb.append(rest, 0, 1);
            for (int i = lead; i < rest.length(); i += 2) { if (sb.length() > 0) sb.append(','); sb.append(rest, i, i + 2); }
            r = sb + "," + last3;
        }
        return (paise < 0 ? "-" : "") + r + "." + p;
    }
    /** Western grouping of cents for USD: 651240 -> "6,512.40". */
    static String usd(long cents) {
        return String.format(Locale.US, "%,d.%02d", cents / 100, cents % 100);
    }
    static long pct(long paise, String ratePct) {
        return new BigDecimal(paise).multiply(new BigDecimal(ratePct)).divide(new BigDecimal(100), 0, RoundingMode.HALF_UP).longValueExact();
    }

    record Line(String desc, String code, String qty, long unit, String gstPct) {
        long amount() { return new BigDecimal(qty).multiply(new BigDecimal(unit)).setScale(0, RoundingMode.HALF_UP).longValueExact(); }
    }

    /** Tax figures of an INR invoice. intra = CGST+SGST at half rate; else IGST. */
    static final class Figures {
        long taxable, cgst, sgst, igst, cess, total;
        Figures(List<Line> lines, boolean intra) {
            for (Line l : lines) {
                long a = l.amount(); taxable += a;
                if (intra) { String half = new BigDecimal(l.gstPct).divide(new BigDecimal(2)).toPlainString(); cgst += pct(a, half); sgst += pct(a, half); }
                else igst += pct(a, l.gstPct);
            }
            total = taxable + cgst + sgst + igst + cess;
        }
        Figures(long taxable, long total) { this.taxable = taxable; this.total = total; }
    }

    // ---------------------------------------------------------------- ZIP naming (spec: architecture.md › ZIP)
    static String zipParty(String party) {
        String s = party.replace(' ', '-').replaceAll("[^A-Za-z0-9-]", "");
        return s.length() > 40 ? s.substring(0, 40) : s;
    }
    static String zipInvoiceNo(String no) {
        return no.replace('/', '-').replace('\\', '-').replaceAll("[^A-Za-z0-9._-]", "");
    }
    static String zipName(LocalDate date, String party, String invoiceNo) {
        return date + "_" + zipParty(party) + "_" + zipInvoiceNo(invoiceNo) + ".pdf";
    }

    // ---------------------------------------------------------------- main
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args.length > 0 ? args[0] : "../fixtures/gst-pack");
        Files.createDirectories(dir);
        List<Map<String, Object>> fx = new ArrayList<>();

        // (1) In, intra-state Karnataka vendor, CGST+SGST
        List<Line> l1 = List.of(
                new Line("Ergonomic mesh chair, model KX-220", "9401", "6", 844950, "18"),
                new Line("Chair assembly and installation at site", "998729", "1", 325000, "18"));
        Figures f1 = new Figures(l1, true);
        taxInvoice(dir.resolve("01-in-kaveri-office-interiors.pdf"), new Inv("Kaveri Office Interiors Pvt Ltd",
                new String[]{"No. 27, 2nd Cross, Wilson Garden", "Bengaluru, Karnataka 560027"}, KAVERI_GSTIN,
                OUR_NAME, OUR_ADDR, OUR_GSTIN, "KOI/26-27/0412", "04-Nov-2026", "29-Karnataka", l1, f1, true), Style.PLAIN);
        fx.add(row(1, "01-in-kaveri-office-interiors.pdf", "Kaveri Office Interiors Pvt Ltd", KAVERI_GSTIN, "KOI/26-27/0412",
                LocalDate.of(2026, 11, 4), "IN", "INVOICE", f1, "INR", null, false));

        // (2) In, inter-state IGST vendor (Maharashtra)  and (3) its re-sent copy
        List<Line> l2 = List.of(
                new Line("Managed Kubernetes cluster (3 nodes) - Nov 2026", "998315", "1", 3840000, "18"),
                new Line("Object storage, GB-month", "998315", "2560", 235, "18"),
                new Line("Internet egress bandwidth, GB", "998315", "1200", 415, "18"));
        Figures f2 = new Figures(l2, false);
        Inv inv2 = new Inv("Brightline Cloud Services Pvt Ltd",
                new String[]{"Office 604, Baner Business Bay, Baner Road", "Pune, Maharashtra 411045"}, BRIGHTLINE_GSTIN,
                OUR_NAME, OUR_ADDR, OUR_GSTIN, "BCS-INV-2611-0087", "07-Nov-2026", "29-Karnataka", l2, f2, false);
        taxInvoice(dir.resolve("02-in-brightline-cloud.pdf"), inv2, Style.PLAIN);
        taxInvoice(dir.resolve("03-in-brightline-cloud-resent.pdf"), inv2, Style.RESENT);
        fx.add(row(2, "02-in-brightline-cloud.pdf", "Brightline Cloud Services Pvt Ltd", BRIGHTLINE_GSTIN, "BCS-INV-2611-0087",
                LocalDate.of(2026, 11, 7), "IN", "INVOICE", f2, "INR", null, false));
        Map<String, Object> r3 = row(3, "03-in-brightline-cloud-resent.pdf", "Brightline Cloud Services Pvt Ltd", BRIGHTLINE_GSTIN,
                "BCS-INV-2611-0087", LocalDate.of(2026, 11, 7), "IN", "INVOICE", f2, "INR", null, false);
        r3.put("duplicateOf", 2); r3.remove("zipName");
        fx.add(r3);

        // (4) In, USD SaaS invoice from a US vendor, no INR printed, no tax
        long usd4 = 5 * 3900 + 5400;
        saasUsd(dir.resolve("04-in-querybird-saas-usd.pdf"), usd4);
        Map<String, Object> r4 = row(4, "04-in-querybird-saas-usd.pdf", "Querybird Inc", null, "QB-INV-0019342",
                LocalDate.of(2026, 11, 2), "IN", "INVOICE", null, "USD", usd4, true);
        fx.add(r4);

        // (5) In, photo (PNG) of a small Karnataka shop bill naming us without our GSTIN
        List<Line> l5 = List.of(
                new Line("A4 copier paper 75 GSM (ream)", "4802", "10", 28900, "18"),
                new Line("Laser toner cartridge 88A", "8443", "1", 215000, "18"),
                new Line("Whiteboard markers", "9608", "12", 4550, "18"));
        Figures f5 = new Figures(l5, true);
        shopBillPng(dir.resolve("05-in-sri-lakshmi-stationers-photo.png"), l5, f5);
        fx.add(row(5, "05-in-sri-lakshmi-stationers-photo.png", "Sri Lakshmi Stationers", LAKSHMI_GSTIN, "SLS/1187",
                LocalDate.of(2026, 11, 12), "IN", "INVOICE", f5, "INR", null, false));

        // (6) Out, our B2B sales invoice to an out-of-state buyer (IGST)
        List<Line> l6 = List.of(
                new Line("Fleet analytics dashboard subscription - Nov 2026", "998314", "1", 12000000, "18"),
                new Line("Data pipeline consulting (hours)", "998313", "18.5", 349990, "18"));
        Figures f6 = new Figures(l6, false);
        taxInvoice(dir.resolve("06-out-tarang-logistics.pdf"), new Inv(OUR_NAME, OUR_ADDR, OUR_GSTIN,
                "Tarang Logistics Pvt Ltd", new String[]{"Plot 14, SIDCO Industrial Estate, Guindy", "Chennai, Tamil Nadu 600032"},
                TARANG_GSTIN, "AA/26-27/0058", "10-Nov-2026", "33-Tamil Nadu", l6, f6, false), Style.OURS);
        fx.add(row(6, "06-out-tarang-logistics.pdf", "Tarang Logistics Pvt Ltd", TARANG_GSTIN, "AA/26-27/0058",
                LocalDate.of(2026, 11, 10), "OUT", "INVOICE", f6, "INR", null, false));

        // (7) Out, export under LUT in USD with a printed INR total
        long usd7 = 521240 + 130000;
        long inr7 = new BigDecimal(usd7).multiply(new BigDecimal("84.05")).setScale(0, RoundingMode.HALF_UP).longValueExact();
        exportLut(dir.resolve("07-out-northstar-export-lut.pdf"), usd7, inr7);
        Map<String, Object> r7 = row(7, "07-out-northstar-export-lut.pdf", "Northstar Data Inc", null, "AA/EXP/26-27/007",
                LocalDate.of(2026, 11, 20), "OUT", "INVOICE", new Figures(inr7, inr7), "USD", usd7, false);
        r7.put("printedInrTotalPaise", inr7); r7.put("printedFxRate", "84.05");
        fx.add(r7);

        // (8) proforma invoice (not a tax invoice) from a vendor to us
        List<Line> l8 = List.of(
                new Line("Brand identity refresh - logo, palette, typography", "998391", "1", 4500000, "18"),
                new Line("Marketing website UI design (8 screens)", "998391", "8", 625000, "18"));
        Figures f8 = new Figures(l8, true);
        proforma(dir.resolve("08-proforma-pixelforge.pdf"), l8, f8);
        Map<String, Object> r8 = row(8, "08-proforma-pixelforge.pdf", "Pixelforge Design Studio", PIXELFORGE_GSTIN, "PF/PI/2026/044",
                LocalDate.of(2026, 11, 15), "IN", "PROFORMA_INVOICE", f8, "INR", null, false);
        r8.put("skip", true); r8.remove("zipName");
        fx.add(r8);

        // (9) In, domestic vendor invoice dated 28 Oct 2026 (uploaded into November, filed under October)
        List<Line> l9 = List.of(
                new Line("UPS annual maintenance contract - Q3 visit", "998719", "1", 980000, "18"),
                new Line("SMF battery replacement 12V 42Ah", "8507", "2", 135025, "18"));
        Figures f9 = new Figures(l9, true);
        taxInvoice(dir.resolve("09-in-deccan-power-oct.pdf"), new Inv("Deccan Power Systems Pvt Ltd",
                new String[]{"86, 1st Main, Peenya Industrial Area Phase 2", "Bengaluru, Karnataka 560058"}, DECCAN_GSTIN,
                OUR_NAME, OUR_ADDR, OUR_GSTIN, "DPS/2526/3391", "28-Oct-2026", "29-Karnataka", l9, f9, true), Style.BOXED);
        Map<String, Object> r9 = row(9, "09-in-deccan-power-oct.pdf", "Deccan Power Systems Pvt Ltd", DECCAN_GSTIN, "DPS/2526/3391",
                LocalDate.of(2026, 10, 28), "IN", "INVOICE", f9, "INR", null, false);
        r9.put("period", "2026-10");
        fx.add(r9);

        // ---------------- derived expectations
        Map<Integer, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> r : fx) byId.put((Integer) r.get("id"), r);
        Map<String, Object> inTot = totals(byId, List.of(1, 2, 5));
        Map<String, Object> outTot = totals(byId, List.of(6, 7));
        long paid = gst(inTot), collected = gst(outTot);
        Map<String, Object> inAfter = totals(byId, List.of(1, 2));
        Map<String, Object> outAfter = totals(byId, List.of(6, 7, 5));

        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> company = new LinkedHashMap<>();
        company.put("legal_name", OUR_NAME);
        company.put("trade_name", "Acme Analytics");
        company.put("gstin", OUR_GSTIN);
        company.put("state_code", "29");
        company.put("address", String.join(", ", OUR_ADDR));
        out.put("_comment", "Generated by backend GstPackFixtures (./gradlew generateGstPackFixtures). Fictional data. Money in paise.");
        out.put("company", company);
        out.put("uploadPeriod", "2026-11");
        out.put("fixtures", fx);
        Map<String, Object> exp = new LinkedHashMap<>();
        exp.put("novIn", List.of(1, 2, 4, 5));
        exp.put("novOut", List.of(6, 7));
        exp.put("novSkipped", List.of(8));
        exp.put("octIn", List.of(9));
        exp.put("duplicatePairs", List.of(List.of(2, 3)));
        exp.put("totals", pair(inTot, outTot));
        Map<String, Object> gs = new LinkedHashMap<>();
        gs.put("paidPaise", paid); gs.put("collectedPaise", collected); gs.put("differencePaise", collected - paid);
        exp.put("gstSummary", gs);
        exp.put("flipToOut", 5);
        exp.put("totalsAfterFlip", pair(inAfter, outAfter));
        Map<String, Object> zip = new LinkedHashMap<>();
        zip.put("In", List.of(byId.get(1).get("zipName"), byId.get(2).get("zipName"), byId.get(4).get("zipName")));
        zip.put("Out", List.of(byId.get(6).get("zipName"), byId.get(7).get("zipName"), byId.get(5).get("zipName")));
        exp.put("zipAfterFlip", zip);
        out.put("expect", exp);

        ObjectMapper om = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        Files.writeString(dir.resolve("expected.json"), om.writeValueAsString(out) + "\n");
        System.out.println("gst-pack fixtures written to " + dir.toAbsolutePath() + " (our GSTIN " + OUR_GSTIN + ")");
    }

    static Map<String, Object> row(int id, String file, String party, String gstin, String no, LocalDate date, String dir,
                                   String kind, Figures f, String currency, Long foreignCents, boolean rcm) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id); m.put("file", file); m.put("party", party); m.put("partyGstin", gstin);
        m.put("invoiceNo", no); m.put("invoiceDate", date.toString()); m.put("direction", dir);
        m.put("period", date.toString().substring(0, 7)); m.put("docKind", kind); m.put("currency", currency);
        m.put("foreignAmount", foreignCents == null ? null : new BigDecimal(foreignCents).movePointLeft(2).toPlainString());
        m.put("inrKnown", f != null); m.put("rcm", rcm);
        for (String k : List.of("taxablePaise", "cgstPaise", "sgstPaise", "igstPaise", "cessPaise", "totalPaise")) m.put(k, null);
        if (f != null) {
            m.put("taxablePaise", f.taxable); m.put("cgstPaise", f.cgst); m.put("sgstPaise", f.sgst);
            m.put("igstPaise", f.igst); m.put("cessPaise", f.cess); m.put("totalPaise", f.total);
        }
        m.put("zipName", zipName(date, party, no));
        return m;
    }

    static Map<String, Object> totals(Map<Integer, Map<String, Object>> byId, List<Integer> ids) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("count", ids.size());
        for (String k : List.of("taxablePaise", "cgstPaise", "sgstPaise", "igstPaise", "cessPaise", "totalPaise")) {
            long s = 0; for (int id : ids) s += (Long) byId.get(id).get(k);
            t.put(k, s);
        }
        return t;
    }
    static Map<String, Object> pair(Map<String, Object> in, Map<String, Object> out) {
        Map<String, Object> m = new LinkedHashMap<>(); m.put("in", in); m.put("out", out); return m;
    }
    static long gst(Map<String, Object> t) {
        return (Long) t.get("cgstPaise") + (Long) t.get("sgstPaise") + (Long) t.get("igstPaise") + (Long) t.get("cessPaise");
    }

    // ---------------------------------------------------------------- documents
    record Inv(String supplier, String[] supplierAddr, String supplierGstin, String buyer, String[] buyerAddr, String buyerGstin,
               String no, String dateText, String pos, List<Line> lines, Figures f, boolean intra) {}

    enum Style { PLAIN, RESENT, OURS, BOXED }

    static void taxInvoice(Path out, Inv v, Style style) throws Exception {
        boolean times = style == Style.RESENT;
        Doc d = new Doc(PDRectangle.A4, times);
        if (style == Style.RESENT) {
            d.stamp("DUPLICATE COPY - RESENT", 300, 805);
            d.y = 770;
            d.info("Re-sent copy " + v.no(), "Brightline Billing (resend)");
        } else d.info("Tax invoice " + v.no(), style == Style.OURS ? "Acme Analytics billing" : v.supplier() + " billing");
        d.title(style == Style.OURS ? "TAX INVOICE (ORIGINAL FOR RECIPIENT)" : "TAX INVOICE");
        if (style == Style.BOXED) d.box(36, d.y - 48, 523, 61);
        d.left(v.supplier(), true);
        for (String a : v.supplierAddr()) d.left(a);
        d.left("GSTIN: " + v.supplierGstin() + "   State: " + stateName(v.supplierGstin()) + " (" + v.supplierGstin().substring(0, 2) + ")");
        d.gap();
        if (style == Style.RESENT) {
            d.left("This is a re-sent copy of the invoice below, sent again on 19-Nov-2026 at the customer's request.");
            d.left("Original issued on " + v.dateText() + ". Amounts and invoice number are unchanged.");
            d.gap();
        }
        d.kv("Invoice No:", v.no()); d.kv("Invoice Date:", v.dateText()); d.kv("Place of Supply:", v.pos()); d.kv("Reverse Charge:", "No");
        d.gap();
        d.left("Bill To:", true); d.left(v.buyer());
        for (String a : v.buyerAddr()) d.left(a);
        d.left("GSTIN: " + v.buyerGstin());
        d.gap();
        List<String[]> rows = new ArrayList<>();
        int i = 1;
        if (v.intra()) {
            for (Line l : v.lines()) {
                String half = new BigDecimal(l.gstPct()).divide(new BigDecimal(2)).toPlainString();
                rows.add(new String[]{"" + i++, l.desc(), l.code(), l.qty(), inr(l.unit()), inr(l.amount()), half + "%", inr(pct(l.amount(), half)), half + "%", inr(pct(l.amount(), half))});
            }
            d.table(new String[]{"#", "Description", "HSN/SAC", "Qty", "Rate", "Taxable", "CGST %", "CGST", "SGST %", "SGST"}, rows.toArray(new String[0][]));
        } else {
            for (Line l : v.lines())
                rows.add(new String[]{"" + i++, l.desc(), l.code(), l.qty(), inr(l.unit()), inr(l.amount()), l.gstPct() + "%", inr(pct(l.amount(), l.gstPct()))});
            d.table(new String[]{"#", "Description", "HSN/SAC", "Qty", "Rate", "Taxable", "IGST %", "IGST"}, rows.toArray(new String[0][]));
        }
        d.gap();
        Figures f = v.f();
        d.kv("Total Taxable Value:", "Rs. " + inr(f.taxable));
        String rate = v.lines().get(0).gstPct();
        if (v.intra()) {
            String half = new BigDecimal(rate).divide(new BigDecimal(2)).toPlainString();
            d.kv("CGST @ " + half + "%:", "Rs. " + inr(f.cgst));
            d.kv("SGST @ " + half + "%:", "Rs. " + inr(f.sgst));
        } else {
            d.kv("IGST @ " + rate + "%:", "Rs. " + inr(f.igst));
        }
        d.kv("Invoice Total (INR):", "Rs. " + inr(f.total));
        d.gap();
        d.left("Payment terms: 15 days from invoice date. Bank transfer to the account below.");
        d.left(style == Style.OURS ? "Bank: Kotak Mahindra Bank, A/c 4512009876, IFSC KKBK0000431" : "Bank: Canara Bank, A/c 0412201004418, IFSC CNRB0000412");
        d.gap();
        d.left("For " + v.supplier() + " - Authorised Signatory", true);
        if (style == Style.RESENT) { d.gap(); d.left("DUPLICATE - do not account twice. Ref: resend request RS-55120.", true); }
        d.save(out);
    }

    static void saasUsd(Path out, long usdCents) throws Exception {
        Doc d = new Doc(PDRectangle.LETTER, false);
        d.info("Querybird invoice QB-INV-0019342", "Querybird billing");
        d.y = 740;
        d.text(40, "Querybird", true, 20); d.text(420, "INVOICE", true, 18); d.y -= 26;
        d.left("Querybird Inc"); d.left("548 Market Street, Suite 310"); d.left("San Francisco, CA 94104, United States"); d.left("billing@querybird.example");
        d.gap();
        d.kv("Invoice number:", "QB-INV-0019342"); d.kv("Date of issue:", "November 2, 2026"); d.kv("Date due:", "November 2, 2026");
        d.kv("Billing period:", "Nov 2 - Dec 1, 2026");
        d.gap();
        d.left("Bill to:", true); d.left(OUR_NAME); d.left(OUR_ADDR[0]); d.left("Bengaluru 560025, Karnataka, India"); d.left("finance@acme-analytics.example");
        d.gap();
        d.text(40, "USD 249.00 paid on November 2, 2026", true, 13); d.y -= 22;
        d.table(new String[]{"#", "Description", "Qty", "Unit price", "Amount"}, new String[][]{
                {"1", "Querybird Team plan (per seat, monthly)", "5", "$39.00", "$195.00"},
                {"2", "SQL Copilot add-on (workspace, monthly)", "1", "$54.00", "$54.00"}});
        d.gap();
        d.kv("Subtotal:", "$" + usd(usdCents)); d.kv("Tax (0%):", "$0.00"); d.kv("Total:", "$" + usd(usdCents)); d.kv("Amount paid:", "$" + usd(usdCents));
        d.kv("Amount due:", "$0.00 USD");
        d.gap();
        d.left("All amounts in US dollars (USD). Paid by Visa ending 4417.");
        d.left("Querybird Inc is not registered for GST in India. Questions? billing@querybird.example");
        d.save(out);
    }

    static void exportLut(Path out, long usdCents, long inrPaise) throws Exception {
        Doc d = new Doc(PDRectangle.A4, false);
        d.info("Export invoice AA/EXP/26-27/007", "Acme Analytics billing");
        d.title("EXPORT INVOICE");
        d.left("Supply meant for export under LUT without payment of IGST", true);
        d.left("LUT ARN: AD2903260048817 dated 02-Apr-2026 (FY 2026-27)");
        d.gap();
        d.left(OUR_NAME, true); for (String a : OUR_ADDR) d.left(a);
        d.left("GSTIN: " + OUR_GSTIN + "   State: Karnataka (29)");
        d.gap();
        d.kv("Invoice No:", "AA/EXP/26-27/007"); d.kv("Invoice Date:", "20-Nov-2026"); d.kv("Place of Supply:", "96-Other Country (Outside India)");
        d.kv("Currency:", "USD");
        d.gap();
        d.left("Bill To:", true); d.left("Northstar Data Inc"); d.left("1201 Third Avenue, Suite 2200"); d.left("Seattle, WA 98101, United States");
        d.gap();
        d.table(new String[]{"#", "Description", "SAC", "Qty", "Amount (USD)", "IGST"}, new String[][]{
                {"1", "Analytics platform build - milestone 2 delivery", "998314", "1", "5,212.40", "0% (LUT)"},
                {"2", "Support retainer - November 2026", "998316", "1", "1,300.00", "0% (LUT)"}});
        d.gap();
        d.kv("Total (USD):", "USD " + usd(usdCents));
        d.kv("IGST:", "Nil - export under LUT");
        d.kv("Exchange rate:", "1 USD = Rs. 84.05 (CBIC notified rate)");
        d.kv("Total in INR:", "Rs. " + inr(inrPaise));
        d.gap();
        d.left("Export of services. Payment to be received in convertible foreign exchange via SWIFT.");
        d.left("Bank: Kotak Mahindra Bank, Bengaluru, SWIFT KKBKINBB, A/c 4512009876");
        d.gap(); d.left("For " + OUR_NAME + " - Authorised Signatory", true);
        d.save(out);
    }

    static void proforma(Path out, List<Line> lines, Figures f) throws Exception {
        Doc d = new Doc(PDRectangle.A4, false);
        d.info("Proforma PF/PI/2026/044", "Pixelforge Design Studio");
        d.title("PROFORMA INVOICE");
        d.left("This is not a tax invoice. A tax invoice will be issued on receipt of payment.", true);
        d.gap();
        d.left("Pixelforge Design Studio", true); d.left("21, 5th Block, Koramangala"); d.left("Bengaluru, Karnataka 560095");
        d.left("GSTIN: " + PIXELFORGE_GSTIN);
        d.gap();
        d.kv("Proforma No:", "PF/PI/2026/044"); d.kv("Date:", "15-Nov-2026"); d.kv("Valid until:", "30-Nov-2026");
        d.gap();
        d.left("To:", true); d.left(OUR_NAME); for (String a : OUR_ADDR) d.left(a); d.left("GSTIN: " + OUR_GSTIN);
        d.gap();
        List<String[]> rows = new ArrayList<>(); int i = 1;
        for (Line l : lines) rows.add(new String[]{"" + i++, l.desc(), l.code(), l.qty(), inr(l.unit()), inr(l.amount()), l.gstPct() + "%"});
        d.table(new String[]{"#", "Description", "SAC", "Qty", "Rate", "Amount", "GST"}, rows.toArray(new String[0][]));
        d.gap();
        d.kv("Sub total:", "Rs. " + inr(f.taxable)); d.kv("CGST @ 9%:", "Rs. " + inr(f.cgst)); d.kv("SGST @ 9%:", "Rs. " + inr(f.sgst));
        d.kv("Estimated total:", "Rs. " + inr(f.total));
        d.gap();
        d.left("50% advance required to start work. Prices valid for 15 days.");
        d.save(out);
    }

    /** A small shop's bill, rendered to an image as if photographed: slight rotation, uneven light, sensor noise. */
    static void shopBillPng(Path out, List<Line> lines, Figures f) throws Exception {
        PDRectangle a5 = new PDRectangle(420, 480);
        Doc d = new Doc(a5, false);
        d.y = a5.getHeight() - 40;
        d.text(110, "SRI LAKSHMI STATIONERS", true, 15); d.y -= 16;
        d.text(80, "Stationery - Printing - Office Supplies", false, 9.5f); d.y -= 13;
        d.text(70, "No. 9, 11th Main, 4th Block, Jayanagar, Bengaluru 560011", false, 8.5f); d.y -= 13;
        d.text(110, "GSTIN: " + LAKSHMI_GSTIN + "  Ph: 080-2663 4410", false, 8.5f); d.y -= 20;
        d.text(160, "TAX INVOICE / CASH BILL", true, 11); d.y -= 20;
        d.text(30, "Bill No: SLS/1187", true, 10); d.text(260, "Date: 12 Nov 2026", true, 10); d.y -= 16;
        d.text(30, "Buyer: " + OUR_NAME, false, 10); d.y -= 14;
        d.text(30, "Residency Road, Bengaluru", false, 10); d.y -= 18;
        float[] xs = {30, 52, 210, 250, 300, 350};
        String[] head = {"Sl", "Item", "HSN", "Qty", "Rate", "Amount"};
        d.y -= 12; d.line(30, 390, d.y + 12);
        for (int i = 0; i < head.length; i++) d.text(xs[i], head[i], true, 9.5f);
        d.line(30, 390, d.y - 5); d.y -= 20;
        int n = 1;
        for (Line l : lines) {
            String[] c = {"" + n++, l.desc().length() > 30 ? l.desc().substring(0, 30) : l.desc(), l.code(), l.qty(), inr(l.unit()), inr(l.amount())};
            for (int i = 0; i < c.length; i++) d.text(xs[i], c[i], false, 9.5f);
            d.y -= 16;
        }
        d.line(30, 390, d.y + 11); d.y -= 8;
        d.text(220, "Taxable value", false, 10); d.text(320, "Rs. " + inr(f.taxable), false, 10); d.y -= 15;
        d.text(220, "CGST @ 9%", false, 10); d.text(320, "Rs. " + inr(f.cgst), false, 10); d.y -= 15;
        d.text(220, "SGST @ 9%", false, 10); d.text(320, "Rs. " + inr(f.sgst), false, 10); d.line(220, 400, d.y - 5); d.y -= 20;
        d.text(220, "TOTAL", true, 12); d.text(310, "Rs. " + inr(f.total), true, 12); d.y -= 26;
        d.text(30, "Paid: UPI   Thank you! Visit again.", false, 9.5f); d.y -= 14;
        d.text(30, "Goods once sold will not be taken back.", false, 8.5f); d.y -= 30;
        d.text(270, "for Sri Lakshmi Stationers", false, 8.5f);
        byte[] pdf = d.bytes();

        BufferedImage page;
        try (PDDocument doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            page = new PDFRenderer(doc).renderImageWithDPI(0, 150, ImageType.RGB);
        }
        int w = page.getWidth(), h = page.getHeight(), pad = 90;
        BufferedImage img = new BufferedImage(w + 2 * pad, h + 2 * pad, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(92, 78, 64)); // wooden desk
        g.fillRect(0, 0, img.getWidth(), img.getHeight());
        AffineTransform at = new AffineTransform();
        at.translate(img.getWidth() / 2.0, img.getHeight() / 2.0);
        at.rotate(Math.toRadians(-2.6));
        at.translate(-w / 2.0, -h / 2.0);
        g.drawImage(page, at, null);
        g.dispose();
        Random rnd = new Random(20261112L);
        int W = img.getWidth(), H = img.getHeight();
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            int rgb = img.getRGB(x, y);
            // warm paper tint + light falloff towards the lower-right corner + mild sensor noise
            double light = 1.0 - 0.16 * ((double) x / W * 0.5 + (double) y / H * 0.5);
            double nz = rnd.nextGaussian() * 4;
            int r = clamp(((rgb >> 16) & 255) * light * 0.99 + nz);
            int gg = clamp(((rgb >> 8) & 255) * light * 0.96 + nz);
            int b = clamp((rgb & 255) * light * 0.88 + nz);
            img.setRGB(x, y, (r << 16) | (gg << 8) | b);
        }
        ImageIO.write(img, "png", out.toFile());
    }
    static int clamp(double v) { return (int) Math.max(0, Math.min(255, Math.round(v))); }

    static String stateName(String gstin) {
        return switch (gstin.substring(0, 2)) {
            case "29" -> "Karnataka"; case "27" -> "Maharashtra"; case "33" -> "Tamil Nadu"; default -> "India";
        };
    }

    // ---------------------------------------------------------------- tiny layout helper (standard 14 fonts only)
    static class Doc {
        final PDDocument pd = new PDDocument();
        final PDPageContentStream cs;
        final PDType1Font reg, bold;
        final PDRectangle size;
        float y;
        Doc(PDRectangle size, boolean times) throws Exception {
            this.size = size;
            reg = new PDType1Font(times ? Standard14Fonts.FontName.TIMES_ROMAN : Standard14Fonts.FontName.HELVETICA);
            bold = new PDType1Font(times ? Standard14Fonts.FontName.TIMES_BOLD : Standard14Fonts.FontName.HELVETICA_BOLD);
            PDPage p = new PDPage(size); pd.addPage(p); cs = new PDPageContentStream(pd, p);
            y = size.getHeight() - 42;
        }
        void info(String title, String author) {
            PDDocumentInformation i = new PDDocumentInformation(); i.setTitle(title); i.setAuthor(author); i.setProducer("fixture generator");
            pd.setDocumentInformation(i);
        }
        void text(float x, String s, boolean b, float sz) throws Exception { cs.beginText(); cs.setFont(b ? bold : reg, sz); cs.newLineAtOffset(x, y); cs.showText(s); cs.endText(); }
        void title(String t) throws Exception {
            float w = bold.getStringWidth(t) / 1000 * 16;
            text((size.getWidth() - w) / 2, t, true, 16); y -= 28;
        }
        void left(String s) throws Exception { left(s, false); }
        void left(String s, boolean b) throws Exception { text(40, s, b, 9.5f); y -= 14; }
        void kv(String k, String v) throws Exception { text(40, k, true, 9.5f); text(200, v, false, 9.5f); y -= 14; }
        void gap() { y -= 8; }
        void line(float x1, float x2, float yy) throws Exception { cs.moveTo(x1, yy); cs.lineTo(x2, yy); cs.stroke(); }
        void hr(float x1, float x2) throws Exception { cs.moveTo(x1, y + 9); cs.lineTo(x2, y + 9); cs.stroke(); }
        void box(float x, float yy, float w, float h) throws Exception { cs.addRect(x, yy, w, h); cs.stroke(); }
        void stamp(String s, float x, float yy) throws Exception {
            cs.setStrokingColor(0.75f, 0.1f, 0.1f); cs.setNonStrokingColor(0.75f, 0.1f, 0.1f);
            float w = bold.getStringWidth(s) / 1000 * 14;
            cs.addRect(x - 6, yy - 6, w + 12, 24); cs.stroke();
            cs.beginText(); cs.setFont(bold, 14); cs.newLineAtOffset(x, yy); cs.showText(s); cs.endText();
            cs.setStrokingColor(0f, 0f, 0f); cs.setNonStrokingColor(0f, 0f, 0f);
        }
        void table(String[] head, String[][] rows) throws Exception {
            float total = size.getWidth() - 80, descW = Math.min(175f, total * 0.34f);
            float other = (total - descW) / (head.length - 1);
            float[] xs = new float[head.length]; float x = 40;
            for (int i = 0; i < head.length; i++) { xs[i] = x; x += i == 1 ? descW : other; }
            int wrap = (int) (descW / 4.4f);
            hr(40, 40 + total); y -= 2;
            for (int i = 0; i < head.length; i++) text(xs[i], head[i], true, 8f);
            line(40, 40 + total, y - 4); y -= 15;
            for (String[] r : rows) {
                for (int i = 0; i < r.length; i++) text(xs[i], i == 1 && r[i].length() > wrap ? r[i].substring(0, cut(r[i], wrap)) : r[i], false, 8f);
                if (r[1].length() > wrap) { y -= 11; text(xs[1], r[1].substring(cut(r[1], wrap)).trim(), false, 8f); }
                y -= 13;
            }
            line(40, 40 + total, y + 8);
        }
        static int cut(String s, int max) { int i = s.lastIndexOf(' ', max); return i > 0 ? i : max; }
        byte[] bytes() throws Exception { cs.close(); ByteArrayOutputStream b = new ByteArrayOutputStream(); pd.save(b); pd.close(); return b.toByteArray(); }
        /** Fixed trailer /ID (derived from the file name) so regenerating yields byte-identical files. */
        void save(Path p) throws Exception {
            byte[] id = java.security.MessageDigest.getInstance("MD5").digest(p.getFileName().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            org.apache.pdfbox.cos.COSArray ids = new org.apache.pdfbox.cos.COSArray();
            ids.add(new org.apache.pdfbox.cos.COSString(id)); ids.add(new org.apache.pdfbox.cos.COSString(id));
            pd.getDocument().getTrailer().setItem(org.apache.pdfbox.cos.COSName.ID, ids);
            Files.write(p, bytes());
        }
    }
}
