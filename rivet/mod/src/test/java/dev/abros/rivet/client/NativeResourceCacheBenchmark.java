package dev.abros.rivet.client;

import java.lang.management.ManagementFactory;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/** Opt-in benchmark against the exact published extractor, without loading a native library. */
public final class NativeResourceCacheBenchmark {
    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !(args[0].equals("published") || args[0].equals("streaming"))) {
            throw new IllegalArgumentException("mode published-game.jar resource fresh-output-directory");
        }
        Path published = Path.of(args[1]), directory = Path.of(args[3]);
        Files.createDirectory(directory);
        String resource = args[2];
        int slash = resource.lastIndexOf('/');
        String prefix = "/" + resource.substring(0, slash + 1), name = resource.substring(slash + 1);
        Path file = directory.resolve(name);
        var counters = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!counters.isThreadAllocatedMemorySupported()) throw new IllegalStateException("No allocation counters");
        counters.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        try (var loader = new URLClassLoader(new java.net.URL[]{published.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            Class<?> historical = loader.loadClass("dev.abros.rivet.client.SkiaNative");
            var extract = historical.getDeclaredMethod("extract", String.class, String.class, Path.class);
            extract.setAccessible(true);
            NativeResourceCache.Source source = () -> loader.getResourceAsStream(resource);
            String expected;
            try (var input = source.open()) {
                if (input == null) throw new IllegalArgumentException("Missing resource " + resource);
                expected = sha256(input);
            }
            for (int iteration = -3; iteration < 15; iteration++) {
                for (String state : new String[]{"cold", "warm"}) {
                    if (state.equals("cold")) Files.deleteIfExists(file);
                    var timestamp = state.equals("warm") ? Files.getLastModifiedTime(file) : null;
                    long allocated = counters.getThreadAllocatedBytes(thread), started = System.nanoTime();
                    if (args[0].equals("published")) extract.invoke(null, prefix, name, directory);
                    else NativeResourceCache.extract(file, expected, source);
                    long elapsed = System.nanoTime() - started;
                    allocated = counters.getThreadAllocatedBytes(thread) - allocated;
                    try (var input = Files.newInputStream(file)) {
                        if (!expected.equals(sha256(input))) throw new AssertionError("Extracted bytes differ");
                    }
                    if (timestamp != null && !timestamp.equals(Files.getLastModifiedTime(file))) {
                        throw new AssertionError("Valid cached resource was rewritten");
                    }
                    if (iteration >= 0) System.out.printf(Locale.ROOT,
                            "{\"mode\":\"%s\",\"resource\":\"%s\",\"state\":\"%s\",\"iteration\":%d,\"nanos\":%d,\"allocatedBytes\":%d,\"bytes\":%d,\"sha256\":\"%s\"}%n",
                            args[0], resource, state, iteration, elapsed, allocated, Files.size(file), expected);
                }
            }
        }
    }

    private static String sha256(java.io.InputStream input) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[64 * 1024];
        for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
        return HexFormat.of().formatHex(digest.digest());
    }
}
