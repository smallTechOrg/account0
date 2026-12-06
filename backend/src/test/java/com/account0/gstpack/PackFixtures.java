package com.account0.gstpack;

import com.account0.company.Gstin;
import com.account0.documents.DocumentService;
import com.account0.llm.LlmRequest;
import com.account0.llm.LlmResponse;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** Test helpers: generated documents + canned extraction JSON looked up by the document's SHA-256 (FakeTransport). */
final class PackFixtures {
    private PackFixtures() {}

    static final String OTHER_GSTIN = "07AAACX1111X1Z" + Gstin.checkChar("07AAACX1111X1Z");

    /** sha256 of document bytes → model reply text. */
    static final Map<String, String> CANNED = new ConcurrentHashMap<>();

    static final Function<LlmRequest, LlmResponse> RESPONDER = req -> {
        for (Map<String, Object> block : req.content()) {
            Object src = block.get("source");
            if (src instanceof Map<?, ?> s && s.get("data") != null) {
                byte[] bytes = Base64.getDecoder().decode(s.get("data").toString());
                String reply = CANNED.get(DocumentService.sha256(bytes));
                if (reply != null) return new LlmResponse(reply, 3000, 700, "end_turn");
            }
        }
        return new LlmResponse("OK", 10, 2, "end_turn");
    };

    static byte[] pdf(String marker) {
        try (PDDocument d = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage p = new PDPage(); d.addPage(p);
            try (PDPageContentStream cs = new PDPageContentStream(d, p)) {
                cs.beginText(); cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12); cs.newLineAtOffset(72, 700);
                cs.showText("Test document " + marker + " " + UUID.randomUUID()); cs.endText();
            }
            d.save(out);
            return out.toByteArray();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static byte[] png(String marker) {
        try {
            BufferedImage img = new BufferedImage(300, 400, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setColor(Color.WHITE); g.fillRect(0, 0, 300, 400);
            g.setColor(Color.BLACK); g.drawString("Bill " + marker + " " + UUID.randomUUID(), 10, 20);
            g.dispose();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static byte[] canned(byte[] bytes, String json) { CANNED.put(DocumentService.sha256(bytes), json); return bytes; }

    static String f(Object v, double c) {
        if (v == null) return "{\"value\":null,\"confidence\":0}";
        return "{\"value\":\"" + v + "\",\"confidence\":" + c + "}";
    }

    /** Builder for one extraction reply (agent.md shape incl. our_role / skip_reason). */
    static final class Inv {
        String kind = "TAX_INVOICE", supName, supG, supCountry = "India", recName, recG, no, date, currency = "INR";
        String taxable, cgst, sgst, igst, total, inrPrinted, role = "UNKNOWN", skip;
        double roleConf = 0.5;
        Inv kind(String k) { kind = k; return this; }
        Inv sup(String n, String g) { supName = n; supG = g; return this; }
        Inv supCountry(String c) { supCountry = c; return this; }
        Inv rec(String n, String g) { recName = n; recG = g; return this; }
        Inv no(String n) { no = n; return this; }
        Inv date(String d) { date = d; return this; }
        Inv cur(String c) { currency = c; return this; }
        Inv amounts(String taxable, String cgst, String sgst, String igst, String total) { this.taxable = taxable; this.cgst = cgst; this.sgst = sgst; this.igst = igst; this.total = total; return this; }
        Inv inr(String v) { inrPrinted = v; return this; }
        Inv role(String r, double c) { role = r; roleConf = c; return this; }
        Inv skip(String s) { skip = s; return this; }
        String json() {
            return """
                    {"document_kind":%s,"our_role":%s,"skip_reason":%s,
                     "supplier":{"name":%s,"gstin":%s,"country":%s},
                     "recipient":{"name":%s,"gstin":%s},
                     "invoice_no":%s,"invoice_date":%s,"currency":%s,"place_of_supply":{"value":null,"confidence":0},
                     "lines":[{"description":"Services","hsn_sac":"998314","gst_rate":"18","taxable_value":%s,"cgst":%s,"sgst":%s,"igst":%s,"confidence":0.95}],
                     "totals":{"taxable_value":%s,"cgst":%s,"sgst":%s,"igst":%s,"cess":{"value":null,"confidence":0},"total":%s},
                     "inr_total_printed":%s,"category_guess":{"value":null,"confidence":0},"notes":null}
                    """.formatted(f(kind, 0.97), f(role, roleConf), skip == null ? "null" : "\"" + skip + "\"",
                    f(supName, 0.97), f(supG, 0.97), f(supCountry, 0.9), f(recName, 0.97), f(recG, 0.97),
                    f(no, 0.98), f(date, 0.97), f(currency, 0.99),
                    q(taxable), q(cgst), q(sgst), q(igst),
                    f(taxable, 0.97), f(cgst, 0.97), f(sgst, 0.97), f(igst, 0.97), f(total, 0.97), f(inrPrinted, 0.95));
        }
        private static String q(String s) { return s == null ? "null" : "\"" + s + "\""; }
    }

    static Inv inv() { return new Inv(); }

    @SuppressWarnings("unchecked")
    static Map<String, Object> upload(TestRestTemplate rest, String period, Map<String, byte[]> files) {
        ResponseEntity<Map> r = uploadRaw(rest, period, files, "files");
        if (r.getStatusCode().value() != 200) throw new AssertionError("upload " + r.getStatusCode() + " " + r.getBody());
        return r.getBody();
    }

    @SuppressWarnings("rawtypes")
    static ResponseEntity<Map> uploadRaw(TestRestTemplate rest, String period, Map<String, byte[]> files, String field) {
        LinkedMultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        for (var e : files.entrySet()) form.add(field, new ByteArrayResource(e.getValue()) { @Override public String getFilename() { return e.getKey(); } });
        HttpHeaders hh = new HttpHeaders(); hh.setContentType(MediaType.MULTIPART_FORM_DATA);
        return rest.postForEntity("/api/gst-pack/" + period + "/upload", new HttpEntity<>(form, hh), Map.class);
    }

    @SuppressWarnings("unchecked")
    static void awaitBatch(TestRestTemplate rest, Object batchId) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            Map<String, Object> b = rest.getForObject("/api/batches/" + batchId, Map.class);
            if (Boolean.TRUE.equals(b.get("complete"))) { Thread.sleep(50); return; }
            Thread.sleep(100);
        }
        throw new AssertionError("batch " + batchId + " did not complete");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> month(TestRestTemplate rest, String period) { return rest.getForObject("/api/gst-pack/" + period, Map.class); }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(Map<String, Object> view, String key) { return (List<Map<String, Object>>) view.get(key); }

    static Map<String, Object> byInvoiceNo(Map<String, Object> view, String key, String no) {
        return list(view, key).stream().filter(i -> no.equals(i.get("invoiceNo"))).findFirst()
                .orElseThrow(() -> new AssertionError("no row " + no + " in " + key + ": " + list(view, key)));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> totals(Map<String, Object> view, String dir) { return (Map<String, Object>) ((Map<String, Object>) view.get("totals")).get(dir); }

    static long l(Object o) { return ((Number) o).longValue(); }
}
