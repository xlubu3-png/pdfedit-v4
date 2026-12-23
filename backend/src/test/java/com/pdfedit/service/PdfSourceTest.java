package com.pdfedit.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Random;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A big document is read from its file, page by page, and not taken into memory for it. */
class PdfSourceTest {

    @TempDir
    Path folder;

    @Test
    void aBigDocumentIsReadFromItsFile() throws Exception {
        byte[] big = pdf(PdfDocumentStore.KEEP_IN_MEMORY_BYTES + 1_000_000);
        PdfDocumentStore store = new PdfDocumentStore(folder, Duration.ofDays(14));
        String id = store.store("scan.pdf", big, 2);
        PdfSource source = store.source(id);
        // The very file: without it there is nothing to read.
        try (PDDocument doc = source.open()) {
            assertEquals(2, doc.getNumberOfPages());
        }
        assertEquals(PdfSource.of(big).fingerprint(), source.fingerprint(), "the same document either way");
        store.savedFile(id).ifPresent(file -> assertTrue(file.toFile().delete()));
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, source::open);
    }

    @Test
    void aSmallDocumentStaysInMemory() throws Exception {
        PdfDocumentStore store = new PdfDocumentStore(folder, Duration.ofDays(14));
        String id = store.store("small.pdf", pdf(1000), 2);
        PdfSource source = store.source(id);
        store.savedFile(id).ifPresent(file -> assertTrue(file.toFile().delete()));
        try (PDDocument doc = source.open()) {
            assertEquals(2, doc.getNumberOfPages());
        }
    }

    @Test
    void aDocumentDeletedWhileItIsReadDoesNotComeBack() throws Exception {
        PdfDocumentStore store = new PdfDocumentStore(folder, Duration.ofDays(14));
        String id = store.store("scan.pdf", pdf(PdfDocumentStore.KEEP_IN_MEMORY_BYTES + 1_000_000), 2);
        store.persist(id);
        try (PDDocument reading = store.source(id).open()) {
            assertEquals(2, reading.getNumberOfPages());
            store.delete(id);
        }
        store.releaseIdle();
        try (var left = Files.list(folder)) {
            assertFalse(left.anyMatch(file -> file.getFileName().toString().startsWith(id)));
        }
    }

    private static byte[] pdf(int filler) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            doc.addPage(new PDPage());
            byte[] noise = new byte[filler];
            new Random(1).nextBytes(noise);
            PDStream stream = new PDStream(doc, new java.io.ByteArrayInputStream(noise));
            doc.getPage(0).getCOSObject().setItem(COSName.getPDFName("Filler"), stream);
            doc.save(out);
            return out.toByteArray();
        }
    }
}
