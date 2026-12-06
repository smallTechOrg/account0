package com.account0.llm;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * router0 accepts only text and image_url parts, so a PDF goes to the model as PNG page images (layout, scans)
 * plus its text layer (exact digits for born-digital PDFs). Limits: {@link #DEFAULT_DPI} (re-render at
 * {@link #REDUCED_DPI} after a 413), long side ≤ {@link #MAX_LONG_SIDE_PX}, at most {@code maxPages} pages,
 * text ≤ {@link #MAX_TEXT_CHARS} characters in total.
 */
@Component
public class PdfPageRenderer {
    public static final float DEFAULT_DPI = 150f;
    public static final float REDUCED_DPI = 110f;
    public static final int MAX_LONG_SIDE_PX = 2000;
    public static final int MAX_TEXT_CHARS = 30_000;

    /** @param pngPages rendered pages (first {@code maxPages}); {@code totalPages} = pages in the PDF. */
    public record Rendered(List<byte[]> pngPages, String text, int totalPages, float dpi) {}

    public Rendered render(byte[] pdf, float dpi, int maxPages) throws LlmException {
        if (pdf == null || pdf.length == 0) throw new LlmException("PDF is empty");
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            int total = doc.getNumberOfPages();
            if (total == 0) throw new LlmException("PDF has no pages");
            int n = Math.min(total, Math.max(1, maxPages));
            PDFRenderer renderer = new PDFRenderer(doc);
            List<byte[]> pages = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                PDPage page = doc.getPage(i);
                PDRectangle box = page.getCropBox();
                boolean rotated = page.getRotation() % 180 != 0;
                float wPt = rotated ? box.getHeight() : box.getWidth();
                float hPt = rotated ? box.getWidth() : box.getHeight();
                float scale = dpi / 72f;
                float longPt = Math.max(wPt, hPt);
                if (longPt * scale > MAX_LONG_SIDE_PX) scale = MAX_LONG_SIDE_PX / longPt;
                BufferedImage img = renderer.renderImage(i, scale, ImageType.RGB);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ImageIO.write(img, "png", out);
                pages.add(out.toByteArray());
            }
            return new Rendered(pages, textLayer(doc, total), total, dpi);
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException("could not read PDF: " + e.getMessage(), e);
        }
    }

    private static String textLayer(PDDocument doc, int total) throws java.io.IOException {
        PDFTextStripper stripper = new PDFTextStripper();
        StringBuilder sb = new StringBuilder();
        for (int p = 1; p <= total && sb.length() < MAX_TEXT_CHARS; p++) {
            stripper.setStartPage(p);
            stripper.setEndPage(p);
            String t = stripper.getText(doc).strip();
            if (t.isEmpty()) continue;
            sb.append("--- page ").append(p).append(" ---\n").append(t).append('\n');
        }
        return sb.length() > MAX_TEXT_CHARS ? sb.substring(0, MAX_TEXT_CHARS) : sb.toString();
    }
}
