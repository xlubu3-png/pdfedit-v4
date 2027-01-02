package com.pdfedit.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

/** Handwriting, read by a reader of its own where the first one is unsure; the characters both readers know. */
class HandwritingTest {

    /** Lines set in handwriting fonts (made up), read wrong by the first reader: "부품교세 완료", "스텐 인리스비 관". */
    @Test
    void linesTheFirstReaderIsUnsureOfAreReadAsHandwriting() throws Exception {
        List<String> read;
        try (OcrEngine engine = OcrEngine.load(); InputStream in = getClass().getResourceAsStream("/ocr/handwriting.png")) {
            read = engine.read(ImageIO.read(in)).stream().map(line -> line.text().replace(" ", "")).toList();
        }
        assertThat(read).containsExactly("홍길동", "부품교체완료", "스테인리스배관");
    }

    @Test
    void theSurerReadingIsTaken() {
        assertThat(OcrEngine.handwritten("흥길동", 0.78f, "홍길동", 0.98f, 0.05f)).isTrue();
        assertThat(OcrEngine.handwritten("홍길동", 0.90f, "흥길동", 0.93f, 0.05f)).isFalse();
        // Read surely at first, in Latin letters, or with a mark told by its shape: left as it is.
        assertThat(OcrEngine.handwritten("홍길동", 0.96f, "흥길동", 1f, 0)).isFalse();
        assertThat(OcrEngine.handwritten("(단위: kW, m²)", 0.89f, "(단위:k₩,m')", 0.99f, 0.05f)).isFalse();
        assertThat(OcrEngine.handwritten("△1,250,000", 0.85f, "1,250,000", 0.99f, 0.05f)).isFalse();
        // The same number with its separators lost.
        assertThat(OcrEngine.handwritten("₩ 8.470.000", 0.90f, "₩8470000", 0.99f, 0.05f)).isFalse();
        assertThat(OcrEngine.handwritten("₩ 8.470.000", 0.90f, "₩8,470,000", 0.99f, 0.05f)).isTrue();
        // Too unsure to keep at first: brought back as words read well, not as a speck made a letter.
        assertThat(OcrEngine.handwritten("사진 그다 또", 0.47f, "그다음 또 바로", 0.82f, 0.05f)).isTrue();
        assertThat(OcrEngine.handwritten("", 0, "o", 0.9f, 0.05f)).isFalse();
        assertThat(OcrEngine.handwritten("ㅆ ^", 0.24f, "쓰 샤", 0.68f, 0.05f)).isFalse();
        assertThat(OcrEngine.handwritten("가", 0.3f, "", 0.9f, 0.05f)).isFalse();
    }

    /** The list in characters.txt is the one the first model carries: one letter off, and every letter after is wrong. */
    @Test
    void theCharactersAreTheModelsOwn() throws Exception {
        assertThat(OcrEngine.CHARACTERS).hasSize(11947).endsWith("ψ", "ω", "₩", "〃");
        byte[] model;
        try (InputStream in = getClass().getResourceAsStream("/ocr/rec-korean.onnx")) {
            model = in.readAllBytes();
        }
        String list = String.join("\n", Arrays.copyOf(OcrEngine.CHARACTERS, 11945));
        assertThat(new String(model, StandardCharsets.ISO_8859_1).contains(
                new String(list.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1))).isTrue();
    }
}
