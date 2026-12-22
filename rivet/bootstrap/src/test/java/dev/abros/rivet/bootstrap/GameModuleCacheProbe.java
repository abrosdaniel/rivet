package dev.abros.rivet.bootstrap;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public final class GameModuleCacheProbe {
    public static void main(String[] args) throws Exception {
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
        Path runtime = Path.of(args[0]);
        Path module = GameModuleCache.materialize(runtime, source);
        if (Files.size(module) != size || !module.equals(GameModuleCache.materialize(runtime, source))) {
            throw new AssertionError("Wrong extracted module");
        }
        System.out.println("MODULE_CACHE_OK");
    }
}
