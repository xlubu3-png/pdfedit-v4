package com.pdfedit.text;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.util.Matrix;

/**
 * Sets a scanned page straight: a sheet fed a little askew (0.25 - 5 degrees) is turned back, as {@link Deskew}
 * measures it. The page's drawing is turned, not its picture redrawn: the scan keeps its quality and size, and the
 * corners turned in from outside the page are paper (nothing is drawn there). Only a page that is a picture is
 * turned - a page with real text was made straight.
 */
public final class PageStraightener {

    /** The page is looked at this sharp to measure it (Deskew works on about 1000 pixels anyway). */
    private static final float DPI = 100;
    /** A page with more letters of real text than this is not a scan. */
    private static final int MAX_TEXT = 20;

    private PageStraightener() {
    }

    /**
     * Degrees to turn the page clockwise (as it is seen) to set it straight; 0 when it is straight enough, its slant
     * cannot be told, or it is not a scan.
     */
    public static double angle(PDDocument document, int pageIndex) throws IOException {
        if (!isScan(document, pageIndex)) {
            return 0;
        }
        BufferedImage seen = new PDFRenderer(document).renderImageWithDPI(pageIndex, DPI, ImageType.GRAY);
        return Deskew.angle(seen);
    }

    /** A page laid flat is drawn again this sharp (enough to read 8-point print). */
    private static final float FLAT_DPI = 200;
    /** ... and is told on the page drawn this sharp: at 100 dpi the bands' slopes were off by half a degree. */
    private static final float PLAN_DPI = 150;

    /**
     * The page as a document of its own laid flat, when it is a scan or photo taken at a slant - its lines sloping
     * differently at the top and the bottom, which turning cannot set straight (see {@link Dewarp}); null when it is
     * not. Told on the page drawn small; then drawn {@link #FLAT_DPI} sharp, laid flat, and put in as a picture the
     * size of the page.
     */
    public static byte[] flattened(byte[] pdf, int pageIndex) throws IOException {
        try (PDDocument source = Loader.loadPDF(pdf)) {
            if (!isScan(source, pageIndex)) {
                return null;
            }
            PDFRenderer renderer = new PDFRenderer(source);
            BufferedImage seen = renderer.renderImageWithDPI(pageIndex, PLAN_DPI, ImageType.RGB);
            Dewarp.Plan plan = Dewarp.plan(seen);
            if (plan == null) {
                return null;
            }
            float dpi = com.pdfedit.service.RenderLimits.cappedDpi(source.getPage(pageIndex).getCropBox(), FLAT_DPI);
            BufferedImage sharp = renderer.renderImageWithDPI(pageIndex, dpi, ImageType.RGB);
            BufferedImage flat = Dewarp.apply(sharp, plan.scaled((double) sharp.getHeight() / seen.getHeight(), sharp.getWidth()));
            PDRectangle box = source.getPage(pageIndex).getCropBox();
            try (PDDocument copy = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                PDPage page = new PDPage(new PDRectangle(box.getWidth(), box.getHeight()));
                copy.addPage(page);
                try (org.apache.pdfbox.pdmodel.PDPageContentStream cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(copy, page)) {
                    cs.drawImage(org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory.createFromImage(copy, flat, 0.9f),
                            0, 0, box.getWidth(), box.getHeight());
                }
                copy.save(out);
                return out.toByteArray();
            }
        }
    }

    /** A photo set straight on its page: the page as a document of its own, and how far it was turned. */
    public record Photo(byte[] pdf, double degrees, boolean cut) {
    }

    /**
     * The page set straight as a photo of a sheet (see {@link PhotoSkew}), when it is a scan and needs that; null
     * when it does not. Turned beyond a scanner's slant on white paper, the page's drawing is turned (as
     * {@link #straightened}); a photo lying on a desk is drawn {@link #FLAT_DPI} sharp, turned, cut to its writing
     * and put in as a picture on a page of its size at that sharpness.
     */
    public static Photo photo(byte[] pdf, int pageIndex) throws IOException {
        try (PDDocument source = Loader.loadPDF(pdf)) {
            if (!isScan(source, pageIndex)) {
                return null;
            }
            PDFRenderer renderer = new PDFRenderer(source);
            BufferedImage seen = renderer.renderImageWithDPI(pageIndex, PLAN_DPI, ImageType.RGB);
            PhotoSkew.Plan plan = PhotoSkew.plan(seen);
            if (plan == null) {
                return null;
            }
            if (!plan.onDesk()) {
                return new Photo(straightened(pdf, pageIndex, plan.angle()), plan.angle(), false);
            }
            float dpi = com.pdfedit.service.RenderLimits.cappedDpi(source.getPage(pageIndex).getCropBox(), FLAT_DPI);
            BufferedImage sharp = renderer.renderImageWithDPI(pageIndex, dpi, ImageType.RGB);
            BufferedImage straight = PhotoSkew.apply(sharp, plan);
            if (straight == sharp) {
                return null;
            }
            try (PDDocument copy = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                float width = straight.getWidth() * 72f / dpi;
                float height = straight.getHeight() * 72f / dpi;
                PDPage page = new PDPage(new PDRectangle(width, height));
                copy.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(copy, page)) {
                    cs.drawImage(org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory.createFromImage(copy, straight, 0.9f),
                            0, 0, width, height);
                }
                copy.save(out);
                return new Photo(out.toByteArray(), plan.angle(), true);
            }
        }
    }

    /**
     * The page as a document of its own, shown turned clockwise by {@code quarter} (0, 90, 180, 270) - a /Rotate,
     * which an uploaded document has baked into its drawing (PageRotationBaker) before it is edited.
     */
    public static byte[] quarterTurned(byte[] pdf, int pageIndex, int quarter) throws IOException {
        try (PDDocument source = Loader.loadPDF(pdf);
                PDDocument copy = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = copy.importPage(source.getPage(pageIndex));
            page.setRotation(((page.getRotation() + quarter) % 360 + 360) % 360);
            copy.save(out);
            return out.toByteArray();
        }
    }

    /** The page as a document of its own, turned clockwise by {@code degrees} about its middle. */
    public static byte[] straightened(byte[] pdf, int pageIndex, double degrees) throws IOException {
        try (PDDocument source = Loader.loadPDF(pdf);
                PDDocument copy = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = copy.importPage(source.getPage(pageIndex));
            turn(copy, page, degrees);
            copy.save(out);
            return out.toByteArray();
        }
    }

    /**
     * Turns what the page draws by {@code degrees} clockwise, as it is seen, about the middle of its visible area.
     * A page shown turned (/Rotate) is seen turned, so the drawing is turned the same way in its own space.
     */
    static void turn(PDDocument document, PDPage page, double degrees) throws IOException {
        PDRectangle box = page.getCropBox();
        double cx = box.getLowerLeftX() + box.getWidth() / 2;
        double cy = box.getLowerLeftY() + box.getHeight() / 2;
        // PDF space has y up: clockwise as seen is a negative angle there. /Rotate turns the whole page clockwise,
        // which does not change the sense of a turn within it.
        double radians = -Math.toRadians(degrees);
        Matrix turn = Matrix.getTranslateInstance((float) cx, (float) cy);
        turn.concatenate(Matrix.getRotateInstance(radians, 0, 0));
        turn.concatenate(Matrix.getTranslateInstance((float) -cx, (float) -cy));
        try (PDPageContentStream before = new PDPageContentStream(document, page,
                PDPageContentStream.AppendMode.PREPEND, true)) {
            before.saveGraphicsState();
            before.transform(turn);
        }
        try (PDPageContentStream after = new PDPageContentStream(document, page,
                PDPageContentStream.AppendMode.APPEND, true)) {
            after.restoreGraphicsState();
        }
    }

    /** Whether the page is a scan: a picture, with next to no real text. */
    public static boolean isScan(PDDocument document, int pageIndex) throws IOException {
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setStartPage(pageIndex + 1);
        stripper.setEndPage(pageIndex + 1);
        return stripper.getText(document).replaceAll("\\s", "").length() <= MAX_TEXT;
    }
}
