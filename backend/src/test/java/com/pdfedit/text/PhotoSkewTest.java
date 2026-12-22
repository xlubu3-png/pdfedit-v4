package com.pdfedit.text;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;

import org.junit.jupiter.api.Test;

/** A photo of a sheet held at a slant, or lying on a desk, is set straight; a white scan is left to Deskew. */
class PhotoSkewTest {

    /**
     * A receipt photographed turned {@code degrees} anticlockwise (as seen), on a desk of the shade {@code desk}
     * (255: the sheet fills a white picture).
     */
    static BufferedImage receipt(double degrees, int desk) {
        BufferedImage picture = new BufferedImage(1000, 1300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = picture.createGraphics();
        g.setColor(new Color(desk, desk, desk));
        g.fillRect(0, 0, 1000, 1300);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setTransform(AffineTransform.getRotateInstance(Math.toRadians(-degrees), 500, 650));
        if (desk < 255) {
            g.setColor(new Color(236, 234, 228));
            g.fillRect(260, 230, 480, 840);
        }
        g.setColor(new Color(35, 35, 35));
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 20));
        for (int r = 0; r < 22; r++) {
            g.drawString("품목 " + r + " 커피 아메리카노", 280, 280 + r * 36);
            g.drawString((r + 1) * 1500 + "원", 620, 280 + r * 36);
        }
        g.dispose();
        return picture;
    }

    @Test
    void turnsAReceiptHeldFifteenDegreesAndCutsItOffTheDesk() {
        BufferedImage photo = receipt(15, 60);

        PhotoSkew.Plan plan = PhotoSkew.plan(photo);

        assertThat(plan).isNotNull();
        assertThat(plan.onDesk()).isTrue();
        assertThat(plan.angle()).isCloseTo(15, within(0.5));
        BufferedImage straight = PhotoSkew.apply(photo, plan);
        // Cut to the sheet: far smaller than the canvas the turn needed.
        assertThat(straight.getWidth()).isLessThan(700);
        assertThat(straight.getHeight()).isLessThan(1100);
        // Set straight, Deskew finds nothing more to turn.
        assertThat(Math.abs(Deskew.estimate(straight).angle())).isLessThan(0.5);
    }

    @Test
    void turnsAWhiteScanTurnedBeyondAScannersSlant() {
        PhotoSkew.Plan plan = PhotoSkew.plan(receipt(-12, 255));

        assertThat(plan).isNotNull();
        assertThat(plan.onDesk()).isFalse();
        assertThat(plan.angle()).isCloseTo(-12, within(0.5));
    }

    @Test
    void leavesASlightSlantOnWhitePaperToDeskew() {
        assertThat(PhotoSkew.plan(receipt(3, 255))).isNull();
        assertThat(PhotoSkew.plan(receipt(0, 255))).isNull();
    }

    @Test
    void tellsASlightSlantOnADarkDesk() {
        PhotoSkew.Plan plan = PhotoSkew.plan(receipt(4, 70));

        assertThat(plan).isNotNull();
        assertThat(plan.onDesk()).isTrue();
        assertThat(plan.angle()).isCloseTo(4, within(0.5));
    }

    @Test
    void aScannersBlackEdgeOnOneSideIsNoDesk() {
        BufferedImage scan = receipt(0, 255);
        Graphics2D g = scan.createGraphics();
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, 60, 1300);
        g.dispose();

        assertThat(PhotoSkew.onDesk(scan)).isFalse();
        assertThat(PhotoSkew.plan(scan)).isNull();
    }

    @Test
    void leavesAPageOnItsSideToTheWayUpReading() {
        assertThat(PhotoSkew.plan(receipt(90, 255))).isNull();
    }

    /** A form (its frame far wider than its writing) on a desk, turned {@code degrees} anticlockwise. */
    private static BufferedImage form(double degrees) {
        BufferedImage picture = new BufferedImage(1240, 1754, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = picture.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(60, 60, 60));
        g.fillRect(0, 0, 1240, 1754);
        g.setTransform(AffineTransform.getRotateInstance(Math.toRadians(-degrees), 620, 877));
        g.setColor(new Color(235, 233, 228));
        g.fillRect(220, 300, 800, 1130);
        g.setColor(new Color(30, 30, 30));
        g.setStroke(new java.awt.BasicStroke(3));
        g.drawRect(260, 340, 720, 1050);
        for (int y = 460; y < 1390; y += 40) {
            g.drawLine(260, y, 980, y);
        }
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 22));
        for (int r = 0; r < 12; r++) {
            g.drawString("항목 " + r + " 내용 확인 바랍니다", 420, 490 + r * 40);
        }
        g.dispose();
        return picture;
    }

    @Test
    void keepsTheWholeSheetNotOnlyItsWriting() {
        for (double degrees : new double[] {0, 12}) {
            BufferedImage photo = form(degrees);

            BufferedImage straight = PhotoSkew.apply(photo, PhotoSkew.plan(photo));

            // The sheet is 800 x 1130 (its writing alone about 260 x 470), a strip of desk left round it.
            assertThat(straight.getWidth()).as("width at %s", degrees).isBetween(800, 920);
            assertThat(straight.getHeight()).as("height at %s", degrees).isBetween(1130, 1250);
        }
    }

    @Test
    void leavesADarkScreenshotWhole() {
        BufferedImage screen = new BufferedImage(1600, 900, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = screen.createGraphics();
        g.setColor(new Color(30, 30, 30));
        g.fillRect(0, 0, 1600, 900);
        g.setColor(new Color(220, 220, 220));
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 24));
        for (int r = 0; r < 14; r++) {
            g.drawString("화면 캡처 " + r + " dark mode text line", 100, 150 + r * 40);
        }
        g.dispose();

        assertThat(PhotoSkew.plan(screen)).isNull();
    }
}
