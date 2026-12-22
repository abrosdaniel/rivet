package dev.abros.rivet.client;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Streaming verification of bundled natives; an already loaded valid DLL is never rewritten. */
final class NativeResourceCache {
    // Native initialization has only one or two files. Serialize before opening any
    // lock descriptor: on POSIX, closing a second descriptor can release the first
    // descriptor's process-wide lock even while Java still reports it as valid.
    private static final java.util.concurrent.Semaphore PROCESS_EXTRACTION = new java.util.concurrent.Semaphore(1, true);
    private static final long WAIT_NANOS = 5_000_000_000L;
    @FunctionalInterface interface Source { InputStream open() throws IOException; }

    static void extract(Path file, String expected, Source source) throws IOException {
        if (expected == null || !expected.matches("[0-9a-f]{64}")) {
            throw new IOException("Invalid bundled native checksum");
        }
        if (Files.isSymbolicLink(file) || Files.isSymbolicLink(file.getParent())) {
            throw new IOException("Unsafe native cache path");
        }
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Native cache is not a regular file");
        }
        Path lockFile = file.resolveSibling(file.getFileName() + ".lock");
        if (Files.isSymbolicLink(lockFile)) throw new IOException("Unsafe native cache lock");
        long started = System.nanoTime();
        try {
            if (!PROCESS_EXTRACTION.tryAcquire(WAIT_NANOS, java.util.concurrent.TimeUnit.NANOSECONDS)) {
                throw new IOException("Native cache is busy");
            }
        } catch (InterruptedException interrupted) { throw interrupted(); }
        // Keep the lock file: deleting it would let another process lock a different inode.
        try (var channel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = acquire(channel, started)) {
            extractLocked(file, expected, source);
        } finally { PROCESS_EXTRACTION.release(); }
    }

    private static FileLock acquire(FileChannel channel, long started) throws IOException {
        while (true) {
            try {
                var lock = channel.tryLock();
                if (lock != null) return lock;
            } catch (OverlappingFileLockException busyInThisJvm) {
                // Another client initialization in this JVM has the same owner rule.
            }
            if (System.nanoTime() - started >= WAIT_NANOS) throw new IOException("Native cache is busy");
            try { Thread.sleep(10); }
            catch (InterruptedException interrupted) { throw interrupted(); }
        }
    }

    private static java.io.InterruptedIOException interrupted() {
        Thread.currentThread().interrupt();
        return new java.io.InterruptedIOException("Native cache wait interrupted");
    }

    private static void extractLocked(Path file, String expected, Source source) throws IOException {
        if (Files.isSymbolicLink(file) || Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe native cache file");
        // A concurrent cold launcher may have published and loaded the file while we waited.
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                && expected.equals(hash(() -> Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)))) return;
        Path temporary = Files.createTempFile(file.getParent(), "extract-", ".tmp");
        try {
            var digest = digest();
            try (var input = require(source.open()); var output = Files.newOutputStream(temporary)) {
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) != -1;) {
                    output.write(buffer, 0, count);
                    digest.update(buffer, 0, count);
                }
            }
            if (!expected.equals(HexFormat.of().formatHex(digest.digest()))) {
                throw new IOException("Bundled native resource checksum mismatch");
            }
            try { Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temporary); }
    }

    private static String hash(Source source) throws IOException {
        var digest = digest();
        try (var input = require(source.open())) {
            byte[] buffer = new byte[64 * 1024];
            for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static InputStream require(InputStream input) throws IOException {
        if (input == null) throw new IOException("Missing bundled native resource");
        return input;
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private NativeResourceCache() {}
}
