package dev.abros.rivet.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class GameModuleCacheTest {
    @TempDir Path directory;

    @Test void coldWarmAndCorruptCacheKeepTheSameVerifiedBytes() throws Exception {
        byte[] contents = "verified game module".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        AtomicInteger opens = new AtomicInteger();
        GameModuleCache.Source source = () -> { opens.incrementAndGet(); return new ByteArrayInputStream(contents); };
        Path runtime = directory.resolve("runtime");
        Path result = GameModuleCache.materialize(runtime, source);
        assertArrayEquals(contents, Files.readAllBytes(result));
        assertEquals(2, opens.get());
        var modified = Files.getLastModifiedTime(result);
        assertEquals(result, GameModuleCache.materialize(runtime, source));
        assertEquals(modified, Files.getLastModifiedTime(result));
        assertEquals(3, opens.get());
        Files.writeString(result, "broken");
        assertEquals(result, GameModuleCache.materialize(runtime, source));
        assertArrayEquals(contents, Files.readAllBytes(result));
        assertEquals(5, opens.get());
    }

    @Test void changedOrFailedSourceNeverPublishesPartialModule() throws Exception {
        AtomicInteger opens = new AtomicInteger();
        Path runtime = directory.resolve("runtime");
        assertThrows(IOException.class, () -> GameModuleCache.materialize(runtime,
                () -> new ByteArrayInputStream(new byte[]{(byte) opens.incrementAndGet()})));
        try (var paths = Files.list(runtime)) { assertEquals(0, paths.count()); }
        opens.set(0);
        assertThrows(IOException.class, () -> GameModuleCache.materialize(runtime, () -> {
            if (opens.incrementAndGet() > 1) throw new IOException("injected failure");
            return new ByteArrayInputStream(new byte[]{1});
        }));
        try (var paths = Files.list(runtime)) { assertEquals(0, paths.count()); }
        assertThrows(IOException.class, () -> GameModuleCache.materialize(runtime, () -> null));
    }

    @Test void rejectsSymlinksWithoutChangingTheirTargets() throws Exception {
        Path target = Files.createDirectory(directory.resolve("outside"));
        Path runtime = directory.resolve("linked");
        try {
            Files.createSymbolicLink(runtime, target);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException restricted) {
            org.junit.jupiter.api.Assumptions.abort("Symlinks unavailable: " + restricted.getClass().getSimpleName());
        }
        assertThrows(IOException.class, () -> GameModuleCache.materialize(runtime, () -> new ByteArrayInputStream(new byte[]{1})));
        Path regular = directory.resolve("regular");
        Path module = GameModuleCache.materialize(regular, () -> new ByteArrayInputStream(new byte[]{1}));
        Path external = Files.writeString(target.resolve("module"), "private");
        Files.delete(module);
        Files.createSymbolicLink(module, external);
        assertThrows(IOException.class, () -> GameModuleCache.materialize(regular, () -> new ByteArrayInputStream(new byte[]{1})));
        assertEquals("private", Files.readString(external));
    }

    @Test void extractsAndVerifiesModuleLargerThanHeap() throws Exception {
        String javaCommand = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = Path.of(GameModuleCache.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + java.io.File.pathSeparator
                + Path.of(GameModuleCacheProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path log = directory.resolve("probe.log");
        Process process = new ProcessBuilder(javaCommand, "-Xmx24m", "-cp", classpath,
                GameModuleCacheProbe.class.getName(), directory.resolve("large").toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "bounded-memory extraction timed out");
            assertEquals(0, process.exitValue(), Files.readString(log));
            assertTrue(Files.readString(log).contains("MODULE_CACHE_OK"));
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }
}
