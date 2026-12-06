package com.account0.documents;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** LocalFolderStore: today's on-disk layout ${data-dir}/documents/<key>; no DB, no Spring context. */
class LocalFolderStoreTest {
    @TempDir Path tmp;

    @Test
    void roundTripsBytesUnderDocumentsFolder() throws Exception {
        LocalFolderStore store = new LocalFolderStore(tmp);
        byte[] b = "%PDF-1.4 hello".getBytes(StandardCharsets.UTF_8);
        String key = DocumentStore.keyFor(DocumentService.sha256(b), "application/pdf");
        assertEquals(DocumentService.sha256(b) + ".pdf", key);
        assertFalse(store.exists(key));
        store.put(key, b, "application/pdf");
        assertTrue(store.exists(key));
        assertArrayEquals(b, store.read(key));
        assertTrue(Files.exists(tmp.resolve("documents").resolve(key)), "file lives at data-dir/documents/<key>");
        assertEquals(tmp.resolve("documents").resolve(key).toAbsolutePath().normalize(), store.localPath(key));
        // put of the same content-addressed key again is a no-op overwrite
        store.put(key, b, "application/pdf");
        assertArrayEquals(b, store.read(key));
        store.delete(key);
        assertFalse(store.exists(key));
        store.delete(key); // deleting a missing key is fine
    }

    @Test
    void legacyAbsoluteStoredPathResolvesToItsFileName() throws Exception {
        LocalFolderStore store = new LocalFolderStore(tmp);
        byte[] b = new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
        String key = DocumentStore.keyFor(DocumentService.sha256(b), "image/png");
        assertTrue(key.endsWith(".png"));
        store.put(key, b, "image/png");
        String legacy = "/Users/someone/old/place/data/documents/" + key;
        assertEquals(key, DocumentStore.keyOf(legacy));
        assertEquals(key, DocumentStore.keyOf("C:\\data\\documents\\" + key));
        assertEquals(key, DocumentStore.keyOf(key));
        assertArrayEquals(b, store.read(DocumentStore.keyOf(legacy)));
    }

    @Test
    void missingKeyIsNoSuchFile() {
        LocalFolderStore store = new LocalFolderStore(tmp);
        assertThrows(NoSuchFileException.class, () -> store.read("deadbeef.pdf"));
    }

    @Test
    void rejectsKeysThatEscapeTheFolder() {
        LocalFolderStore store = new LocalFolderStore(tmp);
        assertThrows(IllegalArgumentException.class, () -> store.read("../secret.pdf"));
        assertThrows(IllegalArgumentException.class, () -> store.put("a/b.pdf", new byte[]{1}, "application/pdf"));
        assertThrows(IllegalArgumentException.class, () -> store.exists(""));
        assertThrows(IllegalArgumentException.class, () -> DocumentStore.keyOf(null));
        assertThrows(IllegalArgumentException.class, () -> DocumentStore.keyOf("/data/documents/.."));
    }
}
