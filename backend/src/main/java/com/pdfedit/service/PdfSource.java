package com.pdfedit.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;

/**
 * Where a document is read from: its bytes, or its file on disk. Read from the file only what a page needs is taken
 * into memory; a big scan's bytes were all taken in (and held for a while) for a look at one page.
 */
public final class PdfSource {

    private static final int HEAD = 4096;

    private final byte[] bytes;
    private final Path file;

    private PdfSource(byte[] bytes, Path file) {
        this.bytes = bytes;
        this.file = file;
    }

    public static PdfSource of(byte[] bytes) {
        return new PdfSource(bytes, null);
    }

    public static PdfSource of(Path file) {
        return new PdfSource(null, file);
    }

    /** The document, to be closed by the caller. */
    public PDDocument open() throws IOException {
        return bytes != null ? Loader.loadPDF(bytes) : Loader.loadPDF(file.toFile());
    }

    /** Tells documents apart, roughly: their length and first bytes; the same read from the file or from bytes. */
    public String fingerprint() {
        try {
            byte[] head;
            long length;
            if (bytes != null) {
                head = Arrays.copyOf(bytes, Math.min(bytes.length, HEAD));
                length = bytes.length;
            } else {
                length = Files.size(file);
                try (var in = Files.newInputStream(file)) {
                    head = in.readNBytes(HEAD);
                }
            }
            return length + ":" + Arrays.hashCode(head);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
