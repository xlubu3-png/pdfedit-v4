package com.pdfedit.text;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.util.Matrix;

import com.pdfedit.service.PdfSource;
import com.pdfedit.service.RenderLimits;

/**
 * Sets a scanned page straight: a sheet fed a little askew (0.25 - 5 degrees) is turned back, as {@link Deskew}
 * measures it. The page's drawing is turned, not its picture redrawn: the scan keeps its quality and size, and the
 * corners turned in from outside the page are paper (nothing is drawn there). Only a page that is a picture is
 * turned - a page with real text was made straight.
 */
public final class PageStraightener {

    /** The page is looked at this sharp to tell a photo and a slant seen in perspective: at 100 the slopes were off. */
    private static final float SEEN_DPI = 150;
    /** ... and made this sharp from that to measure how far a sheet was fed askew (Deskew takes about 1000 pixels). */
    private static final float ANGLE_DPI = 100;
    /** A page redrawn as a picture (laid flat, or cut off a desk) is at least this sharp: enough for 8-point print. */
    static final float MIN_REDRAWN_DPI = 200;
    /** ... and as sharp as its own picture up to this: a phone's 12 million pixels on A4 are about 345. */
    static final float MAX_REDRAWN_DPI = 400;
    /** A page with more letters of real text than this is not a scan. */
    private static final int MAX_TEXT = 20;

    private PageStraightener() {
    }

    /**
     * A page set straight, as a document of its own.
     *
     * @param degrees how far it was turned clockwise
     * @param turned  only turned a little, as a sheet fed askew: what was put on the page still sits where it was
     * @param cut     a photo cut off the desk it lay on
     * @param flat    a photo taken at a slant, laid flat
     */
    public record Straight(byte[] pdf, double degrees, boolean turned, boolean cut, boolean flat) {
    }

    /**
     * The scanned page (see {@link #isScan}) set straight; null when it is straight enough or its slant cannot be told.
     * The page is drawn once and everything told on that picture:
     * <ul>
     * <li>a photo of a sheet turned further than a scanner's slant, or lying on a desk ({@link PhotoSkew});</li>
     * <li>its lines sloping differently at the top and the bottom, as in a photo taken at a slant ({@link Dewarp});</li>
     * <li>a sheet fed a little askew ({@link Deskew}).</li>
     * </ul>
     * Where turning is enough the page's drawing is turned, its picture left as it is. Otherwise the page is drawn
     * again, as sharp as its own picture, and put in as one picture.
     */
    public static Straight straighten(PDDocument document, int pageIndex) throws IOException {
        PDFRenderer renderer = new PDFRenderer(document);
        BufferedImage seen = renderer.renderImageWithDPI(pageIndex, SEEN_DPI, ImageType.RGB);
        PDRectangle box = document.getPage(pageIndex).getCropBox();
        PhotoSkew.Plan photo = PhotoSkew.plan(seen);
        if (photo != null && photo.onDesk()) {
            float dpi = redrawnDpi(document, pageIndex);
            BufferedImage sharp = renderer.renderImageWithDPI(pageIndex, dpi, ImageType.RGB);
            BufferedImage sheet = PhotoSkew.apply(sharp, photo);
            if (sheet != sharp) {
                // What is left is told on the sheet and done to the same picture, so that it is compressed only once.
                BufferedImage view = scaled(sheet, SEEN_DPI / dpi);
                Dewarp.Plan plan = Dewarp.plan(view);
                double rest = plan != null ? 0 : angle(view);
                if (plan != null) {
                    sheet = laidFlat(sheet, plan, view);
                } else if (rest != 0) {
                    sheet = Deskew.turned(sheet, rest);
                }
                return new Straight(picturePage(sheet, sheet.getWidth() * 72f / dpi, sheet.getHeight() * 72f / dpi),
                        photo.angle() + rest, false, true, plan != null);
            }
        }
        double first = photo != null ? photo.angle() : 0;
        BufferedImage view = first == 0 ? seen : Deskew.turned(seen, first);
        Dewarp.Plan plan = Dewarp.plan(view);
        if (plan != null) {
            BufferedImage sharp = renderer.renderImageWithDPI(pageIndex, redrawnDpi(document, pageIndex), ImageType.RGB);
            BufferedImage flat = laidFlat(first == 0 ? sharp : Deskew.turned(sharp, first), plan, view);
            return new Straight(picturePage(flat, box.getWidth(), box.getHeight()), first, false, false, true);
        }
        double degrees = first + angle(view);
        return degrees == 0 ? null
                : new Straight(straightened(document, pageIndex, degrees), degrees, first == 0, false, false);
    }

    /** Degrees to turn the page, seen at {@link #SEEN_DPI}, clockwise to set it straight; 0 when it need not be. */
    private static double angle(BufferedImage view) {
        return Deskew.angle(scaled(view, ANGLE_DPI / SEEN_DPI));
    }

    private static BufferedImage laidFlat(BufferedImage sharp, Dewarp.Plan plan, BufferedImage view) {
        return Dewarp.apply(sharp, plan.scaled((double) sharp.getHeight() / view.getHeight(), sharp.getWidth()));
    }

    /** The picture made smaller, each pixel the average of those it stands for. */
    private static BufferedImage scaled(BufferedImage picture, double scale) {
        int w = Math.max(1, (int) Math.round(picture.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(picture.getHeight() * scale));
        BufferedImage from = picture;
        // Halved while more than twice too big: bilinear looks at four pixels only, and would skip the thin lines.
        while (from.getWidth() / 2 > w && from.getHeight() / 2 > h) {
            from = drawn(from, from.getWidth() / 2, from.getHeight() / 2);
        }
        return drawn(from, w, h);
    }

    private static BufferedImage drawn(BufferedImage picture, int w, int h) {
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(picture, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    /** How sharp to draw the page again: as sharp as the largest picture on it, within the limits. */
    static float redrawnDpi(PDDocument document, int pageIndex) throws IOException {
        PDPage page = document.getPage(pageIndex);
        PDRectangle box = page.getCropBox();
        double area = Math.max(1, (double) box.getWidth() * box.getHeight());
        float own = (float) (Math.sqrt(mostPixels(page.getResources(), 0) / area) * 72);
        return RenderLimits.cappedDpi(box, Math.max(MIN_REDRAWN_DPI, Math.min(MAX_REDRAWN_DPI, own)));
    }

    /** The pixels of the largest picture among the resources, those of the forms they draw included. */
    private static long mostPixels(PDResources resources, int depth) throws IOException {
        long most = 0;
        if (resources == null || depth > 3) {
            return most;
        }
        for (COSName name : resources.getXObjectNames()) {
            PDXObject object = resources.getXObject(name);
            if (object instanceof PDImageXObject image) {
                most = Math.max(most, (long) image.getWidth() * image.getHeight());
            } else if (object instanceof PDFormXObject form) {
                most = Math.max(most, mostPixels(form.getResources(), depth + 1));
            }
        }
        return most;
    }

    /** A document of one page, {@code width} by {@code height} points, that is the picture. */
    private static byte[] picturePage(BufferedImage picture, float width, float height) throws IOException {
        try (PDDocument copy = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage(new PDRectangle(width, height));
            copy.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(copy, page)) {
                cs.drawImage(JPEGFactory.createFromImage(copy, picture, 0.9f), 0, 0, width, height);
            }
            copy.save(out);
            return out.toByteArray();
        }
    }

    /**
     * The page as a document of its own, shown turned clockwise by {@code quarter} (0, 90, 180, 270) - a /Rotate,
     * which an uploaded document has baked into its drawing (PageRotationBaker) before it is edited.
     */
    public static byte[] quarterTurned(byte[] pdf, int pageIndex, int quarter) throws IOException {
        return quarterTurned(PdfSource.of(pdf), pageIndex, quarter);
    }

    public static byte[] quarterTurned(PdfSource pdf, int pageIndex, int quarter) throws IOException {
        try (PDDocument source = pdf.open();
                PDDocument copy = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = copy.importPage(source.getPage(pageIndex));
            page.setRotation(((page.getRotation() + quarter) % 360 + 360) % 360);
            copy.save(out);
            return out.toByteArray();
        }
    }

    /** The page as a document of its own, turned clockwise by {@code degrees} about its middle. */
    private static byte[] straightened(PDDocument source, int pageIndex, double degrees) throws IOException {
        try (PDDocument copy = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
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
