package dev.abros.rivet.client;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class NativeResourceCacheTest {
    @TempDir Path directory;

    @Test void validCacheIsUntouchedAndCorruptionIsRepaired() throws Exception {
        Path file = directory.resolve("native");
        byte[] data = {1, 2, 3};
        AtomicInteger opens = new AtomicInteger();
        NativeResourceCache.Source source = () -> { opens.incrementAndGet(); return new ByteArrayInputStream(data); };
        NativeResourceCache.extract(file, hash(data), source);
        assertEquals(1, opens.get(), "Cold extraction must decompress the resource only once");
        var timestamp = Files.getLastModifiedTime(file);
        NativeResourceCache.extract(file, hash(data), source);
        assertEquals(1, opens.get(), "Valid cache must not decompress the resource");
        assertEquals(timestamp, Files.getLastModifiedTime(file));
        Files.write(file, new byte[]{4});
        NativeResourceCache.extract(file, hash(data), source);
        assertArrayEquals(data, Files.readAllBytes(file));
        assertThrows(IOException.class, () -> NativeResourceCache.extract(file, hash(new byte[]{4}),
                () -> new ByteArrayInputStream(new byte[]{5})));
        assertArrayEquals(data, Files.readAllBytes(file));
        assertThrows(IOException.class, () -> NativeResourceCache.extract(file, hash(new byte[]{4}), () -> null));
        try (var files = Files.list(directory)) { assertEquals(2, files.count(), "Only verified native and persistent lock remain"); }
    }

    @Test void invalidExpectedChecksumCannotOpenSourceOrChangeCache() throws Exception {
        Path file = Files.writeString(directory.resolve("native"), "untouched");
        for (String expected : new String[]{null, "", "0".repeat(63), "g".repeat(64), "0".repeat(65)}) {
            assertThrows(IOException.class, () -> NativeResourceCache.extract(file, expected,
                    () -> { throw new AssertionError("Malformed checksum opened resource"); }));
        }
        assertEquals("untouched", Files.readString(file));
    }

    @Test void refusesSymlinkAndDirectoryWithoutReplacingThem() throws Exception {
        Path file = Files.createDirectory(directory.resolve("not-file"));
        assertThrows(IOException.class, () -> NativeResourceCache.extract(file, hash(new byte[]{1}), () -> new ByteArrayInputStream(new byte[]{1})));
        Path target = Files.writeString(directory.resolve("target"), "unchanged");
        Path link = directory.resolve("native");
        try { Files.createSymbolicLink(link, target); }
        catch (UnsupportedOperationException | FileSystemException unsupported) {
            org.junit.jupiter.api.Assumptions.abort("Symlink unavailable: " + unsupported.getClass().getSimpleName());
        }
        assertThrows(IOException.class, () -> NativeResourceCache.extract(link, hash(new byte[]{1}), () -> new ByteArrayInputStream(new byte[]{1})));
        assertEquals("unchanged", Files.readString(target));
        Files.delete(link);
        Files.createSymbolicLink(directory.resolve("native.lock"), target);
        assertThrows(IOException.class, () -> NativeResourceCache.extract(link, hash(new byte[]{1}), () -> new ByteArrayInputStream(new byte[]{1})));
        assertFalse(Files.exists(link));
        assertEquals("unchanged", Files.readString(target));
    }

    @Test void extractsAndVerifiesNativeLargerThanHeap() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = Path.of(NativeResourceCache.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + System.getProperty("path.separator")
                + Path.of(NativeResourceCacheProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path log = directory.resolve("probe.log");
        Process child = new ProcessBuilder(java, "-Xmx24m", "-cp", classpath,
                NativeResourceCacheProbe.class.getName(), directory.resolve("large-native").toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "Native extraction timed out");
            assertEquals(0, child.exitValue(), Files.readString(log));
            assertTrue(Files.readString(log).contains("NATIVE_CACHE_OK"));
        } finally { if (child.isAlive()) child.destroyForcibly().waitFor(); }
    }

    @Test void anotherJvmWaitsAndRechecksThePublishedCacheWithoutRewritingIt() throws Exception {
        String javaCommand = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = Path.of(NativeResourceCache.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + System.getProperty("path.separator")
                + Path.of(NativeResourceCacheLockProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path log = directory.resolve("child.log"), file = directory.resolve("native");
        Process child = null;
        var timestamp = java.nio.file.attribute.FileTime.fromMillis(1_000);
        try {
            try (var channel = java.nio.channels.FileChannel.open(directory.resolve("native.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
                 var lock = channel.lock()) {
                child = new ProcessBuilder(javaCommand, "-Xmx24m", "-cp", classpath,
                        NativeResourceCacheLockProbe.class.getName(), directory.toString())
                        .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Files.exists(directory.resolve("ready")) && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(10);
                assertTrue(Files.exists(directory.resolve("ready")), Files.readString(log));
                assertFalse(child.waitFor(150, TimeUnit.MILLISECONDS), "Extractor ignored the other process's lock");
                Files.write(file, new byte[]{1, 2, 3});
                Files.setLastModifiedTime(file, timestamp);
            }
            assertTrue(child.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue(), Files.readString(log));
            assertTrue(Files.readString(log).contains("NATIVE_CACHE_LOCK_OK"));
            assertEquals(timestamp, Files.getLastModifiedTime(file));
            assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(file));
        } finally { if (child != null && child.isAlive()) child.destroyForcibly().waitFor(); }
    }

    @Test void concurrentThreadsUseTheSameLockAndOpenColdSourceOnlyOnce() throws Exception {
        var opened = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var contenderStarted = new java.util.concurrent.CountDownLatch(1);
        Path file = directory.resolve("native");
        String expected = hash(new byte[]{1, 2, 3});
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> {
                NativeResourceCache.extract(file, expected, () -> {
                    opened.countDown();
                    try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Test release deadline"); }
                    catch (InterruptedException interrupted) { throw new java.io.InterruptedIOException(); }
                    return new ByteArrayInputStream(new byte[]{1, 2, 3});
                });
                return Files.getLastModifiedTime(file);
            });
            try {
                assertTrue(opened.await(10, TimeUnit.SECONDS));
                var second = workers.submit(() -> {
                    contenderStarted.countDown();
                    NativeResourceCache.extract(file, expected,
                            () -> { throw new AssertionError("Second cold source opened"); });
                    return null;
                });
                assertTrue(contenderStarted.await(10, TimeUnit.SECONDS));
                release.countDown();
                var timestamp = first.get(15, TimeUnit.SECONDS);
                second.get(15, TimeUnit.SECONDS);
                assertEquals(timestamp, Files.getLastModifiedTime(file));
            } finally { release.countDown(); }
        }
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(file));
    }

    @Test void interruptedLockWaitDoesNotOpenSourceOrDamageAnExistingNative() throws Exception {
        Path file = Files.write(directory.resolve("native"), new byte[]{1, 2, 3});
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        try (var channel = java.nio.channels.FileChannel.open(directory.resolve("native.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            Thread waiter = new Thread(() -> {
                try { NativeResourceCache.extract(file, "0".repeat(64), () -> { throw new AssertionError("Source opened while locked"); }); }
                catch (Throwable error) { failure.set(error); }
            });
            waiter.start();waiter.interrupt();waiter.join(5_000);
            assertFalse(waiter.isAlive());
            assertInstanceOf(java.io.InterruptedIOException.class, failure.get());
        }
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(file));
    }

    @Test void heldLockHasABoundedDeadlineAndNeverOpensSource() throws Exception {
        Path file = directory.resolve("native");
        try (var channel = java.nio.channels.FileChannel.open(directory.resolve("native.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
             var lock = channel.lock();
             var worker = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var attempt = worker.submit(() -> assertThrows(IOException.class, () ->
                    NativeResourceCache.extract(file, "0".repeat(64),
                            () -> { throw new AssertionError("Source opened while locked"); })));
            assertEquals("Native cache is busy", attempt.get(15, TimeUnit.SECONDS).getMessage());
        }
        assertFalse(Files.exists(file));
    }

    @Test void interruptedJvmContenderCannotReleaseTheOwnersOsLock() throws Exception {
        var opened = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        Path file = directory.resolve("native");
        String expected = hash(new byte[]{1, 2, 3});
        try (var worker = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var first = worker.submit(() -> {
                NativeResourceCache.extract(file, expected, () -> {
                    opened.countDown();
                    try { if (!release.await(20, TimeUnit.SECONDS)) throw new IOException("Test release deadline"); }
                    catch (InterruptedException interrupted) { throw new java.io.InterruptedIOException(); }
                    return new ByteArrayInputStream(new byte[]{1, 2, 3});
                });
                return null;
            });
            try {
                assertTrue(opened.await(10, TimeUnit.SECONDS));
                var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
                Thread contender = new Thread(() -> {
                    try { NativeResourceCache.extract(file, expected,
                            () -> { throw new AssertionError("Second cold source opened"); }); }
                    catch (Throwable error) { failure.set(error); }
                });
                contender.start();contender.interrupt();contender.join(5_000);
                assertFalse(contender.isAlive());
                assertInstanceOf(java.io.InterruptedIOException.class, failure.get());
                String javaCommand = Path.of(System.getProperty("java.home"), "bin", "java").toString();
                String classpath = Path.of(NativeResourceCache.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                        + System.getProperty("path.separator")
                        + Path.of(NativeResourceCacheLockProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                Path log = directory.resolve("third.log");
                Process third = new ProcessBuilder(javaCommand, "-Xmx24m", "-cp", classpath,
                        NativeResourceCacheLockProbe.class.getName(), directory.toString(), "try-lock")
                        .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                try {
                    assertTrue(third.waitFor(10, TimeUnit.SECONDS));
                    assertEquals(0, third.exitValue(), Files.readString(log));
                    assertTrue(Files.readString(log).contains("NATIVE_CACHE_OWNER_LOCK_HELD"));
                } finally { if (third.isAlive()) third.destroyForcibly().waitFor(); }
            } finally { release.countDown(); }
            first.get(10, TimeUnit.SECONDS);
        }
    }

    private static String hash(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
