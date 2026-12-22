package dev.abros.rivet.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Content-addressed extraction with bounded memory and an atomic publication point. */
final class GameModuleCache {
    @FunctionalInterface
    interface Source {
        InputStream open() throws IOException;
    }

    static Path materialize(Path runtime, Source source) throws IOException {
        String hash = hash(source);
        if (Files.isSymbolicLink(runtime)) throw new IOException("Unsafe runtime directory");
        Files.createDirectories(runtime);
        Path module = runtime.resolve("game-" + hash + ".jar");
        if (Files.isSymbolicLink(module)) throw new IOException("Unsafe game module");
        if (Files.exists(module, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(module, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Game module cache is not a regular file");
            }
            if (hash.equals(hash(() -> Files.newInputStream(module, LinkOption.NOFOLLOW_LINKS)))) {
                return module;
            }
        }
        Path temporary = Files.createTempFile(runtime, "game-", ".tmp");
        try {
            MessageDigest digest = sha256();
            try (InputStream input = require(source.open()); var output = Files.newOutputStream(temporary)) {
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) != -1;) {
                    output.write(buffer, 0, count);
                    digest.update(buffer, 0, count);
                }
            }
            if (!hash.equals(HexFormat.of().formatHex(digest.digest()))) {
                throw new IOException("Embedded Rivet game module changed during extraction");
            }
            Files.move(temporary, module, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return module;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String hash(Source source) throws IOException {
        MessageDigest digest = sha256();
        try (InputStream input = require(source.open())) {
            byte[] buffer = new byte[64 * 1024];
            for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static InputStream require(InputStream stream) throws IOException {
        if (stream == null) throw new IOException("Rivet game module missing");
        return stream;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
