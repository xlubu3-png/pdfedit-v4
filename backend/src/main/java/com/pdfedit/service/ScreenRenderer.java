package com.pdfedit.service;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.io.IOException;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.rendering.PageDrawer;
import org.apache.pdfbox.rendering.PageDrawerParameters;
import org.apache.pdfbox.util.Matrix;

/**
 * Draws pages for the screen. A picture made up to half its size (a 300 dpi scan at 150 dpi or more) is drawn in one
 * step, every pixel of it still counted; PDFBox shrinks it apart from the page, which took half of a scanned page's
 * time and looks the same. A picture made smaller than that is left to PDFBox: in one step pixels would be skipped and
 * letters come out ragged.
 */
final class ScreenRenderer extends PDFRenderer {

    /** How many of a picture's pixels may go into one of the page's, across and down (a little over for rounding). */
    private static final double MOST_SHRUNK = 2.02;

    ScreenRenderer(PDDocument document) {
        super(document);
    }

    @Override
    protected PageDrawer createPageDrawer(PageDrawerParameters parameters) throws IOException {
        return new Drawer(parameters);
    }

    private static final class Drawer extends PageDrawer {

        Drawer(PageDrawerParameters parameters) throws IOException {
            super(parameters);
        }

        @Override
        public void drawImage(PDImage image) throws IOException {
            Graphics2D g = getGraphics();
            Object usual = g.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
            if (!oneStep(image, g.getTransform())) {
                super.drawImage(image);
                return;
            }
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            try {
                super.drawImage(image);
            } finally {
                if (usual != null) {
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, usual);
                }
            }
        }

        private boolean oneStep(PDImage image, AffineTransform page) {
            if (image.isStencil()) {
                return false;
            }
            Matrix place = getGraphicsState().getCurrentTransformationMatrix();
            AffineTransform on = new AffineTransform(page);
            on.concatenate(place.createAffineTransform());
            double across = image.getWidth() / Math.hypot(on.getScaleX(), on.getShearY());
            double down = image.getHeight() / Math.hypot(on.getShearX(), on.getScaleY());
            return across > 1 && down > 1 && across <= MOST_SHRUNK && down <= MOST_SHRUNK;
        }
    }
}
