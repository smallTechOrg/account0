package com.account0.fixtures;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.apache.pdfbox.pdmodel.common.PDRectangle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.*;

/**
 * Generates the P14 fake-Gmail fixtures (fixtures/gst-pack/gmail/): two mailboxes in inbox0's FakeGmailAdapter format
 * ({@code <mailbox>/<message_id>.json} + attachment files relative to the mailbox dir), the PDF rendering of the HTML
 * receipt that the gate's FAKE inbox0 serves for {@code body:true} ({@code <mailbox>/body-renderings/<id>.pdf}; the
 * real inbox0 renders the html itself and never reads this file), a non-invoice brochure PDF, and expected.json.
 * Attachments are byte-identical copies of the P12 fixtures (fixtures/gst-pack/*.pdf), so the re-sent fixture 02 in
 * admin@ is an exact SHA-256 duplicate of the one in tools@.
 *
 * <p>Run once after {@code ./gradlew generateGstPackFixtures} (output is committed and deterministic). There is no
 * Gradle task for it (build.gradle belongs to another slice); compile it with plain javac against the PDFBox and
 * Jackson jars from the Gradle cache: {@code ./scripts/p14/gen-gmail-fixtures.sh}.
 */
public class GmailFixtures {
    static final String TOOLS = "tools@acme.test";
    static final String ADMIN = "admin@acme.test";
    static final String LEDGERLINE_GSTIN = GstPackFixtures.withCheck("29AADCL4417P1Z");

    // HTML receipt figures (paise): intra-state Karnataka, CGST 9% + SGST 9%
    static final long R_TAXABLE = 499900, R_CGST = GstPackFixtures.pct(R_TAXABLE, "9"), R_SGST = R_CGST,
            R_TOTAL = R_TAXABLE + R_CGST + R_SGST;
    static final String R_NO = "LL/26-27/02318";

    record Att(String partId, String filename, String mime, String file) {}

    record Msg(String mailbox, String id, String date, String from, String to, String subject, String snippet,
               List<String> labels, String html, List<Att> atts, Integer fixture, String role) {}

    public static void main(String[] args) throws Exception {
        Path pack = Path.of(args.length > 0 ? args[0] : "../fixtures/gst-pack");
        Path root = pack.resolve("gmail");
        Map<String, Object> p12 = new ObjectMapper().readValue(pack.resolve("expected.json").toFile(), Map.class);
        @SuppressWarnings("unchecked")
        Map<Integer, Map<String, Object>> fx = new TreeMap<>();
        for (Object o : (List<?>) p12.get("fixtures")) {
            @SuppressWarnings("unchecked") Map<String, Object> f = (Map<String, Object>) o;
            fx.put(((Number) f.get("id")).intValue(), f);
        }

        List<Msg> msgs = new ArrayList<>();
        msgs.add(new Msg(TOOLS, "19a4c0de11a20401", "2026-11-04T10:12:00+05:30",
                "Kaveri Office Interiors <accounts@kaveri-interiors.example>", TOOLS,
                "Tax Invoice KOI/26-27/0412 - chairs and installation",
                "Please find attached our tax invoice KOI/26-27/0412 for the chairs delivered.",
                List.of("INBOX"), null, List.of(new Att("2", "KOI-26-27-0412.pdf", "application/pdf",
                "attachments/01-in-kaveri-office-interiors.pdf")), 1, "invoice"));
        msgs.add(new Msg(TOOLS, "19a5e2b7c3d40702", "2026-11-07T18:40:00+05:30",
                "Brightline Cloud Billing <billing@brightline-cloud.example>", TOOLS,
                "Your Brightline Cloud invoice BCS-INV-2611-0087",
                "Invoice BCS-INV-2611-0087 for November 2026 is attached.",
                List.of("INBOX", "CATEGORY_UPDATES"), null, List.of(new Att("2", "BCS-INV-2611-0087.pdf", "application/pdf",
                "attachments/02-in-brightline-cloud.pdf")), 2, "invoice"));
        msgs.add(new Msg(TOOLS, "19a3f1aa9b0e0203", "2026-11-02T06:05:00+05:30",
                "Querybird <receipts@querybird.example>", TOOLS,
                "Your Querybird receipt and invoice QB-INV-0019342",
                "Thanks for your payment of $249.00. Your invoice is attached.",
                List.of("INBOX"), null, List.of(new Att("1.2", "Invoice-QB-INV-0019342.pdf", "application/pdf",
                "attachments/04-in-querybird-saas-usd.pdf")), 4, "invoice"));
        msgs.add(new Msg(TOOLS, "19a6d93e5f210f04", "2026-11-15T12:20:00+05:30",
                "Pixelforge Design Studio <studio@pixelforge.example>", TOOLS,
                "Proforma invoice PF/PI/2026/044 - brand refresh",
                "Attached is the proforma invoice for the brand refresh as discussed. Final tax invoice on delivery.",
                List.of("INBOX"), null, List.of(new Att("2", "PF-PI-2026-044.pdf", "application/pdf",
                "attachments/08-proforma-pixelforge.pdf")), 8, "proforma"));
        msgs.add(new Msg(TOOLS, "19a7b84c2e6d1205", "2026-11-18T09:31:00+05:30",
                "Ledgerline Software <no-reply@ledgerline.example>", TOOLS,
                "Your Ledgerline receipt - Tax invoice " + R_NO,
                "Payment received. Tax invoice " + R_NO + " for Ledgerline Books Pro, total Rs 5,898.82.",
                List.of("INBOX"), receiptHtml(), List.of(), null, "html_receipt"));
        msgs.add(new Msg(TOOLS, "19a7f0c6d1aa1306", "2026-11-20T08:00:00+05:30",
                "Pixelforge Design Studio <hello@pixelforge.example>", TOOLS,
                "Fresh ideas for your winter campaigns",
                "Our winter lookbook is here: 12 new brand identity ideas, workshop dates and a studio tour.",
                List.of("INBOX", "CATEGORY_PROMOTIONS"),
                "<html><body><h1>Winter lookbook 2026</h1><p>Twelve new brand identity ideas, workshop dates and a studio tour."
                        + " See the attached lookbook.</p></body></html>",
                List.of(new Att("2", "pixelforge-winter-lookbook-2026.pdf", "application/pdf",
                        "attachments/pixelforge-winter-lookbook-2026.pdf")), null, "newsletter"));

        msgs.add(new Msg(ADMIN, "19a62a4f8e3b0a07", "2026-11-10T16:45:00+05:30",
                "Acme Analytics Accounts <" + ADMIN + ">", "Tarang Logistics Accounts <accounts@tarang-logistics.example>",
                "Invoice AA/26-27/0058 from Acme Analytics",
                "Dear team, please find our tax invoice AA/26-27/0058 for October-November analytics services.",
                List.of("SENT"), null, List.of(new Att("2", "AA-26-27-0058.pdf", "application/pdf",
                "attachments/06-out-tarang-logistics.pdf")), 6, "sales_invoice_sent"));
        msgs.add(new Msg(ADMIN, "19a5f7d2a8c10908", "2026-11-09T11:02:00+05:30",
                "Brightline Cloud Billing <billing@brightline-cloud.example>", ADMIN,
                "Copy of invoice BCS-INV-2611-0087 (resent)",
                "As requested, here is a copy of invoice BCS-INV-2611-0087.",
                List.of("INBOX"), null, List.of(new Att("2", "BCS-INV-2611-0087.pdf", "application/pdf",
                "attachments/02-in-brightline-cloud.pdf")), 2, "resend_duplicate"));

        // write mailboxes
        ObjectMapper om = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        for (String mb : List.of(TOOLS, ADMIN)) {
            Path d = root.resolve(mb);
            Files.createDirectories(d.resolve("attachments"));
        }
        for (Msg m : msgs) {
            Path d = root.resolve(m.mailbox());
            for (Att a : m.atts()) {
                Path target = d.resolve(a.file());
                if (m.fixture() != null) {
                    Files.copy(pack.resolve((String) fx.get(m.fixture()).get("file")), target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            Map<String, Object> j = new LinkedHashMap<>();
            j.put("thread_id", m.id());
            j.put("labels", m.labels());
            j.put("date", m.date());
            j.put("from", m.from());
            j.put("to", m.to());
            j.put("subject", m.subject());
            j.put("snippet", m.snippet());
            if (m.html() != null) j.put("html", m.html());
            List<Map<String, Object>> atts = new ArrayList<>();
            for (Att a : m.atts()) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("part_id", a.partId());
                e.put("filename", a.filename());
                e.put("mime", a.mime());
                e.put("file", a.file());
                atts.add(e);
            }
            j.put("attachments", atts);
            om.writeValue(d.resolve(m.id() + ".json").toFile(), j);
        }
        brochure(root.resolve(TOOLS).resolve("attachments/pixelforge-winter-lookbook-2026.pdf"));
        Files.createDirectories(root.resolve(TOOLS).resolve("body-renderings"));
        Path rendered = root.resolve(TOOLS).resolve("body-renderings/19a7b84c2e6d1205.pdf");
        receiptPdf(rendered, msgs.stream().filter(m -> "html_receipt".equals(m.role())).findFirst().orElseThrow());
        // the vendor's own PDF behind the receipt email's "Download invoice" link (served by the fake as hosted_link
        // once the gate switches it on: POST /_fake/hosted)
        Files.createDirectories(root.resolve(TOOLS).resolve("hosted"));
        vendorPdf(root.resolve(TOOLS).resolve("hosted/19a7b84c2e6d1205.pdf"));

        // expected.json
        Map<String, Object> exp = new LinkedHashMap<>();
        exp.put("_comment", "Generated by backend GmailFixtures. Fictional data. Money in paise. Candidates are what the FAKE "
                + "inbox0 (scripts/p14/fake_inbox0.mjs) returns: rule tier only (qualifying attachment + invoice keyword) and "
                + "body candidates (no attachment, keyword subject, html). The newsletter is NOT returned by the fake; the real "
                + "inbox0 must reject it too (metadata has no invoice signal).");
        exp.put("period", "2026-11");
        exp.put("company", p12.get("company"));
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Msg m : msgs) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("mailbox", m.mailbox());
            e.put("message_id", m.id());
            e.put("role", m.role());
            e.put("fixture", m.fixture());
            e.put("candidate", !"newsletter".equals(m.role()));
            e.put("direction_hint", m.labels().contains("SENT") || m.from().contains("<" + m.mailbox() + ">") ? "sent" : "received");
            e.put("body_candidate", "html_receipt".equals(m.role()));
            e.put("email_link", "https://mail.google.com/mail/u/?authuser=" + m.mailbox() + "#all/" + m.id());
            if (!m.atts().isEmpty()) {
                e.put("sha256", sha256(root.resolve(m.mailbox()).resolve(m.atts().get(0).file())));
            }
            messages.add(e);
        }
        exp.put("messages", messages);
        exp.put("counters", ordered("mailboxesTotal", 2, "mailboxesSearched", 2, "emailsFound", 7, "docsFetched", 7,
                "docsSkippedKnown", 0, "invoicesExtracted", 5, "skippedNonInvoice", 1, "duplicates", 1, "failed", 0,
                "notFetchedLimit", 0, "docsUpgraded", 0));
        exp.put("countersRerun", ordered("mailboxesTotal", 2, "mailboxesSearched", 2, "emailsFound", 7, "docsFetched", 0,
                "docsSkippedKnown", 7, "invoicesExtracted", 0, "skippedNonInvoice", 0, "duplicates", 0, "failed", 0,
                "notFetchedLimit", 0, "docsUpgraded", 0));
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("party", "Ledgerline Software Pvt Ltd");
        receipt.put("partyGstin", LEDGERLINE_GSTIN);
        receipt.put("invoiceNo", R_NO);
        receipt.put("invoiceDate", "2026-11-18");
        receipt.put("direction", "IN");
        receipt.put("taxablePaise", R_TAXABLE);
        receipt.put("cgstPaise", R_CGST);
        receipt.put("sgstPaise", R_SGST);
        receipt.put("igstPaise", 0);
        receipt.put("cessPaise", 0);
        receipt.put("totalPaise", R_TOTAL);
        receipt.put("mailbox", TOOLS);
        receipt.put("message_id", "19a7b84c2e6d1205");
        exp.put("htmlReceipt", receipt);
        Map<String, Object> hosted = new LinkedHashMap<>();
        hosted.put("mailbox", TOOLS);
        hosted.put("message_id", "19a7b84c2e6d1205");
        hosted.put("link_host", "pay.stripe.com");
        hosted.put("sha256", sha256(root.resolve(TOOLS).resolve("hosted/19a7b84c2e6d1205.pdf")));
        exp.put("hostedReceipt", hosted);
        // after POST /_fake/hosted: the receipt row switches to the vendor PDF (one extraction), the rest stays known
        exp.put("countersUpgrade", ordered("mailboxesTotal", 2, "mailboxesSearched", 2, "emailsFound", 7, "docsFetched", 0,
                "docsSkippedKnown", 6, "invoicesExtracted", 0, "skippedNonInvoice", 0, "duplicates", 0, "failed", 0,
                "notFetchedLimit", 0, "docsUpgraded", 1));
        // rows: fixture ids from fixtures/gst-pack/expected.json + "R" (the HTML receipt)
        Map<String, Object> rows = new LinkedHashMap<>();
        rows.put("in", List.of(1, 2, 4, "R"));
        rows.put("out", List.of(6));
        rows.put("skipped", List.of(8));
        rows.put("sources", ordered("1", List.of(TOOLS), "2", List.of(TOOLS, ADMIN), "4", List.of(TOOLS), "R", List.of(TOOLS),
                "6", List.of(ADMIN)));
        exp.put("rows", rows);
        long[] in = new long[6];
        for (int id : new int[]{1, 2}) add(in, fx.get(id));
        in[0] += R_TAXABLE; in[1] += R_CGST; in[2] += R_SGST; in[5] += R_TOTAL;
        long[] out = new long[6];
        add(out, fx.get(6));
        exp.put("totals", ordered("in", totals(3, in), "out", totals(1, out)));
        long paid = in[1] + in[2] + in[3] + in[4], collected = out[1] + out[2] + out[3] + out[4];
        exp.put("gstSummary", ordered("paidPaise", paid, "collectedPaise", collected, "differencePaise", collected - paid));
        om.writeValue(root.resolve("expected.json").toFile(), exp);
        System.out.println("wrote " + msgs.size() + " messages to " + root);
    }

    static final String[] MONEY = {"taxablePaise", "cgstPaise", "sgstPaise", "igstPaise", "cessPaise", "totalPaise"};

    static Map<String, Object> ordered(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static void add(long[] acc, Map<String, Object> f) {
        for (int i = 0; i < MONEY.length; i++) acc[i] += ((Number) f.get(MONEY[i])).longValue();
    }

    static Map<String, Object> totals(int count, long[] v) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("count", count);
        for (int i = 0; i < MONEY.length; i++) t.put(MONEY[i], v[i]);
        return t;
    }

    static String sha256(Path p) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
    }

    static String receiptHtml() {
        String inr = GstPackFixtures.inr(R_TOTAL);
        return "<html><body style=\"font-family:Arial,sans-serif\">"
                + "<h2>Ledgerline Software Pvt Ltd</h2>"
                + "<p>No. 9, 3rd Main, Indiranagar, Bengaluru, Karnataka 560038<br>GSTIN: " + LEDGERLINE_GSTIN + "</p>"
                + "<h3>TAX INVOICE / RECEIPT</h3>"
                + "<table>"
                + "<tr><td>Invoice No.</td><td>" + R_NO + "</td></tr>"
                + "<tr><td>Invoice date</td><td>18-Nov-2026</td></tr>"
                + "<tr><td>Place of supply</td><td>29-Karnataka</td></tr>"
                + "<tr><td>Billed to</td><td>" + GstPackFixtures.OUR_NAME + ", GSTIN " + GstPackFixtures.OUR_GSTIN + "</td></tr>"
                + "</table>"
                + "<table border=\"1\" cellpadding=\"4\">"
                + "<tr><th>Description</th><th>SAC</th><th>Amount (Rs)</th></tr>"
                + "<tr><td>Ledgerline Books Pro - monthly plan, Nov 2026 (10 users)</td><td>997331</td><td>"
                + GstPackFixtures.inr(R_TAXABLE) + "</td></tr>"
                + "<tr><td colspan=\"2\">Taxable value</td><td>" + GstPackFixtures.inr(R_TAXABLE) + "</td></tr>"
                + "<tr><td colspan=\"2\">CGST @ 9%</td><td>" + GstPackFixtures.inr(R_CGST) + "</td></tr>"
                + "<tr><td colspan=\"2\">SGST @ 9%</td><td>" + GstPackFixtures.inr(R_SGST) + "</td></tr>"
                + "<tr><td colspan=\"2\"><b>Total</b></td><td><b>Rs " + inr + "</b></td></tr>"
                + "</table>"
                + "<p>Payment received on 18-Nov-2026 by card ending 4242. Thank you!</p>"
                + "</body></html>";
    }

    /** What the fake inbox0 returns for body:true: header block (From/To/Date/Subject) + the receipt, like inbox0's rendering. */
    static void receiptPdf(Path out, Msg m) throws Exception {
        GstPackFixtures.Doc d = new GstPackFixtures.Doc(PDRectangle.A4, false);
        d.info("Email: " + m.subject(), "fake inbox0 body rendering");
        d.kv("From:", m.from());
        d.kv("To:", m.to());
        d.kv("Date:", "18 Nov 2026, 09:31 IST");
        d.kv("Subject:", m.subject());
        d.hr(40, 555);
        d.gap();
        d.left("Ledgerline Software Pvt Ltd", true);
        d.left("No. 9, 3rd Main, Indiranagar, Bengaluru, Karnataka 560038");
        d.left("GSTIN: " + LEDGERLINE_GSTIN);
        d.gap();
        d.title("TAX INVOICE / RECEIPT");
        d.kv("Invoice No.", R_NO);
        d.kv("Invoice date", "18-Nov-2026");
        d.kv("Place of supply", "29-Karnataka");
        d.kv("Billed to", GstPackFixtures.OUR_NAME);
        d.kv("Recipient GSTIN", GstPackFixtures.OUR_GSTIN);
        d.gap();
        d.table(new String[]{"#", "Description", "SAC", "Qty", "Amount (Rs)"}, new String[][]{
                {"1", "Ledgerline Books Pro - monthly plan, Nov 2026 (10 users)", "997331", "1", GstPackFixtures.inr(R_TAXABLE)}});
        d.gap();
        d.kv("Taxable value", GstPackFixtures.inr(R_TAXABLE));
        d.kv("CGST @ 9%", GstPackFixtures.inr(R_CGST));
        d.kv("SGST @ 9%", GstPackFixtures.inr(R_SGST));
        d.kv("Total (Rs)", GstPackFixtures.inr(R_TOTAL));
        d.gap();
        d.left("Payment received on 18-Nov-2026 by card ending 4242. Thank you!");
        d.save(out);
    }

    /** Ledgerline's own invoice PDF (what Stripe's hosted invoice page serves): same figures as the receipt, no email header. */
    static void vendorPdf(Path out) throws Exception {
        GstPackFixtures.Doc d = new GstPackFixtures.Doc(PDRectangle.A4, false);
        d.info("Invoice " + R_NO, "Ledgerline Software Pvt Ltd");
        d.left("Ledgerline Software Pvt Ltd", true);
        d.left("No. 9, 3rd Main, Indiranagar, Bengaluru, Karnataka 560038");
        d.left("GSTIN: " + LEDGERLINE_GSTIN + "   PAN: AADCL4417P   billing@ledgerline.example");
        d.gap();
        d.title("TAX INVOICE");
        d.kv("Invoice number", R_NO);
        d.kv("Date of issue", "18 November 2026");
        d.kv("Date paid", "18 November 2026");
        d.kv("Place of supply", "29-Karnataka");
        d.gap();
        d.left("Bill to", true);
        d.left(GstPackFixtures.OUR_NAME);
        d.left("GSTIN " + GstPackFixtures.OUR_GSTIN);
        d.gap();
        d.table(new String[]{"#", "Description", "SAC", "Qty", "Amount (Rs)"}, new String[][]{
                {"1", "Ledgerline Books Pro - monthly plan, 1-30 Nov 2026 (10 users)", "997331", "1", GstPackFixtures.inr(R_TAXABLE)}});
        d.gap();
        d.kv("Subtotal (taxable value)", GstPackFixtures.inr(R_TAXABLE));
        d.kv("CGST 9%", GstPackFixtures.inr(R_CGST));
        d.kv("SGST 9%", GstPackFixtures.inr(R_SGST));
        d.kv("Total (Rs)", GstPackFixtures.inr(R_TOTAL));
        d.kv("Amount paid (Rs)", GstPackFixtures.inr(R_TOTAL));
        d.gap();
        d.left("Paid by Visa ending 4242. Questions? Contact billing@ledgerline.example");
        d.save(out);
    }

    /** A marketing lookbook: no invoice number, no tax, no amounts due. */
    static void brochure(Path out) throws Exception {
        GstPackFixtures.Doc d = new GstPackFixtures.Doc(PDRectangle.A4, true);
        d.info("Pixelforge Winter Lookbook 2026", "Pixelforge Design Studio");
        d.title("Pixelforge Design Studio - Winter Lookbook 2026");
        d.left("Twelve brand identity ideas for the season, from bold type to quiet monochrome.");
        d.gap();
        for (String s : List.of("1. Monsoon blues - a palette study", "2. Type that whispers", "3. Packaging for small makers",
                "4. Motion logos in 3 seconds", "5. The quiet storefront", "6. Hand-drawn maps for cafes")) {
            d.left(s);
        }
        d.gap();
        d.left("Workshops: 4 and 11 December 2026, Indiranagar studio. Seats are free; register on our site.", true);
        d.left("Follow us for more ideas. To stop these emails, reply with 'unsubscribe'.");
        d.save(out);
    }
}
