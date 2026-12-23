package com.pdfedit.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;

/** A scan drawn quickly for the screen looks as PDFBox draws it, at every resolution the editor asks for. */
class ScreenRendererTest {

    @Test
    void aScanLooksTheSame() throws Exception {
        try (PDDocument doc = scan(1)) {
            // Half its size or more: drawn in one step, no difference to see.
            assertTrue(difference(doc, 150) < 2, "150 dpi: " + difference(doc, 150));
            assertTrue(difference(doc, 200) < 12, "200 dpi: " + difference(doc, 200));
            // Smaller, where one step would skip pixels, and at its own size: left to PDFBox.
            assertEquals(0, difference(doc, 96), "96 dpi");
            assertEquals(0, difference(doc, 300), "300 dpi");
        }
    }

    @Test
    void aBigPicturePlacedSmallIsLeftToPdfBox() throws Exception {
        // The picture takes a fifth of the page's width: 150 dpi of the page is far less than half of its pixels.
        try (PDDocument doc = scan(0.2f)) {
            assertEquals(0, difference(doc, 150));
        }
    }

    /** How far the two drawings are apart (root mean square of the grey levels). */
    private static double difference(PDDocument doc, float dpi) throws Exception {
        BufferedImage usual = new PDFRenderer(doc).renderImageWithDPI(0, dpi);
        BufferedImage quick = new ScreenRenderer(doc).renderImageWithDPI(0, dpi);
        assertEquals(usual.getWidth(), quick.getWidth());
        assertEquals(usual.getHeight(), quick.getHeight());
        double sum = 0;
        for (int y = 0; y < usual.getHeight(); y++) {
            for (int x = 0; x < usual.getWidth(); x++) {
                double d = (usual.getRGB(x, y) & 0xff) - (quick.getRGB(x, y) & 0xff);
                sum += d * d;
            }
        }
        return Math.sqrt(sum / usual.getWidth() / usual.getHeight());
    }

    /** A page of 4 x 5 inches with a 300 dpi picture of text, {@code share} of the page wide and high. */
    private static PDDocument scan(float share) throws Exception {
        BufferedImage image = new BufferedImage(1200, 1500, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 1200, 1500);
        g.setColor(Color.BLACK);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 42));
        for (int line = 0; line < 20; line++) {
            g.drawString("Scanned line " + line + " 1,234,567", 80, 120 + line * 66);
        }
        g.dispose();
        PDDocument doc = new PDDocument();
        PDPage page = new PDPage(new PDRectangle(288, 360));
        doc.addPage(page);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            cs.drawImage(LosslessFactory.createFromImage(doc, image), 0, 0, 288 * share, 360 * share);
        }
        return doc;
    }
}
