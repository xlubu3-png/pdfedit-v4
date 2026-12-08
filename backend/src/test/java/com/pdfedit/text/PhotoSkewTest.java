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
        // Cut to the writing: far smaller than the canvas the turn needed.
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
}
