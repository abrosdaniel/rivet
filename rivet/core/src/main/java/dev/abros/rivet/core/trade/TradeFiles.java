package dev.abros.rivet.core.trade;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Narrow durability primitives shared by Trade metadata; never silently falls back to a non-atomic move. */
final class TradeFiles {
    private TradeFiles() {}
    static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    static String hash(byte[] bytes) { return HexFormat.of().formatHex(digest().digest(bytes)); }
    static void directory(Path directory) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(directory);
        requireDirectory(directory);
    }
    static void requireDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) throw new IOException("Invalid or linked Trade storage directory");
    }
    static byte[] read(Path path, int maximum) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > maximum) throw new IOException("Invalid Trade metadata file");
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maximum + 1);
            if (bytes.length > maximum) throw new IOException("Trade metadata exceeds its limit");
            return bytes;
        }
    }
    static void write(Path destination, byte[] bytes) throws IOException {
        Path parent = destination.toAbsolutePath().getParent(); directory(parent);
        Path temporary = Files.createTempFile(parent, "trade-", ".tmp");
        try {
            try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                var buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) output.write(buffer); output.force(true);
            }
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(parent);
        } finally { Files.deleteIfExists(temporary); }
    }
    static void forceDirectory(Path directory) throws IOException {
        requireDirectory(directory);
        // Windows Java lacks directory fsync. File force + atomic replacement support process-crash
        // recovery; this does not establish directory-entry durability across a power/OS failure.
        if (System.getProperty("os.name", "").startsWith("Windows")) return;
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { channel.force(true); }
    }
    static TradeWal.Head head(long sequence, String hash) throws IOException {
        if (sequence < 0 || hash == null || !hash.matches("[0-9a-f]{64}") || sequence == 0 && !hash.equals("0".repeat(64)))
            throw new IOException("Invalid Trade journal anchor");
        return new TradeWal.Head(sequence, hash);
    }
}
