package com.account0.documents;

import java.io.IOException;
import java.nio.file.NoSuchFileException;

/**
 * Where uploaded document bytes live (P15). Keys are relative, content-addressed names {@code <sha256><ext>};
 * {@code document.stored_path} holds the key. Rows written before P15 hold an absolute path — {@link #keyOf} reduces
 * those to their file name, which is the same key.
 * Implementations: {@link LocalFolderStore} (data-dir/documents, default) and {@link GcsStore} (Cloud Storage bucket).
 */
public interface DocumentStore {

    /** Writes (or overwrites) the object. */
    void put(String key, byte[] bytes, String contentType) throws IOException;

    /** Reads the whole object; {@link NoSuchFileException} when it does not exist. */
    byte[] read(String key) throws IOException;

    boolean exists(String key) throws IOException;

    /** Removes the object; a missing object is not an error. */
    void delete(String key) throws IOException;

    /** "local" or "gcs" (for logs and health). */
    String kind();

    /** Store key for a file with this SHA-256 and MIME type (same naming as before P15). */
    static String keyFor(String sha256, String mime) {
        String ext = "application/pdf".equals(mime) ? ".pdf" : mime != null && mime.startsWith("image/") ? "." + mime.substring(6) : ".bin";
        return validKey(sha256 + ext);
    }

    /** stored_path → key. Accepts a key as-is, or a legacy absolute path (only its file name is used). */
    static String keyOf(String storedPath) {
        if (storedPath == null || storedPath.isBlank()) throw new IllegalArgumentException("empty stored path");
        String s = storedPath.trim();
        int cut = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        return validKey(cut >= 0 ? s.substring(cut + 1) : s);
    }

    /** A key is a single name: non-blank, no path separators, not "." or "..", no control characters. */
    static String validKey(String key) {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("empty document key");
        if (key.contains("/") || key.contains("\\") || key.equals(".") || key.equals("..") || key.chars().anyMatch(c -> c < 0x20 || c == 0x7f))
            throw new IllegalArgumentException("invalid document key: " + key.replaceAll("[\\p{Cntrl}]", "?"));
        return key;
    }
}
