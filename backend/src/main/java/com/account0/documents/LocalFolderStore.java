package com.account0.documents;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Documents on local disk at {@code ${account0.data-dir}/documents/<key>} — local dev and the pre-P15 layout. */
public class LocalFolderStore implements DocumentStore {
    private final Path dir;

    public LocalFolderStore(Path dataDir) {
        this.dir = dataDir.toAbsolutePath().normalize().resolve("documents");
    }

    public Path dir() { return dir; }

    /** Absolute path of the object (it may not exist). */
    public Path localPath(String key) {
        Path p = dir.resolve(DocumentStore.validKey(key)).normalize();
        if (!p.getParent().equals(dir)) throw new IllegalArgumentException("invalid document key: " + key);
        return p;
    }

    @Override
    public void put(String key, byte[] bytes, String contentType) throws IOException {
        Path p = localPath(key);
        Files.createDirectories(dir);
        // write to a sibling temp file, then move: a crash never leaves a truncated object under the final key
        Path tmp = Files.createTempFile(dir, ".upload-", ".tmp");
        try {
            Files.write(tmp, bytes);
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    public byte[] read(String key) throws IOException { return Files.readAllBytes(localPath(key)); }

    @Override
    public boolean exists(String key) { return Files.isRegularFile(localPath(key)); }

    @Override
    public void delete(String key) throws IOException { Files.deleteIfExists(localPath(key)); }

    @Override
    public String kind() { return "local"; }
}
