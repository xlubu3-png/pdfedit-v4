package com.pdfedit.ocr;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.Map;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * The room for what the reader gives is laid out before it runs, so its size must be known exactly: a model that
 * gives another number of steps for a width would read nothing at all.
 */
class ReaderShapeTest {

    @ParameterizedTest
    @ValueSource(strings = {"rec-korean.onnx", "rec-korean-handwriting.onnx"})
    void theStepsOfALineAreAsTheModelGivesThem(String name) throws Exception {
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        try (InputStream model = OcrEngine.class.getResourceAsStream("/ocr/" + name);
                OrtSession reader = env.createSession(model.readAllBytes())) {
            String input = reader.getInputNames().iterator().next();
            // Every remainder of 8, from the narrowest line laid out to a very long one.
            for (int width = 320; width < 4200; width += width < 340 ? 1 : 211) {
                try (OnnxTensor line = OnnxTensor.createTensor(env, FloatBuffer.allocate(3 * 48 * width),
                        new long[] {1, 3, 48, width});
                        OrtSession.Result result = reader.run(Map.of(input, line))) {
                    long[] shape = ((OnnxTensor) result.get(0)).getInfo().getShape();
                    assertEquals(OcrEngine.stepsOf(width), shape[1], "width " + width);
                }
            }
        }
    }
}
