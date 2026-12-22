package com.pdfedit.ocr;

import java.awt.image.BufferedImage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What goes wrong with amounts of money, told and put right:
 * <ul>
 * <li>digits set close: the same digit twice running is read as one ("37,369,000" read "37,369,00"), which shows in
 * the thousands separators. Such a number is read again laid out wider, and taken when it is the same with a digit
 * repeated.</li>
 * <li>the △ or ▲ before an amount taken off: the reader does not know them, and leaves them out or reads a digit or a
 * letter ("▲15,000,000" read "415,000,000"). They are told by their shape.</li>
 * </ul>
 * After kordoc's number-reread and leadingTriangle (MIT).
 */
final class Amounts {

    /** One number with nothing around it but a sign, brackets and a short unit. */
    private static final Pattern ONE_NUMBER = Pattern.compile("^[-−–(]?\\d[\\d,.]*\\)?\\s?(?:[가-힣]{1,2}|%)?$");
    private static final Pattern WELL_GROUPED = Pattern.compile("^\\d{1,3}(?:,\\d{3})+(?:\\.\\d{1,2})?$");
    /** Points where the separators should be ("4.891.690"): no number has two. */
    private static final Pattern POINTS_FOR_COMMAS = Pattern.compile("^\\d{1,3}(?:\\.\\d{3}){2,}$");

    private Amounts() {
    }

    /** Whether the text is one number whose thousands separators are not where they belong. */
    static boolean misgrouped(String text) {
        String t = text.strip();
        if (!ONE_NUMBER.matcher(t).matches()) {
            return false;
        }
        String number = number(t);
        return number.indexOf(',') >= 0 ? !WELL_GROUPED.matcher(number).matches()
                : POINTS_FOR_COMMAS.matcher(number).matches();
    }

    /**
     * The first reading with its number as read again; null unless that is well grouped and the same number but for
     * digits repeated: no other digit may come in, go or change.
     */
    static String regrouped(String original, String reread) {
        String r = reread.strip();
        if (!ONE_NUMBER.matcher(r).matches() || !WELL_GROUPED.matcher(number(r)).matches()) {
            return null;
        }
        String before = number(original);
        String a = before.replaceAll("\\D", "");
        String b = number(r).replaceAll("\\D", "");
        int i = 0;
        for (int j = 0; j < b.length(); j++) {
            if (i < a.length() && b.charAt(j) == a.charAt(i)) {
                i++;
            } else if (j == 0 || b.charAt(j) != b.charAt(j - 1)) {
                return null;
            }
        }
        return i == a.length() ? original.strip().replace(before, number(r)) : null;
    }

    /** The digits and separators of a text that is one number. */
    private static String number(String text) {
        int from = 0;
        while (from < text.length() && !digit(text.charAt(from))) {
            from++;
        }
        int to = from;
        while (to < text.length() && (digit(text.charAt(to)) || text.charAt(to) == ',' || text.charAt(to) == '.')) {
            to++;
        }
        return text.substring(from, to);
    }

    /**
     * Whether {@code rest}, read behind a mark told by its shape, goes with what was read with the mark in the picture:
     * the mark left out or read as one thing else. Hangul read there is Hangul ("소1층"), and a letter there is a mark
     * only before an amount ("A2,540,000"), not before any number ("A4").
     */
    static boolean followsMark(String read, String rest) {
        String r = rest.strip();
        if (r.isEmpty() || !digit(r.charAt(0))) {
            return false;
        }
        char head = read.strip().charAt(0);
        if (Character.isLetter(head) && head >= 0x1100) {
            return false;
        }
        return !Character.isLetter(head) || head == 'Δ' || number(r).indexOf(',') > 0;
    }

    static boolean digit(char c) {
        return c >= '0' && c <= '9';
    }

    /** A triangle at the head of a line: △ or ▲, its columns in the line's picture (both included), the paper's grey. */
    record Triangle(char mark, int x0, int x1, int paper) {
    }

    /** How dark ink must be, as shares of the way from the ink to the paper: blurred, a mark runs into the next digit. */
    private static final double[] LEVELS = {0.5, 0.35, 0.65, 0.25};

    /** The triangle the line starts with, or null when it starts with something else. */
    static Triangle leadingTriangle(BufferedImage line) {
        int w = line.getWidth();
        int h = line.getHeight();
        if (h < 10 || w < h) {
            return null;
        }
        int[] rgb = line.getRGB(0, 0, w, h, null, 0, w);
        int[] grey = new int[rgb.length];
        int[] count = new int[256];
        for (int i = 0; i < rgb.length; i++) {
            int p = rgb[i];
            grey[i] = (((p >> 16) & 0xff) * 299 + ((p >> 8) & 0xff) * 587 + (p & 0xff) * 114) / 1000;
            count[grey[i]]++;
        }
        int threshold = threshold(count, grey.length);
        int dark = 0;
        long darkSum = 0;
        long lightSum = 0;
        for (int v = 0; v < 256; v++) {
            if (v <= threshold) {
                dark += count[v];
                darkSum += (long) v * count[v];
            } else {
                lightSum += (long) v * count[v];
            }
        }
        // Dark letters on light paper only; too little between them says nothing is written there.
        if (dark == 0 || dark * 2 > grey.length || lightSum / (grey.length - dark) - darkSum / dark < 40) {
            return null;
        }
        double paper = (double) lightSum / (grey.length - dark);
        double ink = (double) darkSum / dark;
        for (double level : LEVELS) {
            Triangle found = leadingTriangle(grey, w, h, ink + (paper - ink) * level, paper);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static Triangle leadingTriangle(int[] grey, int w, int h, double threshold, double paper) {
        int[] label = new int[grey.length];
        int patches = 0;
        int tallest = 0;
        int[] first = null;
        // Column by column: the patches come from the left, but the first may be a speck, so the tallest is needed.
        List<int[]> found = new ArrayList<>();
        ArrayDeque<Integer> open = new ArrayDeque<>();
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                int at = y * w + x;
                if (label[at] != 0 || grey[at] > threshold) {
                    continue;
                }
                int[] patch = {++patches, x, x, y, y};
                label[at] = patches;
                open.push(at);
                while (!open.isEmpty()) {
                    int p = open.pop();
                    int px = p % w;
                    int py = p / w;
                    patch[1] = Math.min(patch[1], px);
                    patch[2] = Math.max(patch[2], px);
                    patch[3] = Math.min(patch[3], py);
                    patch[4] = Math.max(patch[4], py);
                    for (int ny = Math.max(0, py - 1); ny <= Math.min(h - 1, py + 1); ny++) {
                        for (int nx = Math.max(0, px - 1); nx <= Math.min(w - 1, px + 1); nx++) {
                            int n = ny * w + nx;
                            if (label[n] == 0 && grey[n] <= threshold) {
                                label[n] = patches;
                                open.push(n);
                            }
                        }
                    }
                }
                // A cell's border along the picture's side is no letter.
                if (patch[4] - patch[3] + 1 < h * 0.9 && patch[2] - patch[1] + 1 < w * 0.85) {
                    found.add(patch);
                    tallest = Math.max(tallest, patch[4] - patch[3] + 1);
                }
            }
        }
        for (int[] patch : found) {
            if (patch[4] - patch[3] + 1 >= tallest * 0.4 && (first == null || patch[1] < first[1])) {
                first = patch;
            }
        }
        if (first == null || tallest < 8) {
            return null;
        }
        Triangle whole = triangle(grey, label, w, first, paper);
        return whole != null || first[2] - first[1] < tallest * 1.2 ? whole
                : triangle(grey, label, w, parted(label, w, first, tallest), paper);
    }

    /** The head of a patch that runs on into the next letter: up to the column with the least ink a mark's width on. */
    private static int[] parted(int[] label, int w, int[] patch, int tallest) {
        int best = patch[2];
        int least = Integer.MAX_VALUE;
        for (int x = patch[1] + Math.round(tallest * 0.65f); x <= Math.min(patch[2], patch[1] + Math.round(tallest * 1.4f)); x++) {
            int n = 0;
            for (int y = patch[3]; y <= patch[4]; y++) {
                n += label[y * w + x] == patch[0] ? 1 : 0;
            }
            if (n < least) {
                least = n;
                best = x;
            }
        }
        int top = patch[4];
        int bottom = patch[3];
        for (int y = patch[3]; y <= patch[4]; y++) {
            for (int x = patch[1]; x <= best; x++) {
                if (label[y * w + x] == patch[0]) {
                    top = Math.min(top, y);
                    bottom = Math.max(bottom, y);
                }
            }
        }
        return new int[] {patch[0], patch[1], best, top, bottom};
    }

    /** The patch as a triangle: a wide foot, a narrow top in the middle, and sides that slope. */
    private static Triangle triangle(int[] grey, int[] label, int w, int[] patch, double paper) {
        int cw = patch[2] - patch[1] + 1;
        int ch = patch[4] - patch[3] + 1;
        if (cw < ch * 0.7 || cw > ch * 1.8) {
            return null;
        }
        // The foot is one line all across; an A has its legs there, with nothing between them.
        int foot = 0;
        for (int y = 0; y < Math.max(2, Math.round(ch * 0.12f)); y++) {
            foot = Math.max(foot, longestRun(label, w, patch, patch[4] - y));
        }
        if (foot < cw * 0.85) {
            return null;
        }
        for (int y = 0; y < Math.max(1, Math.round(ch * 0.2f)); y++) {
            int[] r = row(label, w, patch, patch[3] + y);
            double middle = (r[0] + r[1]) / 2.0;
            if (r[2] > 0 && (r[1] - r[0] + 1 > cw * 0.45 || middle < cw * 0.25 || middle > cw * 0.75)) {
                return null;
            }
        }
        // Each side runs outwards all the way down, never back in.
        int[] upper = row(label, w, patch, patch[3] + Math.round(ch * 0.4f));
        int[] lower = row(label, w, patch, patch[3] + Math.round(ch * 0.65f));
        if (upper[2] == 0 || lower[2] == 0 || lower[0] > cw * 0.3 || lower[1] < cw * 0.7 - 1
                || upper[0] <= lower[0] || upper[1] >= lower[1] || upper[0] > cw * 0.45 || upper[1] < cw * 0.55 - 1) {
            return null;
        }
        // The sides are straight: halfway down, each is halfway out.
        int[] half = row(label, w, patch, patch[3] + Math.round(ch * 0.5f));
        if (half[0] < cw * 0.1 || half[0] > cw * 0.38 || half[1] > cw * 0.9 || half[1] < cw * 0.62 - 1) {
            return null;
        }
        // Empty inside, or at least clearly lighter than its sides: a small △ blurred is grey there, a ▲ is not.
        int y = patch[3] + Math.round(ch * 0.62f);
        int darkest = 255;
        for (int x = patch[1]; x <= patch[2]; x++) {
            darkest = Math.min(darkest, grey[y * w + x]);
        }
        int inside = grey[y * w + (patch[1] + patch[2]) / 2];
        return new Triangle(inside - darkest > (paper - darkest) * 0.25 ? '△' : '▲', patch[1], patch[2], (int) Math.round(paper));
    }

    /** The longest unbroken stretch the patch has in the row. */
    private static int longestRun(int[] label, int w, int[] patch, int y) {
        int run = 0;
        int longest = 0;
        for (int x = patch[1]; x <= patch[2]; x++) {
            run = label[y * w + x] == patch[0] ? run + 1 : 0;
            longest = Math.max(longest, run);
        }
        return longest;
    }

    /** The patch's leftmost and rightmost pixel in the row (from its own left side), and how many it has there. */
    private static int[] row(int[] label, int w, int[] patch, int y) {
        int lo = -1;
        int hi = -1;
        int n = 0;
        for (int x = patch[1]; x <= patch[2]; x++) {
            if (label[y * w + x] == patch[0]) {
                lo = lo < 0 ? x - patch[1] : lo;
                hi = x - patch[1];
                n++;
            }
        }
        return new int[] {lo, hi, n};
    }

    /** Otsu's threshold between ink and paper. */
    private static int threshold(int[] count, int total) {
        double all = 0;
        for (int v = 0; v < 256; v++) {
            all += (double) v * count[v];
        }
        double below = 0;
        double sum = 0;
        double best = -1;
        int threshold = 127;
        for (int v = 0; v < 256; v++) {
            below += count[v];
            sum += (double) v * count[v];
            if (below == 0 || below == total) {
                continue;
            }
            double apart = sum / below - (all - sum) / (total - below);
            double between = below * (total - below) * apart * apart;
            if (between > best) {
                best = between;
                threshold = v;
            }
        }
        return threshold;
    }
}
