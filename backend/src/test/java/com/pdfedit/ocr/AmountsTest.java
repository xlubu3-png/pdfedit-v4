package com.pdfedit.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;

import org.junit.jupiter.api.Test;

/** Amounts: digits lost where the separators show it are read again, and a △ or ▲ before them is kept. */
class AmountsTest {

    @Test
    void separatorsOutOfPlaceAreSeen() {
        for (String wrong : new String[] {"37,369,00", "302543,00", "102,260,,00", "3,600,00원", "4,891.690", "4.891.690", "-1,00"}) {
            assertThat(Amounts.misgrouped(wrong)).as(wrong).isTrue();
        }
        for (String right : new String[] {"1,234", "12,000,000원", "1,234.56", "-3,000", "2026", "12.5", "2026.12.22", "1.234",
                "6,805 2,295", "가격 1,00"}) {
            assertThat(Amounts.misgrouped(right)).as(right).isFalse();
        }
    }

    @Test
    void aNumberReadAgainMayOnlyHaveDigitsRepeated() {
        assertThat(Amounts.regrouped("37,369,00", "37,369,000")).isEqualTo("37,369,000");
        assertThat(Amounts.regrouped("3,600,00원", "3,600,000")).isEqualTo("3,600,000원");
        assertThat(Amounts.regrouped("4,891.690", "4,891,690")).isEqualTo("4,891,690");
        // Another digit, one changed, one gone, or separators still wrong.
        assertThat(Amounts.regrouped("37,369,00", "37,369,001")).isNull();
        assertThat(Amounts.regrouped("37,369,00", "31,369,000")).isNull();
        assertThat(Amounts.regrouped("37,369,00", "37,360")).isNull();
        assertThat(Amounts.regrouped("37,369,00", "37,369,00")).isNull();
        // Two numbers of one digit: looked at again, and left as they are.
        assertThat(Amounts.regrouped("1,2호기", "1,2호기")).isNull();
    }

    @Test
    void whatIsReadAsHangulOrANameIsNoMark() {
        assertThat(Amounts.followsMark("50,000", "50,000")).isTrue();
        assertThat(Amounts.followsMark("415,000,000", "15,000,000")).isTrue();
        assertThat(Amounts.followsMark("A2,540,000", "2,540,000")).isTrue();
        assertThat(Amounts.followsMark("A4 용지", "4 용지")).isFalse();
        assertThat(Amounts.followsMark("소1층", "1층")).isFalse();
        assertThat(Amounts.followsMark("A-101호", "-101호")).isFalse();
    }

    private static BufferedImage paper(int w, int h) {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.dispose();
        return image;
    }

    private static Graphics2D pen(BufferedImage image) {
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(Color.BLACK);
        g.setStroke(new BasicStroke(2));
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 30));
        return g;
    }

    /** An amount with its mark drawn as a shape (not every font has them), its baseline at {@code y}. */
    private static void amount(Graphics2D g, int x, int y, boolean filled, String number) {
        Polygon mark = new Polygon(new int[] {x, x + 22, x + 11}, new int[] {y, y, y - 20}, 3);
        if (filled) {
            g.fillPolygon(mark);
        }
        g.drawPolygon(mark);
        g.drawString(number, x + 27, y);
    }

    @Test
    void aTriangleIsToldFromLettersAndDigits() {
        for (boolean filled : new boolean[] {false, true}) {
            BufferedImage line = paper(220, 44);
            Graphics2D g = pen(line);
            amount(g, 8, 33, filled, "15,000,000");
            g.dispose();
            Amounts.Triangle mark = Amounts.leadingTriangle(line);
            assertThat(mark).isNotNull();
            assertThat(mark.mark()).isEqualTo(filled ? '▲' : '△');
            assertThat(mark.x1()).isBetween(28, 33);
        }
        for (String text : new String[] {"A4 1,000", "4,000", "1,000", "2,000", "7,000", "44,000", "V1 000", "(1) 000"}) {
            BufferedImage line = paper(220, 44);
            Graphics2D g = pen(line);
            g.drawString(text, 8, 33);
            g.dispose();
            assertThat(Amounts.leadingTriangle(line)).as(text).isNull();
        }
    }

    @Test
    void theReaderKeepsTheMarks() throws Exception {
        BufferedImage page = paper(900, 500);
        Graphics2D g = pen(page);
        amount(g, 100, 100, false, "1,500,000");
        amount(g, 100, 200, true, "15,000,000");
        g.drawString("3,250,000", 127, 300);
        g.drawString("A4 80g", 100, 400);
        g.dispose();
        try (OcrEngine engine = OcrEngine.load()) {
            assertThat(engine.read(page, false).lines()).extracting(l -> l.text().replace(" ", ""))
                    .containsExactlyInAnyOrder("△1,500,000", "▲15,000,000", "3,250,000", "A480g");
        }
    }
}
