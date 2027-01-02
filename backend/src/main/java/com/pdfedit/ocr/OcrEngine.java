package com.pdfedit.ocr;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

/**
 * Reads the text on a picture with the PaddleOCR PP-OCRv5 models (src/main/resources/ocr): one model finds the
 * lines, the Korean one reads each line. The steps around the models follow RapidOCR, which the models were
 * tested with, so that the results match the test (README there).
 *
 * <p>Thread-safe; one picture is read at a time, since each already uses all processor cores.
 */
public final class OcrEngine implements AutoCloseable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(OcrEngine.class);

    /** The detector works on pictures whose shorter side is at least this (smaller ones are enlarged). */
    private static final int DET_MIN_SIDE = 736;
    /** Bigger pictures are reduced first: more pixels than this cost time and add nothing at 200-300 dpi. */
    private static final int MAX_SIDE = 4000;
    /** A page is looked at again, larger, when at least this many found lines were too unsure to keep... */
    static final int RETRY_DROPPED = 15;
    /** ...and they were at least this share of all lines found. */
    static final double RETRY_SHARE = 0.15;
    /** How much larger the detector sees the picture the second time. */
    static final double RETRY_BOOST = 5.0 / 3;
    /** The detector is not given a picture longer than this, however unsure the first reading was. */
    private static final int MAX_DET_SIDE = 6000;
    private static final int REC_HEIGHT = 48;
    private static final int REC_MIN_WIDTH = 320;
    private static final int REC_BATCH = 6;
    /** Lines read with less confidence than this are dropped, as RapidOCR does. */
    private static final float MIN_SCORE = 0.5f;
    /** A line this many times taller than wide is vertical (as PaddleOCR decides). */
    static final double VERTICAL = 1.5;
    /** Pixels darker than this (luminance 0-255) belong to a line, for finding table rules (often light grey). */
    private static final int RULE_DARKNESS = 215;
    /** A reading this confident is taken as right (for choosing how to read a vertical line). */
    private static final float SURE = 0.9f;
    /** A line read with its edges painted out is taken when the reader is this much surer of it (kordoc KEEP_MARGIN). */
    private static final float TRIM_MARGIN = 0.06f;
    /** A line at least this many times longer than thick shows which way the page's text runs. */
    private static final double ORIENT_SHAPE = 2.5;
    /** ... and at least this long (pixels). */
    private static final int ORIENT_MIN_PX = 60;
    /** Fewer such lines than this tell nothing of the page's way up. */
    private static final int ORIENT_MIN_LINES = 3;
    /** The longest this many lines are read to tell the way up. */
    private static final int ORIENT_LINES = 8;
    /** The way up must read at least this surely ... */
    private static final double ORIENT_SURE = 0.75;
    /** ... and, to turn a page of lying lines upside down, this much more surely than as it is. */
    private static final double ORIENT_MARGIN = 0.12;
    /** A line longer than this many times its height is read for its way up by its first part of that length only. */
    private static final double ORIENT_PART = 10;
    /** A picture at least this high is first judged by its middle half alone. */
    private static final int ORIENT_BAND_MIN_PX = 600;

    private final OrtEnvironment env;
    private final OrtSession detector;
    private final Reader reader;
    /** The reader for handwriting, started with the first line the other one is unsure of: many pages have none. */
    private Reader handwriting;
    private final String detInput;

    private OcrEngine(OrtEnvironment env, OrtSession detector, Reader reader) {
        this.env = env;
        this.detector = detector;
        this.reader = reader;
        this.detInput = detector.getInputNames().iterator().next();
    }

    /** The characters the readers know, in the order of their classes; the first reader knows all but the last two. */
    static final String[] CHARACTERS = characters();

    /**
     * Taken from a file of their own, not from the model: read out of the model by the engine's Java side, letters
     * beyond the first 65,536 (𝑢, 𝜓) come garbled and the list loses its end, and with it the last classes: ψ, ω and
     * the space, so that no space the model read ever reached the text.
     */
    private static String[] characters() {
        try (InputStream in = OcrEngine.class.getResourceAsStream("/ocr/characters.txt")) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).stripTrailing().split("\\r?\\n");
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** A model that reads lines. {@code classes}: how many likelihoods it gives at every step. */
    record Reader(OrtSession session, String input, int classes) {

        static Reader of(OrtSession session) throws OrtException {
            long[] shape = ((TensorInfo) session.getOutputInfo().values().iterator().next().getInfo()).getShape();
            return new Reader(session, session.getInputNames().iterator().next(), (int) shape[shape.length - 1]);
        }

        /** What a class stands for: nothing for the first (the CTC blank), a space for the last. */
        String character(int c) {
            return c == 0 ? "" : c == classes - 1 ? " " : CHARACTERS[c - 1];
        }
    }

    /** The engine with the models bundled with the app. */
    public static OcrEngine load() throws IOException, OrtException {
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        // No usage reports to Microsoft from the engine (it sends them where its build has them on): nothing of the
        // app or its documents leaves the PC.
        env.setTelemetry(false);
        try (OrtSession.SessionOptions options = options()) {
            OrtSession detector = env.createSession(model("det.onnx"), options);
            return new OcrEngine(env, detector, Reader.of(env.createSession(model("rec-korean.onnx"), options)));
        }
    }

    private static OrtSession.SessionOptions options() throws OrtException {
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        // Not every core: recognition runs in the background as scans are opened, and with all cores busy for
        // minutes the PC (and the app's own screen) went slow. Half of them, at least two.
        options.setIntraOpNumThreads(threads());
        options.setInterOpNumThreads(1);
        // No memory kept back between pages: the engine kept every page's working memory (sized by the biggest
        // page read so far) for the next one, well over 1 GB after a few scans, held until the engine is put
        // down. Measured: about a quarter less memory at the peak, recognition about a tenth slower.
        options.setCPUArenaAllocator(false);
        options.setMemoryPatternOptimization(false);
        return options;
    }

    private Reader handwriting() throws OrtException {
        if (handwriting == null) {
            try (OrtSession.SessionOptions options = options()) {
                handwriting = Reader.of(env.createSession(model("rec-korean-handwriting.onnx"), options));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        return handwriting;
    }

    /** The cores recognition may use: half of the PC's, at least two (one on a one-core PC). */
    static int threads() {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.min(cores, Math.max(2, cores / 2));
    }

    private static byte[] model(String name) throws IOException {
        try (InputStream in = OcrEngine.class.getResourceAsStream("/ocr/" + name)) {
            if (in == null) {
                throw new IOException("OCR model missing: " + name);
            }
            return in.readAllBytes();
        }
    }

    /** The lines of text on the picture, top to bottom, with their corners in the picture's pixels. */
    public List<OcrLine> read(BufferedImage picture) throws OrtException {
        return read(picture, false).lines();
    }

    /**
     * A reading of a picture: its lines, or - when the way up was to be told first and the picture is upside down
     * or on its side - no lines and the quarter turns clockwise (90, 180, 270) that set it upright.
     */
    public record Reading(List<OcrLine> lines, int turn) {
    }

    /**
     * @param wayUp tell the picture's way up first, from the lines the reading finds anyway (a few of them read
     *              twice: a tenth of a second), and when it is not upright stop there: a page upside down or on its
     *              side is read badly, and read again once turned
     */
    public synchronized Reading read(BufferedImage picture, boolean wayUp) throws OrtException {
        BufferedImage image = picture;
        double scale = 1;
        if (Math.max(picture.getWidth(), picture.getHeight()) > MAX_SIDE) {
            scale = (double) MAX_SIDE / Math.max(picture.getWidth(), picture.getHeight());
            image = scaled(picture, (int) (picture.getWidth() * scale), (int) (picture.getHeight() * scale));
        }
        int width = image.getWidth();
        int height = image.getHeight();
        int[] rgb = image.getRGB(0, 0, width, height, null, 0, width);

        Pass pass = readAt(image, rgb, 1, wayUp);
        if (pass.turn() != 0) {
            return new Reading(List.of(), pass.turn());
        }
        // Many lines found but too unsure to keep (small print on a dense page, kordoc's low-confidence retry): the
        // text is looked for again on the picture enlarged for the detector, and the reading keeping more wins.
        if (lookAgain(pass.dropped(), pass.lines().size(), Math.max(width, height))) {
            Pass larger = readAt(image, rgb, RETRY_BOOST, false);
            if (better(larger, pass)) {
                pass = larger;
            }
        }
        List<OcrLine> lines = new ArrayList<>(pass.lines().size());
        for (OcrLine line : pass.lines()) {
            float[] corners = line.corners().clone();
            for (int c = 0; c < corners.length; c++) {
                corners[c] /= (float) scale;
            }
            lines.add(new OcrLine(line.text(), line.score(), corners, line.centers(), line.orientation()));
        }
        return new Reading(lines, 0);
    }

    /**
     * Whether the second reading is the better one: it kept more of what it found sure enough - by the sureness
     * of its lines taken together, not their number, so that a reading with more but shakier lines (specks read
     * as letters) does not win.
     */
    private static boolean better(Pass second, Pass first) {
        return isBetter(sureness(second), second.dropped(), sureness(first), first.dropped());
    }

    private static double sureness(Pass pass) {
        return pass.lines().stream().mapToDouble(OcrLine::score).sum();
    }

    /** The second reading wins when its lines are surer taken together and it left out no more than the first. */
    static boolean isBetter(double secondSureness, int secondDropped, double firstSureness, int firstDropped) {
        return secondSureness > firstSureness && secondDropped <= firstDropped;
    }

    /** Whether a reading that kept {@code kept} lines and left out {@code dropped} is tried again, larger. */
    static boolean lookAgain(int dropped, int kept, int longSide) {
        return dropped >= RETRY_DROPPED && dropped >= RETRY_SHARE * (dropped + kept)
                && longSide * RETRY_BOOST <= MAX_DET_SIDE;
    }

    /** The lines kept from one reading of the picture, and how many found lines were too unsure to keep. */
    private record Pass(List<OcrLine> lines, int dropped, int turn) {
        Pass(List<OcrLine> lines, int dropped) {
            this(lines, dropped, 0);
        }
    }

    /** One reading, the detector given the picture enlarged by {@code boost}; corners in the picture's pixels. */
    private Pass readAt(BufferedImage image, int[] rgb, double boost, boolean wayUp) throws OrtException {
        int width = image.getWidth();
        long t0 = System.nanoTime();
        List<float[]> found = detect(rgb, width, image.getHeight(), boost);
        if (wayUp) {
            Integer turn = turnOfBoxes(image, found);
            if (turn != null && turn != 0) {
                log.debug("read: not upright, turn {} (told in {} ms)", turn, (System.nanoTime() - t0) / 1_000_000);
                return new Pass(List.of(), 0, turn);
            }
        }
        List<float[]> boxes = joinColumns(found, rgb, width);
        long t1 = System.nanoTime();
        List<int[]> crops = new ArrayList<>(boxes.size());
        List<int[]> sizes = new ArrayList<>(boxes.size());
        List<Way> ways = new ArrayList<>(boxes.size());
        // The lines across, kept for a second reading with their edges painted out.
        BufferedImage[] across = new BufferedImage[boxes.size()];
        for (int k = 0; k < boxes.size(); k++) {
            BufferedImage crop = crop(image, boxes.get(k));
            if (crop.getHeight() >= VERTICAL * crop.getWidth()) {
                // A vertical line: turned a quarter left (read downwards), a quarter right (read upwards), or
                // letters standing one under the other, set side by side. The likeliest reading wins.
                addCrop(crops, sizes, ways, turned(crop, true), new Way(k, Way.DOWN, null));
                addCrop(crops, sizes, ways, turned(crop, false), new Way(k, Way.UP, null));
                Stacked stacked = Stacked.of(crop);
                if (stacked != null) {
                    addCrop(crops, sizes, ways, stacked.image(), new Way(k, Way.STACKED, stacked));
                }
            } else {
                addCrop(crops, sizes, ways, crop, new Way(k, Way.ACROSS, null));
                across[k] = crop;
            }
        }
        Read[] candidates = new Read[crops.size()];
        long t2 = System.nanoTime();
        recognize(crops, sizes, candidates);
        long t3 = System.nanoTime();
        Read[] reads = new Read[boxes.size()];
        Read[] downReads = new Read[boxes.size()];
        Read[] upReads = new Read[boxes.size()];
        Read[] stackedReads = new Read[boxes.size()];
        int[] stackedLetters = new int[boxes.size()];
        Read[] trimmedReads = new Read[boxes.size()];
        for (int c = 0; c < candidates.length; c++) {
            Way way = ways.get(c);
            Read read = way.fromTop(candidates[c]);
            switch (way.kind()) {
                case Way.DOWN -> downReads[way.box()] = read;
                case Way.UP -> upReads[way.box()] = read;
                case Way.TRIMMED -> trimmedReads[way.box()] = read;
                case Way.STACKED -> {
                    stackedReads[way.box()] = read;
                    stackedLetters[way.box()] = way.stacked().starts().length;
                }
                default -> reads[way.box()] = read;
            }
        }
        // Read also with a cell border or the tips of the next lines at its edges painted out (EdgeTrim) - only the
        // lines that reading could change: it wins only by TRIM_MARGIN, which a line read surer than
        // 1 - TRIM_MARGIN cannot be beaten by (most lines, which so need not be read twice).
        List<int[]> trimCrops = new ArrayList<>();
        List<int[]> trimSizes = new ArrayList<>();
        List<Way> trimWays = new ArrayList<>();
        for (int k = 0; k < reads.length; k++) {
            if (across[k] != null && reads[k] != null && reads[k].score() >= MIN_SCORE
                    && reads[k].score() < 1 - TRIM_MARGIN) {
                BufferedImage trimmed = EdgeTrim.trimmed(across[k]);
                if (trimmed != null) {
                    addCrop(trimCrops, trimSizes, trimWays, trimmed, new Way(k, Way.TRIMMED, null));
                }
            }
        }
        if (!trimCrops.isEmpty()) {
            Read[] again = new Read[trimCrops.size()];
            recognize(trimCrops, trimSizes, again);
            for (int c = 0; c < again.length; c++) {
                trimmedReads[trimWays.get(c).box()] = trimWays.get(c).fromTop(again[c]);
            }
        }
        for (int k = 0; k < reads.length; k++) {
            // The line read with its edges painted out wins only when the reader is clearly surer of it: a border or
            // a neighbour's tip misread makes a big difference; a small one is noise (spacing, a dash's length).
            // Only for a line read well enough to keep anyway: one too unsure to keep is not brought back by it.
            if (trimmedReads[k] != null && reads[k] != null && reads[k].score() >= MIN_SCORE
                    && trimmedReads[k].score() > reads[k].score() + TRIM_MARGIN) {
                reads[k] = trimmedReads[k];
            }
            if (downReads[k] != null) {
                reads[k] = vertical(downReads[k], upReads[k], stackedReads[k], stackedLetters[k]);
            }
        }

        BufferedImage[] afterMarks = rereadMarked(image, boxes, reads);
        rereadAmounts(image, boxes, reads, afterMarks);
        rereadDecimals(image, boxes, reads);

        List<float[]> allBoxes = new ArrayList<>(boxes);
        List<Read> allReads = new ArrayList<>(java.util.Arrays.asList(reads));
        splitTwoLineBoxes(image, allBoxes, allReads);
        readHandwriting(image, allBoxes, allReads);

        String[] texts = new String[allReads.size()];
        float[] scores = new float[allReads.size()];
        for (int k = 0; k < texts.length; k++) {
            texts[k] = allReads.get(k).text();
            scores[k] = allReads.get(k).score();
        }
        boolean[] rescued = rescuedMarks(allBoxes, texts, scores);
        List<OcrLine> lines = new ArrayList<>();
        int dropped = 0;
        for (int k = 0; k < allBoxes.size(); k++) {
            Read read = allReads.get(k);
            if (read.text().isBlank() || (read.score() < MIN_SCORE && !rescued[k])) {
                dropped++;
                continue;
            }
            String text = read.text();
            float[] centers = read.centers();
            if (read.orientation() == null) {
                // A form's check boxes: left out, or read as letters (V, √, ㄷ ...) - put right as ☑ or □.
                BufferedImage picture = crop(image, allBoxes.get(k));
                Object[] fixed = CheckBoxes.restore(text, centers, CheckBoxes.find(picture), picture.getWidth());
                if (fixed != null) {
                    text = (String) fixed[0];
                    centers = (float[]) fixed[1];
                }
            }
            lines.add(new OcrLine(text, read.score(), allBoxes.get(k).clone(), centers, read.orientation()));
        }
        if (log.isDebugEnabled()) {
            log.debug("read {}x{} boost {}: detect {} ms ({} boxes), crops {} ms ({}), recognize {} ms, after {} ms; kept {}, dropped {}",
                    width, image.getHeight(), boost, (t1 - t0) / 1_000_000, boxes.size(), (t2 - t1) / 1_000_000, crops.size(),
                    (t3 - t2) / 1_000_000, (System.nanoTime() - t3) / 1_000_000, lines.size(), dropped);
        }
        return new Pass(lines, dropped);
    }

    /** A line read at least this surely is not read again as handwriting. */
    private static final float HAND_UNSURE = 0.95f;
    /** The handwriting reader must be this much surer of a line to be believed on a page that is printed... */
    private static final float HAND_MARGIN = 0.05f;
    /** ...a page where at least this share of the lines is read so much surer by it is handwritten: there just surer. */
    private static final double HAND_PAGE = 0.3;
    /** Words in Latin letters ("kW", "Pump") read at least this surely stay: the handwriting reader knows them less. */
    private static final float HAND_LATIN = 0.7f;
    /** A line at first too unsure to keep is brought back when read at least this surely, as more than one letter. */
    private static final float HAND_BACK = 0.7f;
    private static final Pattern LATIN = Pattern.compile("[A-Za-z].*[A-Za-z]");

    /**
     * Lines the reader is unsure of read again by the one that learned handwriting, and the surer reading kept. Only
     * those: that reader alone does worse on print (of long printed lines it got twice as many letters wrong).
     */
    private void readHandwriting(BufferedImage image, List<float[]> boxes, List<Read> reads) throws OrtException {
        List<int[]> crops = new ArrayList<>();
        List<int[]> sizes = new ArrayList<>();
        List<Way> ways = new ArrayList<>();
        int across = 0;
        for (int k = 0; k < reads.size(); k++) {
            if (reads.get(k).orientation() == null) {
                across++;
                if (reads.get(k).score() < HAND_UNSURE) {
                    addCrop(crops, sizes, ways, crop(image, boxes.get(k)), new Way(k, Way.ACROSS, null));
                }
            }
        }
        if (crops.isEmpty()) {
            return;
        }
        Read[] again = new Read[crops.size()];
        recognize(handwriting(), crops, sizes, again);
        int surer = 0;
        for (int c = 0; c < again.length; c++) {
            if (again[c].score() > reads.get(ways.get(c).box()).score() + HAND_MARGIN) {
                surer++;
            }
        }
        float margin = surer >= HAND_PAGE * across ? 0 : HAND_MARGIN;
        for (int c = 0; c < again.length; c++) {
            int k = ways.get(c).box();
            Read read = reads.get(k);
            if (handwritten(read.text(), read.score(), again[c].text(), again[c].score(), margin)) {
                reads.set(k, again[c]);
            }
        }
    }

    /** Whether a line is taken as the handwriting reader read it ({@code hand}) rather than as first read. */
    static boolean handwritten(String text, float score, String hand, float handScore, float margin) {
        return score < HAND_UNSURE && handScore > score + margin && !hand.isBlank()
                && (score >= MIN_SCORE
                        || handScore >= HAND_BACK && hand.codePoints().filter(Character::isLetterOrDigit).count() > 1)
                && !(score >= HAND_LATIN && LATIN.matcher(text).find())
                // Told by their shape (rereadMarked); this reader does not know them either.
                && text.indexOf('△') < 0 && text.indexOf('▲') < 0
                && !separatorsLost(text, hand);
    }

    /** Whether both say the same digits, {@code hand} with fewer separators between them ("8.470.000", "8470000"). */
    private static boolean separatorsLost(String text, String hand) {
        return separators(hand) < separators(text) && text.replaceAll("\\D", "").equals(hand.replaceAll("\\D", ""));
    }

    private static long separators(String text) {
        return SEPARATOR.matcher(text).results().count();
    }

    private static final Pattern SEPARATOR = Pattern.compile("(?<=\\d)[.,-](?=\\d)");

    /** The marks a table's cells are ticked with; one alone in a cell is read unsurely more often than words are. */
    private static final String MARKS = "○●◎×△▲□■◇◆";
    /** A mark read less surely than this is not brought back whatever stands around it. */
    private static final float MARK_MIN_SCORE = 0.3f;
    /** A mark is the same size as another when their boxes differ by no more than this share. */
    private static final double MARK_SAME_SIZE = 0.2;

    /**
     * Which lines too unsure to keep are kept after all: a mark alone in its box ("○" read at .44, so its cell
     * came out empty) when the same mark, read surely and the same size, stands in the same column or the same
     * row, and nothing kept lies where it is (kordoc).
     *
     * @param boxes the lines' corners (top-left, top-right, bottom-right, bottom-left)
     */
    static boolean[] rescuedMarks(List<float[]> boxes, String[] texts, float[] scores) {
        boolean[] rescued = new boolean[texts.length];
        for (int k = 0; k < texts.length; k++) {
            String mark = texts[k] == null ? "" : texts[k].strip();
            if (scores[k] >= MIN_SCORE || scores[k] < MARK_MIN_SCORE || mark.length() != 1 || MARKS.indexOf(mark.charAt(0)) < 0) {
                continue;
            }
            float[] b = boxes.get(k);
            double cx = (b[0] + b[4]) / 2;
            double cy = (b[1] + b[5]) / 2;
            double w = Math.abs(b[2] - b[0]);
            double h = Math.abs(b[7] - b[1]);
            boolean alike = false;
            boolean covered = false;
            for (int j = 0; j < texts.length && !covered; j++) {
                if (j == k || scores[j] < MIN_SCORE || texts[j] == null || texts[j].isBlank()) {
                    continue;
                }
                float[] o = boxes.get(j);
                double left = Math.min(o[0], o[6]);
                double right = Math.max(o[2], o[4]);
                double top = Math.min(o[1], o[3]);
                double bottom = Math.max(o[5], o[7]);
                if (cx > left && cx < right && cy > top && cy < bottom) {
                    covered = true; // something kept is read there already
                } else if (texts[j].strip().equals(mark)
                        && Math.abs((right - left) - w) <= MARK_SAME_SIZE * w && Math.abs((bottom - top) - h) <= MARK_SAME_SIZE * h
                        && ((cx > left && cx < right) || (cy > top && cy < bottom))) {
                    alike = true;
                }
            }
            rescued[k] = alike && !covered;
        }
        return rescued;
    }

    /** A line's box this much higher than the page's usual one may hold two lines. */
    private static final double TWO_LINES_HEIGHT = 1.1;
    /** A line read at least this surely is left alone. */
    private static final float TWO_LINES_UNSURE = 0.9f;
    /** Both halves must be read this much surer than the whole, and at least this surely, to take its place. */
    private static final float TWO_LINES_GAIN = 0.1f;
    private static final float TWO_LINES_SURE = 0.85f;
    /** Darker than this (0 - 255) is a letter's ink in a line's picture. */
    private static final int LINE_INK = 150;

    /**
     * Lines of Korean whose box took in the line below as well (close lines in one cell: "서울특별시 은평구, ..."
     * came out crumpled at .60) are cut where the two lines part and read again as two; the two readings take the
     * one's place only when both are clearly surer than it was (kordoc).
     */
    private void splitTwoLineBoxes(BufferedImage image, List<float[]> boxes, List<Read> reads) throws OrtException {
        List<Double> heights = new ArrayList<>();
        for (int k = 0; k < boxes.size(); k++) {
            if (reads.get(k).score() >= MIN_SCORE && reads.get(k).orientation() == null) {
                heights.add(height(boxes.get(k)));
            }
        }
        if (heights.size() < 3) {
            return;
        }
        heights.sort(Double::compare);
        double usual = heights.get(heights.size() / 2);
        List<Integer> which = new ArrayList<>();
        /** Where each box is cut (rows of its picture, top to bottom, the last its height) and whether in many. */
        List<int[]> cutsOf = new ArrayList<>();
        List<Boolean> many = new ArrayList<>();
        List<int[]> crops = new ArrayList<>();
        List<int[]> sizes = new ArrayList<>();
        List<Way> ways = new ArrayList<>();
        for (int k = 0; k < boxes.size(); k++) {
            Read r = reads.get(k);
            if (r.orientation() != null) {
                continue;
            }
            float[] box = boxes.get(k);
            double h = height(box);
            double w = Math.hypot(box[2] - box[0], box[3] - box[1]);
            int[] cuts = null;
            boolean severalLines = false;
            // A box over several lines in a close-packed table cell (no blank row between them), read poorly or not
            // at all: cut at the faintest rows into as many lines as its height holds (kordoc 4.25.24).
            if (r.score() < MULTI_LINE_UNSURE && h >= MULTI_LINE_HEIGHT * usual && w >= 2 * usual && h < w * 2) {
                BufferedImage crop = crop(image, box);
                int n = (int) Math.min(4, Math.round(h / usual));
                for (int lines = n; lines >= 2 && cuts == null; lines--) {
                    cuts = valleyRows(crop, lines);
                }
                severalLines = cuts != null;
            }
            if (cuts == null && r.score() >= MIN_SCORE && r.score() < TWO_LINES_UNSURE && h > TWO_LINES_HEIGHT * usual
                    && r.text().chars().anyMatch(c -> isHangul((char) c))) {
                int cut = valleyRow(crop(image, box));
                if (cut > 0) {
                    cuts = new int[] {cut};
                }
            }
            if (cuts == null) {
                continue;
            }
            BufferedImage crop = crop(image, box);
            which.add(k);
            many.add(severalLines);
            int[] edges = new int[cuts.length + 2];
            System.arraycopy(cuts, 0, edges, 1, cuts.length);
            edges[edges.length - 1] = crop.getHeight();
            cutsOf.add(edges);
            for (int i = 0; i + 1 < edges.length; i++) {
                addCrop(crops, sizes, ways, crop.getSubimage(0, edges[i], crop.getWidth(), edges[i + 1] - edges[i]),
                        new Way(k, Way.ACROSS, null));
            }
        }
        if (which.isEmpty()) {
            return;
        }
        Read[] parts = new Read[crops.size()];
        recognize(crops, sizes, parts);
        int[] first = new int[which.size()];
        for (int i = 1; i < which.size(); i++) {
            first[i] = first[i - 1] + cutsOf.get(i - 1).length - 1;
        }
        // From the last to the first, so that putting the lower parts in after their upper one moves no index still to come.
        for (int i = which.size() - 1; i >= 0; i--) {
            int k = which.get(i);
            int[] edges = cutsOf.get(i);
            int count = edges.length - 1;
            float was = reads.get(k).score();
            Read[] read = java.util.Arrays.copyOfRange(parts, first[i], first[i] + count);
            boolean blank = java.util.Arrays.stream(read).anyMatch(p -> p == null || p.text().isBlank());
            if (blank) {
                continue;
            }
            double least = java.util.Arrays.stream(read).mapToDouble(Read::score).min().orElse(0);
            double mean = java.util.Arrays.stream(read).mapToDouble(Read::score).average().orElse(0);
            boolean better = many.get(i)
                    ? least >= MULTI_LINE_SURE && mean >= was + MULTI_LINE_GAIN
                    : least >= Math.max(TWO_LINES_SURE, was + TWO_LINES_GAIN);
            if (!better) {
                continue;
            }
            float[] rest = boxes.get(k);
            int top = 0;
            List<float[]> pieces = new ArrayList<>();
            for (int c = 1; c < count; c++) {
                float share = (float) (edges[c] - top) / Math.max(1, edges[count] - top);
                float[][] cut = cutBox(rest, Math.min(0.95f, Math.max(0.05f, share)));
                pieces.add(cut[0]);
                rest = cut[1];
                top = edges[c];
            }
            pieces.add(rest);
            boxes.set(k, pieces.get(0));
            reads.set(k, read[0]);
            for (int c = 1; c < count; c++) {
                boxes.add(k + c, pieces.get(c));
                reads.add(k + c, read[c]);
            }
        }
    }

    /** A box this much higher than the page's usual line may hold several lines, cut without a blank row between. */
    private static final double MULTI_LINE_HEIGHT = 1.8;
    /** ... when read less surely than this. */
    private static final float MULTI_LINE_UNSURE = 0.75f;
    /** Its lines must each be read this surely, and on average this much surer than the whole, to take its place. */
    private static final float MULTI_LINE_SURE = 0.9f;
    private static final float MULTI_LINE_GAIN = 0.15f;
    /** A row between two lines has at most this share of a line's usual ink. */
    private static final double VALLEY_MAX = 0.35;

    /**
     * Where a picture of {@code lines} lines of text, packed with no blank row between them, parts into them: near
     * each j/lines of its height (within 30% of a line), the row with the least ink (three rows evened out), the
     * columns of a cell's upright borders left out; null when one of those rows has more than {@link #VALLEY_MAX} of a
     * line's usual ink (kordoc's valleyBands).
     */
    static int[] valleyRows(BufferedImage crop, int lines) {
        int w = crop.getWidth();
        int h = crop.getHeight();
        if (lines < 2 || h < lines * 8 || w < 8) {
            return null;
        }
        boolean[] ink = new boolean[w * h];
        int[] column = new int[w];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            crop.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0; x < w; x++) {
                int luma = (((row[x] >> 16) & 0xff) * 299 + ((row[x] >> 8) & 0xff) * 587 + (row[x] & 0xff) * 114) / 1000;
                if (luma < LINE_INK) {
                    ink[y * w + x] = true;
                    column[x]++;
                }
            }
        }
        double[] rows = new double[h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                // A column inked nearly all the way down is a cell's border, not letters.
                if (ink[y * w + x] && column[x] < h * 0.85) {
                    rows[y]++;
                }
            }
        }
        double[] inked = java.util.Arrays.stream(rows).filter(v -> v > 0).sorted().toArray();
        if (inked.length == 0) {
            return null;
        }
        double median = inked[inked.length / 2];
        int[] cuts = new int[lines - 1];
        for (int j = 1; j < lines; j++) {
            double centre = (double) h * j / lines;
            double reach = (double) h / lines * 0.3;
            int best = -1;
            double bestInk = Double.MAX_VALUE;
            for (int y = Math.max(1, (int) Math.round(centre - reach)); y <= Math.min(h - 2, (int) Math.round(centre + reach)); y++) {
                double v = (rows[y - 1] + rows[y] + rows[y + 1]) / 3;
                if (v < bestInk) {
                    bestInk = v;
                    best = y;
                }
            }
            if (best < 0 || bestInk > median * VALLEY_MAX || (j > 1 && best <= cuts[j - 2])) {
                return null;
            }
            cuts[j - 1] = best;
        }
        return cuts;
    }

    private static double height(float[] box) {
        return Math.max(Math.hypot(box[6] - box[0], box[7] - box[1]), Math.hypot(box[4] - box[2], box[5] - box[3]));
    }

    /** The box cut across at this share of its height: its upper and its lower part. */
    static float[][] cutBox(float[] b, float share) {
        float lx = b[0] + (b[6] - b[0]) * share;
        float ly = b[1] + (b[7] - b[1]) * share;
        float rx = b[2] + (b[4] - b[2]) * share;
        float ry = b[3] + (b[5] - b[3]) * share;
        return new float[][] {{b[0], b[1], b[2], b[3], rx, ry, lx, ly}, {lx, ly, rx, ry, b[4], b[5], b[6], b[7]}};
    }

    /**
     * The row where a picture of two lines of text parts into its lines: the row with the least ink in its middle
     * (30 - 70 % down), when that is next to none beside the ink of the lines above and below it; 0 when the
     * picture is one line (letters all the way down, no such row).
     */
    static int valleyRow(BufferedImage crop) {
        int w = crop.getWidth();
        int h = crop.getHeight();
        if (h < 16 || w < 8) {
            return 0;
        }
        int[] ink = new int[h];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            crop.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0; x < w; x++) {
                int luma = (((row[x] >> 16) & 0xff) * 299 + ((row[x] >> 8) & 0xff) * 587 + (row[x] & 0xff) * 114) / 1000;
                if (luma < LINE_INK) {
                    ink[y]++;
                }
            }
        }
        int best = -1;
        for (int y = (int) (h * 0.3); y <= (int) (h * 0.7); y++) {
            if (best < 0 || ink[y] < ink[best]) {
                best = y;
            }
        }
        int above = 0;
        int below = 0;
        for (int y = 0; y < best; y++) {
            above = Math.max(above, ink[y]);
        }
        for (int y = best + 1; y < h; y++) {
            below = Math.max(below, ink[y]);
        }
        // Lines of letters on both sides, and next to nothing between them.
        int lines = Math.min(above, below);
        return lines >= 4 && ink[best] * 5 <= lines ? best : 0;
    }

    /** A number read on its own ("18.1", "1,250", "-3"), with nothing else on its line. */
    private static final java.util.regex.Pattern NUMBER =
            java.util.regex.Pattern.compile("^[-−]?\\d{1,3}(?:,\\d{3})*(?:\\.\\d+)?$|^[-−]?\\d+(?:\\.\\d+)?$");
    private static final java.util.regex.Pattern DECIMAL = java.util.regex.Pattern.compile("^[-−]?[\\d,]*\\d\\.\\d+$");
    /** How much wider a number is laid out when read again for its decimal point (kordoc NUMBER_STRETCH). */
    private static final double[] NUMBER_STRETCH = {1.6, 2.2};

    /**
     * Decimal points lost: in a narrow figure font the point sits so close to its digits that the reader drops it
     * ("12.1" read "121"). Where most of the page's numbers have a point (at least five numbers, 60 % with one),
     * a number without one is read again laid out wider; the new reading is taken when it has a point, holds the
     * digits read before in their order with at most one more, and is read nearly as surely. After kordoc's
     * rereadDecimalPair (MIT), for numbers on their own as a table's column has them.
     */
    private void rereadDecimals(BufferedImage image, List<float[]> boxes, Read[] reads) throws OrtException {
        List<Integer> numbers = new ArrayList<>();
        int dotted = 0;
        for (int k = 0; k < reads.length; k++) {
            Read r = reads[k];
            if (r == null || r.orientation() != null || r.score() < MIN_SCORE) {
                continue;
            }
            String t = r.text().strip();
            if (NUMBER.matcher(t).matches()) {
                numbers.add(k);
                if (DECIMAL.matcher(t).matches()) {
                    dotted++;
                }
            }
        }
        if (numbers.size() < 5 || dotted < numbers.size() * 0.6) {
            return;
        }
        List<Integer> undotted = new ArrayList<>();
        for (int k : numbers) {
            if (!DECIMAL.matcher(reads[k].text().strip()).matches()) {
                undotted.add(k);
            }
        }
        for (double stretch : NUMBER_STRETCH) {
            if (undotted.isEmpty()) {
                return;
            }
            List<int[]> crops = new ArrayList<>();
            List<int[]> sizes = new ArrayList<>();
            List<Way> ways = new ArrayList<>();
            for (int k : undotted) {
                BufferedImage crop = crop(image, boxes.get(k));
                addCrop(crops, sizes, ways, scaled(crop, (int) Math.round(crop.getWidth() * stretch), crop.getHeight()),
                        new Way(k, Way.ACROSS, null));
            }
            Read[] again = new Read[crops.size()];
            recognize(crops, sizes, again);
            List<Integer> still = new ArrayList<>();
            for (int i = 0; i < undotted.size(); i++) {
                int k = undotted.get(i);
                String fixed = again[i] != null && again[i].score() >= reads[k].score() - 0.05f
                        ? withDecimal(reads[k].text(), again[i].text()) : null;
                if (fixed == null) {
                    still.add(k);
                } else {
                    // The places along the line stay those of the first reading: the same box, one letter more.
                    reads[k] = new Read(fixed, reads[k].score(), spread(fixed.length()), null);
                }
            }
            undotted = still;
        }
    }

    /** A line that may be an amount with a mark before it: the reader makes a letter or a digit of the mark, or nothing. */
    private static final java.util.regex.Pattern MAYBE_MARKED = java.util.regex.Pattern.compile("^\\D{0,2}\\d.*");
    /** A number read again must be read nearly as surely as before. */
    private static final float REREAD_TOLERANCE = 0.05f;

    /** Left out by the line's box, a mark is looked for this many of its heights to its left. */
    private static final double MARK_REACH = 1.5;

    /**
     * Amounts with a △ or ▲ before them ({@link Amounts#leadingTriangle}): the rest of the line is read again without
     * the mark, which may have been read as a digit, and the mark put before it. A box that left the mark out is made
     * to take it in.
     *
     * @return for each line the picture of what follows its mark; null for a line without one
     */
    private BufferedImage[] rereadMarked(BufferedImage image, List<float[]> boxes, Read[] reads) throws OrtException {
        BufferedImage[] after = new BufferedImage[reads.length];
        List<Integer> marked = new ArrayList<>();
        List<Amounts.Triangle> marks = new ArrayList<>();
        List<float[]> marksBoxes = new ArrayList<>();
        List<int[]> crops = new ArrayList<>();
        List<int[]> sizes = new ArrayList<>();
        List<Way> ways = new ArrayList<>();
        List<BufferedImage> rests = new ArrayList<>();
        for (int k = 0; k < reads.length; k++) {
            Read r = reads[k];
            if (r == null || r.orientation() != null || r.score() < MIN_SCORE || !MAYBE_MARKED.matcher(r.text().strip()).matches()) {
                continue;
            }
            float[] box = boxes.get(k);
            BufferedImage crop = crop(image, box);
            Amounts.Triangle mark = Amounts.leadingTriangle(crop);
            if (mark == null && Amounts.digit(r.text().strip().charAt(0))) {
                box = reachingLeft(boxes, k);
                if (box != null) {
                    crop = crop(image, box);
                    mark = Amounts.leadingTriangle(crop);
                }
            }
            if (mark == null || mark.x1() + 1 >= crop.getWidth() - crop.getHeight() / 2) {
                continue;
            }
            BufferedImage rest = afterMark(crop, mark);
            marked.add(k);
            marks.add(mark);
            marksBoxes.add(box);
            rests.add(rest);
            addCrop(crops, sizes, ways, rest, new Way(k, Way.ACROSS, null));
        }
        if (marked.isEmpty()) {
            return after;
        }
        Read[] again = new Read[crops.size()];
        recognize(crops, sizes, again);
        for (int i = 0; i < again.length; i++) {
            int k = marked.get(i);
            Read rest = again[i];
            if (rest == null || !Amounts.followsMark(reads[k].text(), rest.text())
                    || (rest.score() < reads[k].score() - REREAD_TOLERANCE && !reads[k].text().strip().endsWith(rest.text()))) {
                continue;
            }
            Amounts.Triangle mark = marks.get(i);
            int height = rests.get(i).getHeight();
            int margin = markMargin(height);
            float restWidth = rests.get(i).getWidth();
            float width = mark.x1() + 1 - margin + restWidth;
            float[] at = new float[rest.centers().length + 1];
            at[0] = (mark.x0() + mark.x1()) / 2f / width;
            for (int c = 1; c < at.length; c++) {
                at[c] = Math.max(at[0], (mark.x1() + 1 - margin + rest.centers()[c - 1] * restWidth) / width);
            }
            after[k] = rests.get(i);
            boxes.set(k, marksBoxes.get(i));
            reads[k] = new Read(mark.mark() + rest.text(), rest.score(), at, null);
        }
        return after;
    }

    /** Paper left of the number once its mark is gone: read right from the picture's edge it is read less surely. */
    private static int markMargin(int height) {
        return Math.max(3, height / 6);
    }

    /** The line's picture from behind the mark on, with a margin of paper. */
    private static BufferedImage afterMark(BufferedImage crop, Amounts.Triangle mark) {
        int cut = mark.x1() + 1;
        int margin = markMargin(crop.getHeight());
        BufferedImage rest = new BufferedImage(crop.getWidth() - cut + margin, crop.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rest.createGraphics();
        g.setColor(new Color(mark.paper(), mark.paper(), mark.paper()));
        g.fillRect(0, 0, rest.getWidth(), rest.getHeight());
        g.drawImage(crop, margin - cut, 0, null);
        g.fillRect(0, 0, margin, rest.getHeight());
        g.dispose();
        return rest;
    }

    /** The line's box with a mark's room to its left; null when another line is there, or the page ends. */
    private static float[] reachingLeft(List<float[]> boxes, int k) {
        float[] b = boxes.get(k);
        double width = Math.hypot(b[2] - b[0], b[3] - b[1]);
        double height = Math.hypot(b[6] - b[0], b[7] - b[1]);
        double reach = height * MARK_REACH;
        if (width < 1 || Math.min(b[0], b[6]) < reach) {
            return null;
        }
        float dx = (float) ((b[2] - b[0]) / width * reach);
        float dy = (float) ((b[3] - b[1]) / width * reach);
        float[] wide = {b[0] - dx, b[1] - dy, b[2], b[3], b[4], b[5], b[6] - dx, b[7] - dy};
        for (int j = 0; j < boxes.size(); j++) {
            float[] o = boxes.get(j);
            if (j != k && Math.max(o[2], o[4]) > Math.min(wide[0], wide[6]) && Math.min(o[0], o[6]) < Math.min(b[0], b[6])
                    && Math.max(o[5], o[7]) > b[1] + height * 0.2 && Math.min(o[1], o[3]) < b[1] + height * 0.8) {
                return null;
            }
        }
        return wide;
    }

    /** Amounts whose thousands separators are out of place are read again laid out wider ({@link Amounts#regrouped}). */
    private void rereadAmounts(BufferedImage image, List<float[]> boxes, Read[] reads, BufferedImage[] afterMarks)
            throws OrtException {
        List<Integer> wrong = new ArrayList<>();
        for (int k = 0; k < reads.length; k++) {
            Read r = reads[k];
            if (r != null && r.orientation() == null && r.score() >= MIN_SCORE
                    && Amounts.misgrouped(r.text().substring(afterMarks[k] != null ? 1 : 0))) {
                wrong.add(k);
            }
        }
        for (double stretch : NUMBER_STRETCH) {
            if (wrong.isEmpty()) {
                return;
            }
            List<int[]> crops = new ArrayList<>();
            List<int[]> sizes = new ArrayList<>();
            List<Way> ways = new ArrayList<>();
            for (int k : wrong) {
                BufferedImage number = afterMarks[k] != null ? afterMarks[k] : crop(image, boxes.get(k));
                addCrop(crops, sizes, ways, scaled(number, (int) Math.round(number.getWidth() * stretch), number.getHeight()),
                        new Way(k, Way.ACROSS, null));
            }
            Read[] again = new Read[crops.size()];
            recognize(crops, sizes, again);
            List<Integer> still = new ArrayList<>();
            for (int i = 0; i < again.length; i++) {
                int k = wrong.get(i);
                String mark = reads[k].text().substring(0, afterMarks[k] != null ? 1 : 0);
                String fixed = again[i] != null && again[i].score() >= reads[k].score() - REREAD_TOLERANCE
                        ? Amounts.regrouped(reads[k].text().substring(mark.length()), again[i].text()) : null;
                if (fixed == null) {
                    still.add(k);
                } else {
                    String text = mark + fixed;
                    reads[k] = new Read(text, reads[k].score(), spread(text.length()), null);
                }
            }
            wrong = still;
        }
    }

    /** The number read again, if it is the first with its decimal point found; null otherwise. */
    static String withDecimal(String original, String reread) {
        String r = reread.strip();
        if (!DECIMAL.matcher(r).matches()) {
            return null;
        }
        String a = original.replaceAll("\\D", "");
        String b = r.replaceAll("\\D", "");
        int i = 0;
        for (int j = 0; j < b.length() && i < a.length(); j++) {
            if (b.charAt(j) == a.charAt(i)) {
                i++;
            }
        }
        return i == a.length() && b.length() - a.length() <= 1 ? r : null;
    }

    /** Places along the line for n letters, spread evenly (centres, 0 - 1). */
    private static float[] spread(int n) {
        float[] at = new float[n];
        for (int i = 0; i < n; i++) {
            at[i] = (i + 0.5f) / n;
        }
        return at;
    }

    /**
     * Quarter turns clockwise (0, 90, 180 or 270) that set the page's text upright - for a sheet scanned on its
     * side or upside down; 0 when it is upright or cannot be told. Lines found mostly standing (taller than wide)
     * say the page lies on its side; which way, and whether a page of lying lines is upside down, the reader tells:
     * the longest lines are read both ways and the way it reads far more surely wins.
     */
    public synchronized int uprightTurn(BufferedImage picture) throws OrtException {
        BufferedImage image = picture;
        if (Math.max(picture.getWidth(), picture.getHeight()) > MAX_SIDE) {
            double scale = (double) MAX_SIDE / Math.max(picture.getWidth(), picture.getHeight());
            image = scaled(picture, (int) (picture.getWidth() * scale), (int) (picture.getHeight() * scale));
        }
        // Looking for the lines is most of the work, and it goes by the picture's size: the middle half of the page
        // has lines enough on most pages; the whole page is looked at only when it has not.
        int h = image.getHeight();
        if (h >= ORIENT_BAND_MIN_PX) {
            Integer turn = turnOf(image.getSubimage(0, h / 4, image.getWidth(), h / 2));
            if (turn != null) {
                return turn;
            }
        }
        Integer turn = turnOf(image);
        return turn == null ? 0 : turn;
    }

    /** The turn told from this picture's lines; null when it has too few lines to tell. */
    private Integer turnOf(BufferedImage image) throws OrtException {
        int width = image.getWidth();
        int height = image.getHeight();
        long t0 = System.nanoTime();
        List<float[]> found = detect(image.getRGB(0, 0, width, height, null, 0, width), width, height, 1);
        log.debug("way up {}x{}: lines found in {} ms", width, height, (System.nanoTime() - t0) / 1_000_000);
        return turnOfBoxes(image, found);
    }

    /** The turn told from the lines found on the picture; null when they are too few to tell. */
    private Integer turnOfBoxes(BufferedImage image, List<float[]> found) throws OrtException {
        List<float[]> boxes = new ArrayList<>(found);
        List<BufferedImage> lying = new ArrayList<>();
        List<BufferedImage> standing = new ArrayList<>();
        boxes.sort(Comparator.comparingDouble(b -> -Math.max(Math.hypot(b[2] - b[0], b[3] - b[1]),
                Math.hypot(b[6] - b[0], b[7] - b[1]))));
        for (float[] box : boxes) {
            // Only the first few of each kind are read: the rest need not even be cut out.
            if (lying.size() >= ORIENT_LINES && standing.size() >= ORIENT_LINES) {
                break;
            }
            double across = Math.hypot(box[2] - box[0], box[3] - box[1]);
            double down = Math.hypot(box[6] - box[0], box[7] - box[1]);
            boolean lies = across >= ORIENT_SHAPE * down && across >= ORIENT_MIN_PX;
            boolean stands = down >= ORIENT_SHAPE * across && down >= ORIENT_MIN_PX;
            if ((lies && lying.size() < ORIENT_LINES) || (stands && standing.size() < ORIENT_LINES)) {
                BufferedImage crop = crop(image, box);
                if (crop.getWidth() >= ORIENT_SHAPE * crop.getHeight() && crop.getWidth() >= ORIENT_MIN_PX) {
                    // A dozen letters tell which way up a line is as well as the whole line does, and reading
                    // costs by the line's length: a long line gives its first part only.
                    int part = (int) (ORIENT_PART * crop.getHeight());
                    lying.add(crop.getWidth() > part ? crop.getSubimage(0, 0, part, crop.getHeight()) : crop);
                } else if (crop.getHeight() >= ORIENT_SHAPE * crop.getWidth() && crop.getHeight() >= ORIENT_MIN_PX) {
                    int part = (int) (ORIENT_PART * crop.getWidth());
                    standing.add(crop.getHeight() > part ? crop.getSubimage(0, 0, crop.getWidth(), part) : crop);
                }
            }
        }
        boolean onItsSide = standing.size() >= ORIENT_MIN_LINES && standing.size() > 2 * lying.size();
        List<BufferedImage> lines = onItsSide ? standing : lying;
        if (lines.size() < ORIENT_MIN_LINES) {
            return null;
        }
        lines = lines.subList(0, Math.min(ORIENT_LINES, lines.size()));
        // Lying lines: as they are (0) or upside down (180). Standing ones: what runs upwards, turned a quarter
        // right, reads when the page is turned 90 clockwise; what runs downwards, turned left, at 270.
        double first = sureness(lines, onItsSide ? l -> turned(l, false) : l -> l);
        if (!onItsSide && first > 1 - ORIENT_MARGIN) {
            // Read this surely as it lies, no reading upside down can be surer by the margin it takes: the usual
            // page, upright, is told with half the reading.
            return 0;
        }
        double second = sureness(lines, onItsSide ? l -> turned(l, true) : OcrEngine::upsideDown);
        if (onItsSide) {
            return Math.max(first, second) < ORIENT_SURE ? 0 : first >= second ? 90 : 270;
        }
        return second >= ORIENT_SURE && second > first + ORIENT_MARGIN ? 180 : 0;
    }

    /** How surely the reader reads the lines laid out so: the mean score, weighted by the letters read. */
    private double sureness(List<BufferedImage> lines, java.util.function.UnaryOperator<BufferedImage> layout)
            throws OrtException {
        List<int[]> crops = new ArrayList<>();
        List<int[]> sizes = new ArrayList<>();
        List<Way> ways = new ArrayList<>();
        for (int k = 0; k < lines.size(); k++) {
            addCrop(crops, sizes, ways, layout.apply(lines.get(k)), new Way(k, Way.ACROSS, null));
        }
        Read[] reads = new Read[crops.size()];
        recognize(crops, sizes, reads);
        double sum = 0;
        int letters = 0;
        for (Read read : reads) {
            int n = read.text().strip().length();
            sum += read.score() * n;
            letters += n;
        }
        return letters == 0 ? 0 : sum / letters;
    }

    private static BufferedImage upsideDown(BufferedImage picture) {
        int w = picture.getWidth();
        int h = picture.getHeight();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                out.setRGB(w - 1 - x, h - 1 - y, picture.getRGB(x, y));
            }
        }
        return out;
    }

    /**
     * The boxes, with those that are letters of one column joined: a label written down the page with wide gaps
     * between its letters is found as a box per letter or two (대 / 표자), and read like that it says nothing
     * sensible. Two boxes are one column when both are no wider than tall (no horizontal word), about as wide as
     * each other, one right under the other, less than a letter apart - and no table rule runs between them:
     * cells of a table one under the other (남 / 여) are not one label.
     *
     * @param rgb   the picture the boxes were found on, row by row
     * @param width its width
     */
    static List<float[]> joinColumns(List<float[]> boxes, int[] rgb, int width) {
        List<float[]> rects = new ArrayList<>(boxes.size());
        for (float[] box : boxes) {
            float left = Math.min(Math.min(box[0], box[2]), Math.min(box[4], box[6]));
            float right = Math.max(Math.max(box[0], box[2]), Math.max(box[4], box[6]));
            float top = Math.min(Math.min(box[1], box[3]), Math.min(box[5], box[7]));
            float bottom = Math.max(Math.max(box[1], box[3]), Math.max(box[5], box[7]));
            rects.add(new float[] {left, top, right, bottom});
        }
        boolean[] gone = new boolean[boxes.size()];
        float[][] joined = new float[boxes.size()][];
        boolean any = false;
        for (int a = 0; a < rects.size(); a++) {
            if (gone[a] || !columnLike(rects.get(a))) {
                continue;
            }
            float[] column = rects.get(a).clone();
            boolean grew = true;
            while (grew) {
                grew = false;
                for (int b = 0; b < rects.size(); b++) {
                    if (b != a && !gone[b] && columnLike(rects.get(b)) && sameColumn(column, rects.get(b))
                            && !ruleBetween(column, rects.get(b), rgb, width)) {
                        float[] r = rects.get(b);
                        column = new float[] {Math.min(column[0], r[0]), Math.min(column[1], r[1]),
                                Math.max(column[2], r[2]), Math.max(column[3], r[3])};
                        gone[b] = true;
                        joined[a] = column;
                        grew = true;
                        any = true;
                    }
                }
            }
        }
        if (!any) {
            return boxes;
        }
        List<float[]> out = new ArrayList<>(boxes.size());
        for (int k = 0; k < boxes.size(); k++) {
            if (gone[k]) {
                continue;
            }
            float[] r = joined[k];
            out.add(r == null ? boxes.get(k) : new float[] {r[0], r[1], r[2], r[1], r[2], r[3], r[0], r[3]});
        }
        return out;
    }

    /** No wider than tall: a letter, or letters one under the other - not a word written across. */
    private static boolean columnLike(float[] r) {
        return r[2] - r[0] <= 1.25f * (r[3] - r[1]);
    }

    /**
     * Whether a line runs across between the middles of the column and {@code r} (a table rule) over nearly all
     * of their common width. The boxes are drawn wide enough to take in a rule close to the letters, so it is
     * looked for from middle to middle, not only in the gap between them; the boxes' margins keep letters from
     * reaching that far across.
     */
    private static boolean ruleBetween(float[] column, float[] r, int[] rgb, int width) {
        int height = rgb.length / Math.max(width, 1);
        boolean below = r[1] >= column[1];
        float upperMiddle = below ? (column[1] + column[3]) / 2 : (r[1] + r[3]) / 2;
        float lowerMiddle = below ? (r[1] + r[3]) / 2 : (column[1] + column[3]) / 2;
        int from = (int) Math.ceil(upperMiddle);
        int to = (int) Math.floor(lowerMiddle);
        int left = (int) Math.ceil(Math.max(column[0], r[0]));
        int right = (int) Math.floor(Math.min(column[2], r[2]));
        if (right <= left) {
            return false;
        }
        for (int y = Math.max(0, from); y <= Math.min(height - 1, to); y++) {
            int dark = 0;
            for (int x = Math.max(0, left); x < Math.min(width, right); x++) {
                int p = rgb[y * width + x];
                if (((p >> 16 & 0xFF) * 299 + (p >> 8 & 0xFF) * 587 + (p & 0xFF) * 114) / 1000 < RULE_DARKNESS) {
                    dark++;
                }
            }
            if (dark >= 0.9 * (right - left)) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code r} lies right above or under the column, about as wide and less than a letter away. */
    private static boolean sameColumn(float[] column, float[] r) {
        float cw = column[2] - column[0];
        float rw = r[2] - r[0];
        if (Math.min(cw, rw) < 0.65f * Math.max(cw, rw)) {
            return false;
        }
        float overlap = Math.min(column[2], r[2]) - Math.max(column[0], r[0]);
        if (overlap < 0.7f * Math.min(cw, rw)) {
            return false;
        }
        float gap = Math.max(r[1] - column[3], column[1] - r[3]);
        return gap < Math.min(cw, rw);
    }

    /** What the reader made of one line; {@code centers} and {@code orientation} as in {@link OcrLine}. */
    private record Read(String text, float score, float[] centers, String orientation) {
    }

    /**
     * The reading of a vertical line: turned downwards, turned upwards, or its letters set side by side. The
     * reader knows letters lying on their side nearly as well as upright ones, so a sure side-by-side reading says
     * nothing about the order of a turned line: read side by side, a line running upwards comes out backwards.
     * <ul>
     * <li>Side by side has the letters of the downward reading: taken, with their places and without the spaces
     * the gaps between letters one under the other make when turned.
     * <li>Side by side has them backwards of the upward reading: a line turned left; the upward reading.
     * <li>Side by side has as many letters as stand one under the other and the turned reading does not (it
     * missed some, as a turned short label often does): side by side.
     * <li>Otherwise the surer turned reading, unless only side by side is sure.
     * </ul>
     *
     * @param letters how many letters stand one under the other in the picture
     */
    private static Read vertical(Read down, Read up, Read stacked, int letters) {
        Read turned = up != null && up.score() > down.score() ? up : down;
        if (stacked == null) {
            return turned;
        }
        String side = stacked.text();
        if (side.equals(down.text().replace(" ", ""))) {
            return stacked;
        }
        if (up != null && new StringBuilder(side).reverse().toString().equals(up.text().replace(" ", ""))) {
            return up;
        }
        boolean sideCounts = side.codePointCount(0, side.length()) == letters;
        String turnedLetters = turned.text().replace(" ", "");
        boolean turnedCounts = turnedLetters.codePointCount(0, turnedLetters.length()) == letters;
        if (sideCounts && !turnedCounts && stacked.score() >= SURE) {
            return stacked;
        }
        return turned.score() < SURE && stacked.score() >= SURE ? stacked : turned;
    }

    private static void addCrop(List<int[]> crops, List<int[]> sizes, List<Way> ways, BufferedImage crop, Way way) {
        crops.add(crop.getRGB(0, 0, crop.getWidth(), crop.getHeight(), null, 0, crop.getWidth()));
        sizes.add(new int[] {crop.getWidth(), crop.getHeight()});
        ways.add(way);
    }

    /**
     * How a line's picture was laid out for the reader. {@code fromTop} turns where its letters were seen into
     * places along the line as {@link OcrLine#centers()} gives them: from the left, or for a vertical line from
     * the top.
     */
    private record Way(int box, int kind, Stacked stacked) {
        static final int ACROSS = 0;
        static final int DOWN = 1;
        static final int UP = 2;
        static final int STACKED = 3;
        /** Across, with its edges painted out ({@link EdgeTrim}): the same box, the same places. */
        static final int TRIMMED = 4;

        Read fromTop(Read read) {
            float[] at = read.centers().clone();
            String text = read.text();
            if (kind == UP) {
                for (int i = 0; i < at.length; i++) {
                    at[i] = 1 - at[i];
                }
            } else if (kind == STACKED) {
                for (int i = 0; i < at.length; i++) {
                    at[i] = stacked.fromTop(at[i]);
                }
                // Letters set one under the other have no spaces between words to see.
                StringBuilder letters = new StringBuilder();
                List<Float> kept = new ArrayList<>();
                for (int i = 0; i < text.length(); i++) {
                    if (text.charAt(i) != ' ') {
                        letters.append(text.charAt(i));
                        kept.add(at[i]);
                    }
                }
                text = letters.toString();
                at = new float[kept.size()];
                for (int i = 0; i < at.length; i++) {
                    at[i] = kept.get(i);
                }
            }
            return new Read(text, read.score(), at, kind == DOWN ? OcrLine.DOWN : kind == UP ? OcrLine.UP
                    : kind == STACKED ? OcrLine.STACKED : null);
        }
    }

    /**
     * A vertical line of upright letters, one under the other, set side by side as a horizontal line the reader
     * knows how to read. The letters are found by the rows of ink between empty rows; pieces of one letter (the
     * parts of 흐) are joined while together they are no taller than a letter is wide.
     *
     * @param image  the letters side by side
     * @param starts for every letter, the first row it has in the vertical picture
     * @param ends   for every letter, the row after its last
     * @param lefts  for every letter, its first column in {@code image}
     * @param rights for every letter, the column after its last in {@code image}
     */
    record Stacked(BufferedImage image, int height, int[] starts, int[] ends, int[] lefts, int[] rights) {

        /** Summed difference of the colour channels from the background from which a pixel is ink. */
        private static final int INK = 120;

        /** Null when there are not at least two letters one under the other. */
        static Stacked of(BufferedImage vertical) {
            int w = vertical.getWidth();
            int h = vertical.getHeight();
            int background = edgeColour(vertical);
            int[] inkInRow = new int[h];
            int left = w;
            int right = -1;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    if (difference(vertical.getRGB(x, y), background) > INK) {
                        inkInRow[y]++;
                        left = Math.min(left, x);
                        right = Math.max(right, x);
                    }
                }
            }
            if (right < left) {
                return null;
            }
            int letterWidth = right - left + 1;
            List<int[]> pieces = new ArrayList<>();
            for (int y = 0; y < h; y++) {
                if (inkInRow[y] > 0 && (y == 0 || inkInRow[y - 1] == 0)) {
                    pieces.add(new int[] {y, y + 1});
                } else if (inkInRow[y] > 0) {
                    pieces.getLast()[1] = y + 1;
                }
            }
            List<int[]> letters = new ArrayList<>();
            for (int[] piece : pieces) {
                int[] last = letters.isEmpty() ? null : letters.getLast();
                if (last != null && piece[1] - last[0] <= 1.1 * letterWidth) {
                    last[1] = piece[1];
                } else {
                    letters.add(piece.clone());
                }
            }
            if (letters.size() < 2) {
                return null;
            }

            int pad = Math.max(2, letterWidth / 4);
            int gap = Math.max(2, letterWidth / 5);
            int tallest = letters.stream().mapToInt(l -> l[1] - l[0]).max().orElse(letterWidth);
            int outHeight = Math.max(letterWidth, tallest) + 2 * pad;
            int outWidth = 2 * pad + letters.size() * letterWidth + (letters.size() - 1) * gap;
            BufferedImage out = new BufferedImage(outWidth, outHeight, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            int[] starts = new int[letters.size()];
            int[] ends = new int[letters.size()];
            int[] lefts = new int[letters.size()];
            int[] rights = new int[letters.size()];
            try {
                g.setColor(new Color(background));
                g.fillRect(0, 0, outWidth, outHeight);
                for (int i = 0; i < letters.size(); i++) {
                    int[] l = letters.get(i);
                    int x = pad + i * (letterWidth + gap);
                    int y = (outHeight - (l[1] - l[0])) / 2;
                    g.drawImage(vertical.getSubimage(left, l[0], letterWidth, l[1] - l[0]), x, y, null);
                    starts[i] = l[0];
                    ends[i] = l[1];
                    lefts[i] = x;
                    rights[i] = x + letterWidth;
                }
            } finally {
                g.dispose();
            }
            return new Stacked(out, h, starts, ends, lefts, rights);
        }

        /** Where a place along the side-by-side line (0 to 1) is in the vertical picture, from its top (0 to 1). */
        float fromTop(float along) {
            double x = along * image.getWidth();
            int i = 0;
            while (i < lefts.length - 1 && x > (rights[i] + lefts[i + 1]) / 2.0) {
                i++;
            }
            double within = Math.max(0, Math.min(1, (x - lefts[i]) / (double) (rights[i] - lefts[i])));
            return (float) ((starts[i] + within * (ends[i] - starts[i])) / height);
        }

        /** The colour at the picture's edge: its background. */
        private static int edgeColour(BufferedImage image) {
            long r = 0;
            long g = 0;
            long b = 0;
            int n = 0;
            for (int x = 0; x < image.getWidth(); x++) {
                for (int y : new int[] {0, image.getHeight() - 1}) {
                    int rgb = image.getRGB(x, y);
                    r += rgb >> 16 & 0xFF;
                    g += rgb >> 8 & 0xFF;
                    b += rgb & 0xFF;
                    n++;
                }
            }
            return (int) (r / n) << 16 | (int) (g / n) << 8 | (int) (b / n);
        }

        private static int difference(int rgb, int other) {
            return Math.abs((rgb >> 16 & 0xFF) - (other >> 16 & 0xFF)) + Math.abs((rgb >> 8 & 0xFF) - (other >> 8 & 0xFF))
                    + Math.abs((rgb & 0xFF) - (other & 0xFF));
        }
    }

    /**
     * Runs the model with its output written straight into {@code out}. Taken from the library's own result it is
     * copied twice into new arrays, and what the reader gives for a few lines is tens of MB (every letter's
     * likelihood at every step): a page left the Java heap over 1 GB of them to clear away.
     */
    private void run(OrtSession model, String inputName, FloatBuffer in, long[] inShape, FloatBuffer out, long[] outShape)
            throws OrtException {
        try (OnnxTensor input = OnnxTensor.createTensor(env, in, inShape);
                OnnxTensor output = OnnxTensor.createTensor(env, out, outShape);
                OrtSession.Result result = model.run(Map.of(inputName, input),
                        Map.of(model.getOutputNames().iterator().next(), output))) {
            // The result is in out.
        }
    }

    /** How many steps the reader gives for a line laid out {@code width} pixels wide. */
    static int stepsOf(int width) {
        return (width + 3) / 8;
    }

    /** Room outside the Java heap for a model's input or output, used again for the next one and given back at once. */
    private static final class NativeFloats implements AutoCloseable {
        private Arena arena;
        private MemorySegment room = MemorySegment.NULL;

        /** Room for {@code n} floats, all 0. */
        FloatBuffer of(int n) {
            long bytes = (long) n * Float.BYTES;
            if (room.byteSize() < bytes) {
                close();
                arena = Arena.ofConfined();
                room = arena.allocate(bytes, 64);
            } else {
                room.asSlice(0, bytes).fill((byte) 0);
            }
            return room.asSlice(0, bytes).asByteBuffer().order(ByteOrder.nativeOrder()).asFloatBuffer();
        }

        @Override
        public void close() {
            if (arena != null) {
                arena.close();
                arena = null;
                room = MemorySegment.NULL;
            }
        }
    }

    private List<float[]> detect(int[] rgb, int width, int height, double boost) throws OrtException {
        double ratio = boost * (Math.min(width, height) < DET_MIN_SIDE ? (double) DET_MIN_SIDE / Math.min(width, height) : 1);
        int dw = (int) (Math.rint((int) (width * ratio) / 32.0) * 32);
        int dh = (int) (Math.rint((int) (height * ratio) / 32.0) * 32);
        if (dw <= 0 || dh <= 0) {
            return List.of();
        }
        float[] prob = new float[dw * dh];
        try (NativeFloats input = new NativeFloats(); NativeFloats output = new NativeFloats()) {
            FloatBuffer in = input.of(3 * dw * dh);
            putResized(rgb, width, height, dw, dh, in, 0, dw, dw * dh);
            FloatBuffer out = output.of(dw * dh);
            run(detector, detInput, in, new long[] {1, 3, dh, dw}, out, new long[] {1, 1, dh, dw});
            out.get(0, prob);
        }
        return TextBoxes.find(prob, dw, dh, width, height);
    }

    /**
     * The box cut out and turned straight (bicubic), as PaddleOCR's {@code get_rotate_crop_image}; a vertical
     * line stays standing, {@link #read} decides how to read it.
     */
    private static BufferedImage crop(BufferedImage image, float[] box) {
        double x0 = box[0];
        double y0 = box[1];
        int w = (int) Math.max(Math.hypot(box[2] - x0, box[3] - y0), Math.hypot(box[4] - box[6], box[5] - box[7]));
        int h = (int) Math.max(Math.hypot(box[6] - x0, box[7] - y0), Math.hypot(box[4] - box[2], box[5] - box[3]));
        w = Math.max(w, 1);
        h = Math.max(h, 1);
        // Map the box's top-left, top-right and bottom-left corners onto (0,0), (w,0) and (0,h).
        double ux = box[2] - x0;
        double uy = box[3] - y0;
        double vx = box[6] - x0;
        double vy = box[7] - y0;
        double det = ux * vy - uy * vx;
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            if (det != 0) {
                // diag(w, h) times the inverse of [u v]; pixel centres sit at +0.5 in Java2D.
                double a = w * vy / det;
                double b = -w * vx / det;
                double c = -h * uy / det;
                double d = h * ux / det;
                AffineTransform toBox = new AffineTransform();
                toBox.translate(0.5, 0.5);
                toBox.concatenate(new AffineTransform(a, c, b, d, 0, 0));
                toBox.translate(-x0 - 0.5, -y0 - 0.5);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.drawImage(image, toBox, null);
            }
        } finally {
            g.dispose();
        }
        return out;
    }

    /**
     * The picture turned a quarter: left, so what ran downwards runs left to right (as PaddleOCR turns a vertical
     * line), or right, so what ran upwards does.
     */
    private static BufferedImage turned(BufferedImage picture, boolean left) {
        int w = picture.getWidth();
        int h = picture.getHeight();
        BufferedImage turned = new BufferedImage(h, w, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (left) {
                    turned.setRGB(y, w - 1 - x, picture.getRGB(x, y));
                } else {
                    turned.setRGB(h - 1 - y, x, picture.getRGB(x, y));
                }
            }
        }
        return turned;
    }

    /**
     * A reading of a line and how likely it is (over all of the line's candidates given). The best one also says how
     * sure the reader was of each of its letters ({@code confidences}, one per char, 1 for a space; null for the
     * others): the unsure letters are the ones to check (kordoc's ocrChars).
     */
    public record Candidate(String text, double probability, List<Float> confidences) {
        public Candidate(String text, double probability) {
            this(text, probability, null);
        }
    }

    /** How many readings a candidate search keeps at each step, and how many classes it tries at each. */
    private static final int BEAM = 16;
    private static final int BEAM_CLASSES = 6;

    /**
     * The likeliest readings of one line's picture (upright, the line filling it), best first, at most {@code n},
     * each with its share of the likelihood of those found (kordoc's ocrLineCandidates: a CTC prefix beam search
     * over the reader's output). For the review of a line read with little confidence: "240,070" or "240.070".
     * The best one is laid out as recognition lays out its lines; the others take its spaces where they read the same
     * number of letters.
     */
    public synchronized List<Candidate> candidates(BufferedImage line, int n) throws OrtException {
        int w = line.getWidth();
        int h = line.getHeight();
        if (w < 2 || h < 2 || n < 1) {
            return List.of();
        }
        int[] rgb = line.getRGB(0, 0, w, h, null, 0, w);
        double ratio = Math.max((double) w / h, (double) REC_MIN_WIDTH / REC_HEIGHT);
        int width = (int) (REC_HEIGHT * ratio);
        int resized = Math.max((int) Math.min(Math.ceil(REC_HEIGHT * (double) w / h), width), 1);
        Reader by = reader;
        float[] probs = likelihoods(by, rgb, w, h, width, resized);
        int steps = stepsOf(width);
        Read best = decode(by, FloatBuffer.wrap(probs), 0, steps, (double) width / steps / resized);
        if (best.score() < HAND_UNSURE) {
            // As recognition chose between the two readers.
            float[] handProbs = likelihoods(handwriting(), rgb, w, h, width, resized);
            Read hand = decode(handwriting(), FloatBuffer.wrap(handProbs), 0, steps, (double) width / steps / resized);
            if (handwritten(best.text(), best.score(), hand.text(), hand.score(), HAND_MARGIN)) {
                by = handwriting();
                probs = handProbs;
                best = hand;
            }
        }
        int classes = by.classes();
        List<Float> bestConfidences = letterConfidences(by, probs, steps, best.text());
        List<Candidate> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        String bestLetters = best.text().replace(" ", "");
        for (Map.Entry<List<Integer>, Double> beam : beamSearch(probs, steps, classes)) {
            StringBuilder letters = new StringBuilder();
            for (int c : beam.getKey()) {
                if (!by.character(c).isBlank()) {
                    letters.append(by.character(c));
                }
            }
            String text = letters.toString().equals(bestLetters) ? best.text() : laidOutLike(best.text(), letters.toString());
            if (!text.isBlank() && seen.add(text)) {
                out.add(new Candidate(text, beam.getValue(), text.equals(best.text()) ? bestConfidences : null));
            }
            if (out.size() == n) {
                break;
            }
        }
        double total = out.stream().mapToDouble(Candidate::probability).sum();
        return total <= 0 ? out : out.stream().map(c -> new Candidate(c.text(), c.probability() / total, c.confidences())).toList();
    }

    /** What a reader gives for one line's picture. */
    private float[] likelihoods(Reader by, int[] rgb, int w, int h, int width, int resized) throws OrtException {
        int plane = REC_HEIGHT * width;
        int steps = stepsOf(width);
        float[] probs = new float[steps * by.classes()];
        try (NativeFloats input = new NativeFloats(); NativeFloats output = new NativeFloats()) {
            FloatBuffer in = input.of(3 * plane);
            putResized(rgb, w, h, resized, REC_HEIGHT, in, 0, width, plane);
            FloatBuffer out = output.of(probs.length);
            run(by.session(), by.input(), in, new long[] {1, 3, REC_HEIGHT, width}, out, new long[] {1, steps, by.classes()});
            out.get(0, probs);
        }
        return probs;
    }

    /**
     * How sure the reader was of each char of {@code text} (its greedy reading): the probability of the class it
     * chose at the step the letter was read, 1 for the spaces; null when the letters do not line up with the text.
     */
    private List<Float> letterConfidences(Reader by, float[] probs, int steps, String text) {
        int classes = by.classes();
        List<Float> letters = new ArrayList<>();
        int previous = -1;
        for (int t = 0; t < steps; t++) {
            int best = 0;
            float bestProb = probs[t * classes];
            for (int c = 1; c < classes; c++) {
                if (probs[t * classes + c] > bestProb) {
                    best = c;
                    bestProb = probs[t * classes + c];
                }
            }
            if (best != previous && best != 0 && !by.character(best).isBlank()) {
                for (int k = 0; k < by.character(best).length(); k++) {
                    letters.add(Math.round(bestProb * 1000) / 1000f);
                }
            }
            previous = best;
        }
        List<Float> out = new ArrayList<>(text.length());
        int k = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == ' ') {
                out.add(1f);
            } else if (k < letters.size()) {
                out.add(letters.get(k++));
            } else {
                return null;
            }
        }
        return k == letters.size() ? out : null;
    }

    /**
     * CTC prefix beam search: the readings (class ids, repeats merged and blanks dropped) likeliest over all their
     * alignments, best first, with their likelihood (rescaled at each step, so only their ratios mean anything).
     */
    private static List<Map.Entry<List<Integer>, Double>> beamSearch(float[] probs, int steps, int classes) {
        // A reading's chance of ending in a blank, and in a letter.
        Map<List<Integer>, double[]> beams = new java.util.HashMap<>();
        beams.put(List.of(), new double[] {1, 0});
        Integer[] order = new Integer[classes];
        for (int t = 0; t < steps; t++) {
            int base = t * classes;
            for (int c = 0; c < classes; c++) {
                order[c] = c;
            }
            Arrays.sort(order, (a, b) -> Float.compare(probs[base + b], probs[base + a]));
            Map<List<Integer>, double[]> next = new java.util.HashMap<>();
            for (Map.Entry<List<Integer>, double[]> beam : beams.entrySet()) {
                List<Integer> prefix = beam.getKey();
                double blank = beam.getValue()[0];
                double letter = beam.getValue()[1];
                Integer last = prefix.isEmpty() ? null : prefix.getLast();
                // The blank always, and the likeliest classes at this step.
                for (int k = 0; k <= BEAM_CLASSES; k++) {
                    int c = k == BEAM_CLASSES ? 0 : order[k];
                    if (k == BEAM_CLASSES && order[0] == 0) {
                        continue;
                    }
                    double p = probs[base + c];
                    if (c == 0) {
                        next.computeIfAbsent(prefix, x -> new double[2])[0] += (blank + letter) * p;
                        continue;
                    }
                    List<Integer> longer = new ArrayList<>(prefix);
                    longer.add(c);
                    longer = List.copyOf(longer);
                    if (last != null && last == c) {
                        // The same letter again: a new one only after a blank, else the same one going on.
                        next.computeIfAbsent(longer, x -> new double[2])[1] += blank * p;
                        next.computeIfAbsent(prefix, x -> new double[2])[1] += letter * p;
                    } else {
                        next.computeIfAbsent(longer, x -> new double[2])[1] += (blank + letter) * p;
                    }
                }
            }
            List<Map.Entry<List<Integer>, double[]>> ranked = new ArrayList<>(next.entrySet());
            ranked.sort((a, b) -> Double.compare(b.getValue()[0] + b.getValue()[1], a.getValue()[0] + a.getValue()[1]));
            double top = ranked.isEmpty() ? 1 : ranked.getFirst().getValue()[0] + ranked.getFirst().getValue()[1];
            beams = new java.util.HashMap<>();
            for (Map.Entry<List<Integer>, double[]> e : ranked.subList(0, Math.min(BEAM, ranked.size()))) {
                beams.put(e.getKey(), new double[] {e.getValue()[0] / top, e.getValue()[1] / top});
            }
        }
        List<Map.Entry<List<Integer>, Double>> out = new ArrayList<>();
        beams.forEach((k, v) -> out.add(Map.entry(k, v[0] + v[1])));
        out.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        return out;
    }

    /** {@code letters} (no spaces) given the spaces of {@code shaped} when both have as many letters; else as they are. */
    static String laidOutLike(String shaped, String letters) {
        int[] cps = letters.codePoints().toArray();
        if (shaped.replace(" ", "").codePointCount(0, shaped.replace(" ", "").length()) != cps.length) {
            return letters;
        }
        StringBuilder out = new StringBuilder();
        int k = 0;
        for (int i = 0; i < shaped.length(); ) {
            int cp = shaped.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == ' ') {
                out.append(' ');
            } else {
                out.appendCodePoint(cps[k++]);
            }
        }
        return out.toString();
    }

    private void recognize(List<int[]> crops, List<int[]> sizes, Read[] reads) throws OrtException {
        recognize(reader, crops, sizes, reads);
    }

    private void recognize(Reader by, List<int[]> crops, List<int[]> sizes, Read[] reads) throws OrtException {
        Integer[] order = new Integer[crops.size()];
        for (int k = 0; k < order.length; k++) {
            order[k] = k;
        }
        Arrays.sort(order, Comparator.comparingDouble(k -> (double) sizes.get(k)[0] / sizes.get(k)[1]));
        int classes = by.classes();
        try (NativeFloats inputs = new NativeFloats(); NativeFloats outputs = new NativeFloats()) {
            for (int begin = 0; begin < order.length; begin += REC_BATCH) {
                int end = Math.min(order.length, begin + REC_BATCH);
                double maxRatio = (double) REC_MIN_WIDTH / REC_HEIGHT;
                for (int i = begin; i < end; i++) {
                    int[] size = sizes.get(order[i]);
                    maxRatio = Math.max(maxRatio, (double) size[0] / size[1]);
                }
                int width = (int) (REC_HEIGHT * maxRatio);
                int n = end - begin;
                int plane = REC_HEIGHT * width;
                FloatBuffer input = inputs.of(n * 3 * plane);
                int[] resizedWidths = new int[n];
                for (int i = begin; i < end; i++) {
                    int[] size = sizes.get(order[i]);
                    double ratio = (double) size[0] / size[1];
                    int resized = Math.max((int) Math.min(Math.ceil(REC_HEIGHT * ratio), width), 1);
                    resizedWidths[i - begin] = resized;
                    putResized(crops.get(order[i]), size[0], size[1], resized, REC_HEIGHT, input,
                            (i - begin) * 3 * plane, width, plane);
                }
                int steps = stepsOf(width);
                FloatBuffer probs = outputs.of(n * steps * classes);
                run(by.session(), by.input(), input, new long[] {n, 3, REC_HEIGHT, width}, probs, new long[] {n, steps, classes});
                for (int i = 0; i < n; i++) {
                    // Step t of the output covers the input's columns around (t + 0.5) * width / steps.
                    double stepWidth = (double) width / steps / resizedWidths[i];
                    reads[order[begin + i]] = decode(by, probs, i * steps * classes, steps, stepWidth);
                }
            }
        }
    }

    /**
     * Greedy CTC: the likeliest class at every step, repeats merged, blanks dropped. The reader gives some of a
     * line's spaces and leaves out others; a space is also put where two letters are read further apart than letters
     * of a word are ({@link #spaceGap}).
     */
    private static Read decode(Reader by, FloatBuffer probs, int base, int steps, double stepWidth) {
        int classes = by.classes();
        List<String> spaced = new ArrayList<>();
        List<Float> spacedAt = new ArrayList<>();
        double sum = 0;
        int count = 0;
        int previous = -1;
        int lastStep = -1;
        String lastChar = null;
        float[] step = new float[classes];
        for (int t = 0; t < steps; t++) {
            probs.get(base + t * classes, step);
            int best = 0;
            float bestProb = step[0];
            for (int c = 1; c < classes; c++) {
                float p = step[c];
                if (p > bestProb) {
                    best = c;
                    bestProb = p;
                }
            }
            if (best != previous && best != 0) {
                String ch = by.character(best);
                float at = (float) Math.min(1, (t + 0.5) * stepWidth);
                if (ch.isBlank()) {
                    spaced.add(" ");
                    spacedAt.add(at);
                    lastChar = null;
                } else {
                    if (lastChar != null && t - lastStep > spaceGap(lastChar, ch)) {
                        spaced.add(" ");
                        spacedAt.add((float) Math.min(1, (lastStep + t + 1) / 2.0 * stepWidth));
                    }
                    lastChar = ch;
                    lastStep = t;
                    spaced.add(ch);
                    spacedAt.add(at);
                }
                sum += bestProb;
                count++;
            }
            previous = best;
        }
        return tidy(spaced, spacedAt, count == 0 ? 0 : (float) (sum / count));
    }

    /**
     * The pieces joined, one space between words and none at the ends; every char of the result keeps the place
     * (0 to 1 along the line) of the piece it came from.
     */
    private static Read tidy(List<String> pieces, List<Float> places, float score) {
        StringBuilder out = new StringBuilder();
        List<Float> centers = new ArrayList<>();
        for (int k = 0; k < pieces.size(); k++) {
            String piece = pieces.get(k).isBlank() ? " " : pieces.get(k);
            boolean space = piece.equals(" ");
            if (space && (out.isEmpty() || out.charAt(out.length() - 1) == ' ')) {
                continue;
            }
            for (int c = 0; c < piece.length(); c++) {
                out.append(piece.charAt(c));
                centers.add(places.get(k));
            }
        }
        while (!out.isEmpty() && out.charAt(out.length() - 1) == ' ') {
            out.setLength(out.length() - 1);
            centers.removeLast();
        }
        marks(out, centers);
        float[] at = new float[centers.size()];
        for (int k = 0; k < at.length; k++) {
            at[k] = centers.get(k);
        }
        return new Read(out.toString(), score, at, null);
    }

    /** A W standing before an amount with its thousands parted. */
    private static final Pattern WON_AS_W = Pattern.compile("(?<![A-Za-z0-9])[Ww](?= ?\\d{1,3}(?:,\\d{3})+(?![\\d,]))");

    /**
     * Marks the reader gets wrong (kordoc 4.25.21): the per-mille sign ‰ read as "%。" is put back, and a
     * full-width full stop "。" right after a Hangul syllable or a digit (Korean text ends a sentence or a number with
     * "."; "。" is Chinese and Japanese) becomes ".". At the head of a line "。" is a small round bullet: left alone.
     */
    static void marks(StringBuilder text, List<Float> centers) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) != '。' || i == 0) {
                continue;
            }
            char before = text.charAt(i - 1);
            if (before == '%') {
                text.replace(i - 1, i + 1, "‰");
                centers.remove(i);
                i--;
            } else if (isHangul(before) || Character.isDigit(before)) {
                text.setCharAt(i, '.');
            }
        }
        // The first reader does not know ₩ and reads W; the one for handwriting reads a W after Latin letters as ₩.
        Matcher amount = WON_AS_W.matcher(text);
        while (amount.find()) {
            text.setCharAt(amount.start(), '₩');
        }
        for (int i = 1; i < text.length(); i++) {
            char before = text.charAt(i - 1);
            if (text.charAt(i) == '₩' && (before >= 'a' && before <= 'z' || before >= 'A' && before <= 'Z')) {
                text.setCharAt(i, 'W');
            }
        }
    }

    /**
     * How many steps apart two letters can be read and still belong to one word. Measured on typeset Korean
     * documents (lines scaled to 48 pixels high, as the reader sees them): Hangul letters of a word come 3-5
     * steps apart and 6 or more across a space; digits and Latin letters up to 4; next to punctuation up to 3.
     * Digits next to digits are never split: a narrow "1" leaves a wide gap, and numbers are seldom spaced.
     */
    static int spaceGap(String before, String after) {
        char a = before.charAt(0);
        char b = after.charAt(0);
        if (Character.isDigit(a) && Character.isDigit(b)) {
            return Integer.MAX_VALUE;
        }
        if (isHangul(a) && isHangul(b)) {
            return 5;
        }
        if (!Character.isLetterOrDigit(a) || !Character.isLetterOrDigit(b)) {
            return 3;
        }
        return 4;
    }

    private static boolean isHangul(char c) {
        return (c >= '가' && c <= '힣') || (c >= 'ㄱ' && c <= 'ㆎ');
    }

    /**
     * Writes the picture resized to {@code dw x dh} (bilinear, pixel centres aligned as OpenCV's INTER_LINEAR)
     * into {@code out} as three planes, blue, green, red (the order the models were trained on), each value
     * scaled to -1..1. Rows are {@code rowStride} apart and planes {@code planeStride}; the rest stays 0.
     */
    static void putResized(int[] rgb, int sw, int sh, int dw, int dh, FloatBuffer out, int base, int rowStride,
            int planeStride) {
        int[] x0 = new int[dw];
        int[] x1 = new int[dw];
        float[] ax = new float[dw];
        axis(sw, dw, x0, x1, ax);
        int[] y0 = new int[dh];
        int[] y1 = new int[dh];
        float[] ay = new float[dh];
        axis(sh, dh, y0, y1, ay);
        for (int y = 0; y < dh; y++) {
            int r0 = y0[y] * sw;
            int r1 = y1[y] * sw;
            float wy = ay[y];
            for (int x = 0; x < dw; x++) {
                int p00 = rgb[r0 + x0[x]];
                int p01 = rgb[r0 + x1[x]];
                int p10 = rgb[r1 + x0[x]];
                int p11 = rgb[r1 + x1[x]];
                float wx = ax[x];
                int at = base + y * rowStride + x;
                for (int c = 0; c < 3; c++) {
                    int shift = 8 * c; // blue, green, red
                    float top = ((p00 >> shift) & 0xff) * (1 - wx) + ((p01 >> shift) & 0xff) * wx;
                    float bottom = ((p10 >> shift) & 0xff) * (1 - wx) + ((p11 >> shift) & 0xff) * wx;
                    float v = top * (1 - wy) + bottom * wy;
                    out.put(at + c * planeStride, v / 127.5f - 1f);
                }
            }
        }
    }

    private static void axis(int src, int dst, int[] i0, int[] i1, float[] weight) {
        double step = (double) src / dst;
        for (int d = 0; d < dst; d++) {
            double f = (d + 0.5) * step - 0.5;
            int s = (int) Math.floor(f);
            double w = f - s;
            if (s < 0) {
                s = 0;
                w = 0;
            }
            if (s >= src - 1) {
                s = src - 1;
                w = 0;
            }
            i0[d] = s;
            i1[d] = Math.min(s + 1, src - 1);
            weight[d] = (float) w;
        }
    }

    private static BufferedImage scaled(BufferedImage image, int width, int height) {
        BufferedImage out = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(image, 0, 0, width, height, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    @Override
    /**
     * Closes the models once a reading under way has finished: closed under a running one (the app quitting while a
     * page is recognized, or the warm-up of a scan just opened) the native engine could crash the app on its way out.
     */
    public synchronized void close() throws OrtException {
        detector.close();
        reader.session().close();
        if (handwriting != null) {
            handwriting.session().close();
        }
    }
}
