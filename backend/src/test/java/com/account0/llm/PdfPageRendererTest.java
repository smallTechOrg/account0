package com.account0.llm;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import static org.assertj.core.api.Assertions.*;

class PdfPageRendererTest {
    final PdfPageRenderer renderer = new PdfPageRenderer();

    /** A born-digital A4 PDF with {@code pages} pages, each printing "Page n: text". */
    static byte[] pdf(int pages, String text) throws Exception { return pdf(pages, text, PDRectangle.A4); }

    static byte[] pdf(int pages, String text, PDRectangle size) throws Exception {
        try (PDDocument d = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int i = 1; i <= pages; i++) {
                PDPage p = new PDPage(size);
                d.addPage(p);
                try (PDPageContentStream cs = new PDPageContentStream(d, p)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.newLineAtOffset(50, size.getHeight() - 80);
                    cs.showText("Page " + i + ": " + text);
                    cs.endText();
                }
            }
            d.save(out);
            return out.toByteArray();
        }
    }

    static BufferedImage img(byte[] png) throws Exception { return ImageIO.read(new ByteArrayInputStream(png)); }

    @Test void rendersA4At150DpiWithTextLayer() throws Exception {
        PdfPageRenderer.Rendered r = renderer.render(pdf(2, "GSTIN 29ABCDE1234F1Z5 Total 11,800.00"), 150, 8);
        assertThat(r.totalPages()).isEqualTo(2);
        assertThat(r.pngPages()).hasSize(2);
        BufferedImage p1 = img(r.pngPages().get(0));
        assertThat(p1.getWidth()).isEqualTo(1240);   // 595pt * 150/72
        assertThat(p1.getHeight()).isEqualTo(1753);  // 841.89pt * 150/72, floored by PDFBox
        assertThat(r.text()).contains("--- page 1 ---").contains("--- page 2 ---")
                .contains("Page 1: GSTIN 29ABCDE1234F1Z5 Total 11,800.00");
    }

    @Test void reRenderAt110DpiIsSmaller() throws Exception {
        PdfPageRenderer.Rendered r = renderer.render(pdf(1, "x"), PdfPageRenderer.REDUCED_DPI, 8);
        assertThat(img(r.pngPages().get(0)).getWidth()).isEqualTo(909); // 595pt * 110/72
    }

    @Test void longSideCappedAt2000Px() throws Exception {
        PdfPageRenderer.Rendered r = renderer.render(pdf(1, "big", PDRectangle.A3), 150, 8); // 842x1191pt → 2481 px tall at 150 DPI
        BufferedImage p = img(r.pngPages().get(0));
        assertThat(Math.max(p.getWidth(), p.getHeight())).isLessThanOrEqualTo(2000).isGreaterThanOrEqualTo(1999);
    }

    @Test void pageCapLimitsImagesButReportsTotal() throws Exception {
        PdfPageRenderer.Rendered r = renderer.render(pdf(10, "p"), 150, 8);
        assertThat(r.pngPages()).hasSize(8);
        assertThat(r.totalPages()).isEqualTo(10);
    }

    @Test void textLayerCappedAt30000Chars() throws Exception {
        String line = "1234567890".repeat(9); // 90 chars fits on one line
        try (PDDocument d = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int i = 0; i < 12; i++) {
                PDPage p = new PDPage(PDRectangle.A4); d.addPage(p);
                try (PDPageContentStream cs = new PDPageContentStream(d, p)) {
                    cs.beginText(); cs.setFont(new PDType1Font(Standard14Fonts.FontName.COURIER), 6);
                    cs.newLineAtOffset(20, 820); cs.setLeading(7);
                    for (int l = 0; l < 110; l++) { cs.showText(line); cs.newLine(); }
                    cs.endText();
                }
            }
            d.save(out);
            PdfPageRenderer.Rendered r = renderer.render(out.toByteArray(), 72, 1);
            assertThat(r.text().length()).isEqualTo(PdfPageRenderer.MAX_TEXT_CHARS);
        }
    }

    @Test void scannedPdfHasEmptyTextLayer() throws Exception {
        try (PDDocument d = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            d.addPage(new PDPage(PDRectangle.A4));
            d.save(out);
            PdfPageRenderer.Rendered r = renderer.render(out.toByteArray(), 150, 8);
            assertThat(r.pngPages()).hasSize(1);
            assertThat(r.text()).isEmpty();
        }
    }

    @Test void emptyOrGarbageInputIsLlmException() {
        assertThatThrownBy(() -> renderer.render(new byte[0], 150, 8)).isInstanceOf(LlmException.class);
        assertThatThrownBy(() -> renderer.render("%PDF-garbage".getBytes(), 150, 8))
                .isInstanceOf(LlmException.class).hasMessageContaining("could not read PDF");
    }
}
