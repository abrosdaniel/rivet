package dev.abros.rivet.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Child JVM used only to exercise the real OS lock and cache recheck. */
public final class NativeResourceCacheLockProbe {
    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]);
        if (args.length == 2 && args[1].equals("try-lock")) {
            try (var channel = java.nio.channels.FileChannel.open(directory.resolve("native.lock"),
                    java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE);
                 var lock = channel.tryLock()) {
                if (lock != null) throw new AssertionError("Another launcher lost its OS lock");
                System.out.println("NATIVE_CACHE_OWNER_LOCK_HELD");
            }
            return;
        }
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(new byte[]{1, 2, 3}));
        Files.writeString(directory.resolve("ready"), "ready");
        NativeResourceCache.extract(directory.resolve("native"), expected,
                () -> { throw new AssertionError("Concurrent cached native must not be opened again"); });
        System.out.println("NATIVE_CACHE_LOCK_OK");
    }
}
