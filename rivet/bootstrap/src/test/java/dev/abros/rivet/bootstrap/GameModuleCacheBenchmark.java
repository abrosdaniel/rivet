package dev.abros.rivet.bootstrap;

import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/** Opt-in comparison with the extraction algorithm from baseline 9f5ac7e; not shipped. */
public final class GameModuleCacheBenchmark {
    public static void main(String[] args) throws Exception {
        boolean legacy = args[0].equals("legacy");
        if (!legacy && !args[0].equals("streaming")) throw new IllegalArgumentException("Unknown mode");
        Path runtime = Path.of(args[1]);
        if (Files.exists(runtime)) throw new IllegalArgumentException("Use a new benchmark directory");
        long size = 96L * 1024 * 1024;
        GameModuleCache.Source source = () -> new InputStream() {
            long remaining = size;
            public int read() { if (remaining == 0) return -1; remaining--; return 42; }
            public int read(byte[] data, int offset, int length) {
                if (length == 0) return 0;
                if (remaining == 0) return -1;
                int count = (int) Math.min(remaining, length);
                Arrays.fill(data, offset, offset + count, (byte) 42);
                remaining -= count;
                return count;
            }
        };
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!threads.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counters unavailable");
        threads.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        long before = threads.getThreadAllocatedBytes(thread), started = System.nanoTime();
        Path module = extract(runtime, source, legacy);
        long cold = System.nanoTime() - started;
        long coldBytes = threads.getThreadAllocatedBytes(thread) - before;
        before = threads.getThreadAllocatedBytes(thread);
        started = System.nanoTime();
        Path warm = extract(runtime, source, legacy);
        long warmNanos = System.nanoTime() - started;
        long warmBytes = threads.getThreadAllocatedBytes(thread) - before;
        if (!module.equals(warm) || Files.size(module) != size) throw new AssertionError("Wrong module");
        System.out.printf(java.util.Locale.ROOT,
                "{\"mode\":\"%s\",\"sourceBytes\":%d,\"coldMs\":%.3f,\"warmMs\":%.3f,\"coldAllocatedBytes\":%d,\"warmAllocatedBytes\":%d}%n",
                args[0], size, cold / 1e6, warmNanos / 1e6, coldBytes, warmBytes);
    }

    private static Path extract(Path runtime, GameModuleCache.Source source, boolean legacy) throws Exception {
        if (!legacy) return GameModuleCache.materialize(runtime, source);
        byte[] embedded;
        try (InputStream input = source.open()) { embedded = input.readAllBytes(); }
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(embedded));
        Files.createDirectories(runtime);
        Path module = runtime.resolve("game-" + hash + ".jar");
        if (!Files.exists(module) || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(module))).equals(hash)) {
            Path temporary = Files.createTempFile(runtime, "game-", ".tmp");
            try {
                Files.write(temporary, embedded);
                Files.move(temporary, module, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temporary); }
        }
        return module;
    }
}
