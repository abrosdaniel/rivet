package dev.abros.rivet.client;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public final class NativeResourceCacheProbe {
    public static void main(String[] args) throws Exception {
        long size = 96L * 1024 * 1024;
        NativeResourceCache.Source source = () -> new InputStream() {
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
        Path file = Path.of(args[0]);
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        try (var input = source.open()) {
            byte[] buffer = new byte[64 * 1024];
            for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
        }
        String expected = java.util.HexFormat.of().formatHex(digest.digest());
        NativeResourceCache.extract(file, expected, source);
        if (Files.size(file) != size) throw new AssertionError("Truncated native library");
        var timestamp = Files.getLastModifiedTime(file);
        NativeResourceCache.extract(file, expected, source);
        if (!timestamp.equals(Files.getLastModifiedTime(file))) throw new AssertionError("Valid native was rewritten");
        System.out.println("NATIVE_CACHE_OK");
    }
}
