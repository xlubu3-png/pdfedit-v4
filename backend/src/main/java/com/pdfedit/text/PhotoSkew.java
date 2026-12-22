package com.pdfedit.text;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.util.Arrays;

/**
 * A photo of a sheet taken in the hand: turned further than a scanner feeds a sheet askew (a receipt at 8, 15, 30
 * degrees), or lying on a dark desk. {@link Deskew} looks only 5 degrees either way and counts as ink whatever is
 * darker than one shade, so a dark desk is all ink to it and it cannot tell even a 5-degree slant.
 * <p>
 * Here ink is what is clearly darker than the picture round it (so the shade of the paper and the light on it do not
 * matter), long blobs (the paper's edge against the desk, long rules, a pattern on the desk) are left out - letters
 * are small - and the lines' way is looked for all the way round, -90 to 90 degrees. A slant within Deskew's range is
 * left to it, and a page lying on its side (about 90) to the way-up reading; only a slant beyond it, or one Deskew
 * could not tell on a desk, is turned. A photo on a desk is then cut to its sheet: never to the writing alone, which
 * left a form's borders and its empty columns out.
 * <p>
 * After kordoc's ocr/deskew.ts {@code straightenPhoto} (4.25.34; MIT, Copyright (c) 2026 chrisryugj).
 */
public final class PhotoSkew {

    /** The picture is looked at with its long side about this many pixels. */
    private static final int LONG = 640;
    /** Fewer ink points than this is too little to tell anything from. */
    private static final int MIN_POINTS = 300;
    /** The slant's peaks must be this much sharper than none ... */
    private static final double MIN_GAIN = 1.2;
    /** ... or this much, with 8 lines or more (a receipt lying at 94 degrees: 19 lines, 1.18). */
    private static final double MIN_GAIN_MANY = 1.1;
    private static final int MIN_LINES = 4;
    /** A slant well beyond Deskew's range must peak this much sharper than the best within it. */
    private static final double BEYOND_GAIN = 1.05;
    /** A slant this near 90 degrees is a page on its side: the way-up reading turns it. */
    private static final double QUARTER_TOL = 1.5;
    /** A row with less ink than this share of the fullest is a gap between lines (counting lines). */
    private static final double LINE_SHARE = 0.05;
    /** A side of the picture darker than this (0 - 255, on average) is desk, not paper. */
    private static final int DESK = 150;
    /** At least this many of the four sides must be desk: a scanner leaves a black edge on one side or two. */
    private static final int DESK_SIDES = 3;
    /** The sheet is a bright patch at least this share of the picture (a dark screenshot has only bright letters) ... */
    private static final double SHEET_MIN_AREA = 0.1;
    /** ... that fills at least this share of its box, set straight. */
    private static final double SHEET_MIN_FILL = 0.6;
    /** The sheet must fill less than this share of the picture for it to be cut out. */
    private static final double CROP_MAX_AREA = 0.7;

    private PhotoSkew() {
    }

    /**
     * What to do with a photo: turn it clockwise by {@code angle} (0: not at all) on a canvas wide enough to keep its
     * corners, then, when it lies on a desk, cut it to its sheet.
     */
    public record Plan(double angle, boolean onDesk) {
    }

    /** How the picture should be set straight as a photo; null when that is not needed (Deskew does the rest). */
    public static Plan plan(BufferedImage image) {
        Wide w = wide(image);
        double a = Math.abs(w.angle);
        boolean turn = w.gain >= (w.lines >= 8 ? MIN_GAIN_MANY : MIN_GAIN) && w.lines >= MIN_LINES && a >= 1;
        if (turn && Math.abs(a - 90) <= QUARTER_TOL) {
            turn = false;
        }
        // Far beyond the range the slant must beat the best within it clearly; at its edge (5 or so) they are alike.
        if (turn && a > Deskew.MAX_DEGREES + 1 && w.gainNear < BEYOND_GAIN) {
            turn = false;
        }
        double tilt = turn ? w.angle : 0;
        boolean onDesk = onDesk(image) && sheet(image, tilt) != null;
        // Within the range only on a desk: a white scan is Deskew's (a two-column exam page was turned 1.06 degrees).
        if (turn && a <= Deskew.MAX_DEGREES && !onDesk) {
            turn = false;
        }
        if (turn) {
            Deskew.Estimate old = Deskew.estimate(image);
            double diff = Math.abs(((w.angle - old.angle()) % 180 + 180) % 180);
            boolean perpendicular = Math.abs(diff - 90) < 15;
            // On a white scan a sure slant within the range with this one across it: this one is the columns'
            // way (a page of tables has more column bands than line bands), and the page would be laid on its side.
            if (!onDesk && old.sure() && perpendicular) {
                turn = false;
            }
            if (onDesk && a <= Deskew.MAX_DEGREES && Math.abs(old.angle() - w.angle) < 0.5 && old.sure()) {
                turn = false;
            }
        }
        if (!turn && !onDesk) {
            return null;
        }
        return new Plan(turn ? Math.round(w.angle * 100) / 100.0 : 0, onDesk);
    }

    /** The photo set straight as {@code plan} says: turned, and on a desk cut to its sheet. */
    public static BufferedImage apply(BufferedImage image, Plan plan) {
        BufferedImage turned = plan.angle() == 0 ? image : turnedWhole(image, plan.angle());
        if (!plan.onDesk()) {
            return turned;
        }
        Rectangle crop = crop(image, plan.angle(), turned.getWidth(), turned.getHeight());
        if (crop == null) {
            return turned;
        }
        BufferedImage out = new BufferedImage(crop.width, crop.height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(turned, -crop.x, -crop.y, null);
        g.dispose();
        return out;
    }

    /** The lines' way found all the way round. */
    record Wide(double angle, double gain, double gainNear, int lines) {
    }

    /** Ink points (in the picture looked at small, about its middle) and how many pixels each stands for. */
    private record Ink(double[] xs, double[] ys, int n, int step, int w, int h) {
    }

    /**
     * Ink by a threshold that follows the picture: a point clearly darker than the average round it (a window a
     * fiftieth of the long side), the long blobs left out unless {@code longToo}.
     */
    private static Ink ink(BufferedImage image, boolean longToo) {
        int step = Math.max(1, (int) Math.ceil(Math.max(image.getWidth(), image.getHeight()) / (double) LONG));
        int sw = image.getWidth() / step;
        int sh = image.getHeight() / step;
        float[] g = new float[sw * sh];
        int[] row = new int[image.getWidth()];
        for (int y = 0; y < sh; y++) {
            for (int dy = 0; dy < step; dy++) {
                image.getRGB(0, y * step + dy, image.getWidth(), 1, row, 0, image.getWidth());
                for (int x = 0; x < sw; x++) {
                    for (int dx = 0; dx < step; dx++) {
                        int p = row[x * step + dx];
                        g[y * sw + x] += ((p >> 16) & 0xff) * 0.299f + ((p >> 8) & 0xff) * 0.587f + (p & 0xff) * 0.114f;
                    }
                }
            }
        }
        for (int i = 0; i < g.length; i++) {
            g[i] /= step * step;
        }
        int w1 = sw + 1;
        double[] sum = new double[w1 * (sh + 1)];
        for (int y = 0; y < sh; y++) {
            double run = 0;
            for (int x = 0; x < sw; x++) {
                run += g[y * sw + x];
                sum[(y + 1) * w1 + x + 1] = sum[y * w1 + x + 1] + run;
            }
        }
        int r = Math.max(3, Math.round(Math.max(sw, sh) / 50f));
        byte[] mask = new byte[sw * sh];
        for (int y = 0; y < sh; y++) {
            int y0 = Math.max(0, y - r);
            int y1 = Math.min(sh, y + r + 1);
            for (int x = 0; x < sw; x++) {
                int x0 = Math.max(0, x - r);
                int x1 = Math.min(sw, x + r + 1);
                double mean = (sum[y1 * w1 + x1] - sum[y0 * w1 + x1] - sum[y1 * w1 + x0] + sum[y0 * w1 + x0])
                        / ((y1 - y0) * (x1 - x0));
                float v = g[y * sw + x];
                if (v < mean - 14 && v < mean * 0.8) {
                    mask[y * sw + x] = 1;
                }
            }
        }
        // Long blobs out: the paper's edge against the desk was sharper than the lines and chose their cross way.
        double longest = Math.max(sw, sh) / 4.0;
        double[] xs = new double[sw * sh];
        double[] ys = new double[sw * sh];
        int[] stack = new int[sw * sh];
        int[] blob = new int[sw * sh];
        int n = 0;
        for (int start = 0; start < mask.length; start++) {
            if (mask[start] != 1) {
                continue;
            }
            int top = 0;
            int len = 0;
            int minX = sw;
            int maxX = 0;
            int minY = sh;
            int maxY = 0;
            stack[top++] = start;
            mask[start] = 2;
            while (top > 0) {
                int i = stack[--top];
                int x = i % sw;
                int y = i / sw;
                blob[len++] = i;
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
                if (x > 0 && mask[i - 1] == 1) {
                    mask[i - 1] = 2;
                    stack[top++] = i - 1;
                }
                if (x < sw - 1 && mask[i + 1] == 1) {
                    mask[i + 1] = 2;
                    stack[top++] = i + 1;
                }
                if (y > 0 && mask[i - sw] == 1) {
                    mask[i - sw] = 2;
                    stack[top++] = i - sw;
                }
                if (y < sh - 1 && mask[i + sw] == 1) {
                    mask[i + sw] = 2;
                    stack[top++] = i + sw;
                }
            }
            if (!longToo && (maxX - minX > longest || maxY - minY > longest)) {
                continue;
            }
            for (int k = 0; k < len; k++) {
                xs[n] = blob[k] % sw - sw / 2.0;
                ys[n] = blob[k] / sw - sh / 2.0;
                n++;
            }
        }
        return new Ink(xs, ys, n, step, sw, sh);
    }

    static Wide wide(BufferedImage image) {
        Ink ink = ink(image, false);
        if (ink.n < MIN_POINTS) {
            return new Wide(0, 1, 1, 0);
        }
        int bins = (int) Math.ceil(Math.hypot(ink.w, ink.h)) + 4;
        double none = score(ink, 0, bins);
        double best = 0;
        double bestScore = none;
        double near = none;
        for (int d = -90; d < 90; d++) {
            double s = score(ink, d, bins);
            if (s > bestScore) {
                bestScore = s;
                best = d;
            }
            if (Math.abs(d) <= Deskew.MAX_DEGREES && s > near) {
                near = s;
            }
        }
        double[] refined = refine(ink, best, bestScore, bins);
        best = refined[0];
        bestScore = refined[1];
        int lines = Deskew.lines(ink.xs, ink.ys, ink.n, best, bins, LINE_SHARE);
        // The way across the lines (a column of amounts set right, the lines' starts set left) can peak sharper: with
        // only a few bands, look across (within 10 degrees) for an angle with far more of them (a receipt at 15
        // degrees: its columns' way 3 bands, its lines' way 19).
        double across = best + 90 > 90 ? best - 90 : best + 90;
        double acrossScore = 0;
        for (double d = across - 10; d <= across + 10 + 1e-9; d++) {
            double s = score(ink, d, bins);
            if (s > acrossScore) {
                acrossScore = s;
                across = d;
            }
        }
        refined = refine(ink, across, acrossScore, bins);
        int acrossLines = Deskew.lines(ink.xs, ink.ys, ink.n, refined[0], bins, LINE_SHARE);
        boolean switched = false;
        if (acrossLines >= Math.max(2 * lines, lines + 5) && refined[1] >= bestScore * 0.4) {
            best = refined[0];
            bestScore = refined[1];
            lines = acrossLines;
            switched = true;
        }
        double angle = best;
        if (angle > 90) {
            angle -= 180;
        }
        if (angle <= -90) {
            angle += 180;
        }
        return new Wide(angle, none > 0 ? bestScore / none : 1,
                switched ? Double.POSITIVE_INFINITY : near > 0 ? bestScore / near : 1, lines);
    }

    private static double[] refine(Ink ink, double from, double fromScore, int bins) {
        double best = from;
        double bestScore = fromScore;
        for (double[] pass : new double[][] {{1, 0.1}, {0.1, 0.02}}) {
            double centre = best;
            for (double d = centre - pass[0]; d <= centre + pass[0] + 1e-9; d += pass[1]) {
                double s = score(ink, d, bins);
                if (s > bestScore) {
                    bestScore = s;
                    best = d;
                }
            }
        }
        return new double[] {best, bestScore};
    }

    private static double score(Ink ink, double degrees, int bins) {
        double r = Math.toRadians(degrees);
        double sin = Math.sin(r);
        double cos = Math.cos(r);
        int[] counts = new int[bins];
        int half = bins / 2;
        for (int i = 0; i < ink.n; i++) {
            int y = (int) Math.round(ink.xs[i] * sin + ink.ys[i] * cos) + half;
            if (y >= 0 && y < bins) {
                counts[y]++;
            }
        }
        double s = 0;
        for (int c : counts) {
            s += (double) c * c;
        }
        return s;
    }

    /**
     * Whether the picture lies on a desk: most of its sides (a band 3 % of the long side) dark. A sheet that fills the
     * picture has paper there; a scanner's black edge darkens one side or two.
     */
    static boolean onDesk(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        int band = Math.max(2, Math.round(Math.max(w, h) * 0.03f));
        int step = Math.max(1, Math.max(w, h) / 400);
        double[] sums = new double[4];
        int[] counts = new int[4];
        for (int y = 0; y < h; y += step) {
            for (int x = 0; x < w; x += step) {
                int p = image.getRGB(x, y);
                double luma = ((p >> 16) & 0xff) * 0.299 + ((p >> 8) & 0xff) * 0.587 + (p & 0xff) * 0.114;
                int[] sides = {x < band ? 0 : -1, x >= w - band ? 1 : -1, y < band ? 2 : -1, y >= h - band ? 3 : -1};
                for (int s : sides) {
                    if (s >= 0) {
                        sums[s] += luma;
                        counts[s]++;
                    }
                }
            }
        }
        int dark = 0;
        for (int s = 0; s < 4; s++) {
            if (counts[s] > 0 && sums[s] / counts[s] < DESK) {
                dark++;
            }
        }
        return dark >= DESK_SIDES;
    }

    /**
     * The sheet's bright points, when the picture shows a sheet on something darker; null when it does not. Bright is
     * told from dark by Otsu's threshold, and the desk is the dark reached from the picture's edges: what is dark
     * inside the sheet (a table's lines, which part it into cells) is the sheet's. The largest patch that is not desk
     * must be large and fill its box, set straight. All such points are given, not the patch's alone: a dark band
     * across the sheet parts it in two.
     */
    private static Ink sheet(BufferedImage image, double degrees) {
        int step = Math.max(1, (int) Math.ceil(Math.max(image.getWidth(), image.getHeight()) / (double) LONG));
        int w = image.getWidth() / step;
        int h = image.getHeight() / step;
        int[] luma = new int[w * h];
        int[] histogram = new int[256];
        long total = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = image.getRGB(x * step, y * step);
                int v = (((p >> 16) & 0xff) * 299 + ((p >> 8) & 0xff) * 587 + (p & 0xff) * 114) / 1000;
                luma[y * w + x] = v;
                histogram[v]++;
                total += v;
            }
        }
        int threshold = 0;
        double most = -1;
        long below = 0;
        long sumBelow = 0;
        for (int v = 0; v < 255; v++) {
            below += histogram[v];
            sumBelow += (long) v * histogram[v];
            long above = luma.length - below;
            if (below == 0 || above == 0) {
                continue;
            }
            double apart = (double) sumBelow / below - (double) (total - sumBelow) / above;
            double between = (double) below * above * apart * apart;
            if (between > most) {
                most = between;
                threshold = v;
            }
        }
        int[] stack = new int[luma.length];
        int top = 0;
        boolean[] desk = new boolean[luma.length];
        for (int i = 0; i < luma.length; i++) {
            int x = i % w;
            int y = i / w;
            if ((x == 0 || y == 0 || x == w - 1 || y == h - 1) && luma[i] <= threshold) {
                desk[i] = true;
                stack[top++] = i;
            }
        }
        while (top > 0) {
            int i = stack[--top];
            for (int k : around(i, w, h)) {
                if (k >= 0 && !desk[k] && luma[k] <= threshold) {
                    desk[k] = true;
                    stack[top++] = k;
                }
            }
        }
        double[] xs = new double[luma.length];
        double[] ys = new double[luma.length];
        int n = 0;
        for (int i = 0; i < luma.length; i++) {
            if (!desk[i]) {
                xs[n] = i % w - w / 2.0;
                ys[n] = i / w - h / 2.0;
                n++;
            }
        }
        // The largest patch, and how much of its box (set straight) it fills.
        double r = Math.toRadians(degrees);
        double c = Math.cos(r);
        double s = Math.sin(r);
        boolean[] seen = new boolean[luma.length];
        int largest = 0;
        double fill = 0;
        for (int start = 0; start < luma.length; start++) {
            if (seen[start] || desk[start]) {
                continue;
            }
            int size = 0;
            double[] box = {Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
            stack[top++] = start;
            seen[start] = true;
            while (top > 0) {
                int i = stack[--top];
                int x = i % w;
                int y = i / w;
                size++;
                double tx = c * x - s * y;
                double ty = s * x + c * y;
                box[0] = Math.min(box[0], tx);
                box[1] = Math.min(box[1], ty);
                box[2] = Math.max(box[2], tx);
                box[3] = Math.max(box[3], ty);
                for (int k : around(i, w, h)) {
                    if (k >= 0 && !seen[k] && !desk[k]) {
                        seen[k] = true;
                        stack[top++] = k;
                    }
                }
            }
            if (size > largest) {
                largest = size;
                fill = size / ((box[2] - box[0] + 1) * (box[3] - box[1] + 1));
            }
        }
        return largest >= luma.length * SHEET_MIN_AREA && fill >= SHEET_MIN_FILL ? new Ink(xs, ys, n, step, w, h) : null;
    }

    /** The points left, right, above and below (-1 where the picture ends). */
    private static int[] around(int i, int w, int h) {
        int x = i % w;
        int y = i / w;
        return new int[] {x > 0 ? i - 1 : -1, x < w - 1 ? i + 1 : -1, y > 0 ? i - w : -1, y < h - 1 ? i + w : -1};
    }

    /**
     * What to cut out of the picture turned by {@code degrees} onto a canvas {@code outW} by {@code outH}: the sheet
     * and all that is drawn (borders too, which show a part of the sheet lying in shadow), with a small margin; null
     * when no sheet is seen or it fills most of the picture anyway. Found on the picture as it was and carried over:
     * the turned one's white corners would be taken for paper.
     */
    static Rectangle crop(BufferedImage image, double degrees, int outW, int outH) {
        Ink sheet = sheet(image, degrees);
        if (sheet == null) {
            return null;
        }
        double[] box = bounds(sheet, image, degrees, outW, outH);
        Ink drawn = ink(image, true);
        if (drawn.n >= MIN_POINTS) {
            double[] also = bounds(drawn, image, degrees, outW, outH);
            box = new double[] {Math.min(box[0], also[0]), Math.min(box[1], also[1]), Math.max(box[2], also[2]),
                    Math.max(box[3], also[3])};
        }
        double mx = Math.max(8, (box[2] - box[0]) * 0.01) + sheet.step;
        double my = Math.max(8, (box[3] - box[1]) * 0.01) + sheet.step;
        int x0 = (int) Math.max(0, Math.floor(box[0] - mx));
        int y0 = (int) Math.max(0, Math.floor(box[1] - my));
        int x1 = (int) Math.min(outW, Math.ceil(box[2] + mx));
        int y1 = (int) Math.min(outH, Math.ceil(box[3] + my));
        if (x1 <= x0 || y1 <= y0 || (double) (x1 - x0) * (y1 - y0) > (double) outW * outH * CROP_MAX_AREA) {
            return null;
        }
        return new Rectangle(x0, y0, x1 - x0, y1 - y0);
    }

    /** The points' bounds (left, top, right, bottom) on the turned canvas, the outermost 0.2 % (specks) left out. */
    private static double[] bounds(Ink ink, BufferedImage image, double degrees, int outW, int outH) {
        double r = Math.toRadians(degrees);
        double c = Math.cos(r);
        double s = Math.sin(r);
        double[] px = new double[ink.n];
        double[] py = new double[ink.n];
        for (int k = 0; k < ink.n; k++) {
            double sx = (ink.xs[k] + ink.w / 2.0 + 0.5) * ink.step - (image.getWidth() - 1) / 2.0;
            double sy = (ink.ys[k] + ink.h / 2.0 + 0.5) * ink.step - (image.getHeight() - 1) / 2.0;
            px[k] = c * sx - s * sy + (outW - 1) / 2.0;
            py[k] = s * sx + c * sy + (outH - 1) / 2.0;
        }
        Arrays.sort(px);
        Arrays.sort(py);
        int lo = (int) Math.floor(ink.n * 0.002);
        int hi = Math.min(ink.n - 1, (int) Math.ceil(ink.n * 0.998));
        return new double[] {px[lo], py[lo], px[hi], py[hi]};
    }

    /** The picture turned clockwise by {@code degrees} about its middle onto a canvas that keeps its corners, on white. */
    static BufferedImage turnedWhole(BufferedImage image, double degrees) {
        double r = Math.toRadians(degrees);
        double c = Math.abs(Math.cos(r));
        double s = Math.abs(Math.sin(r));
        int w = (int) Math.ceil(image.getWidth() * c + image.getHeight() * s);
        int h = (int) Math.ceil(image.getWidth() * s + image.getHeight() * c);
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        AffineTransform t = AffineTransform.getTranslateInstance((w - 1) / 2.0, (h - 1) / 2.0);
        t.rotate(r);
        t.translate(-(image.getWidth() - 1) / 2.0, -(image.getHeight() - 1) / 2.0);
        g.drawImage(image, t, null);
        g.dispose();
        return out;
    }
}
