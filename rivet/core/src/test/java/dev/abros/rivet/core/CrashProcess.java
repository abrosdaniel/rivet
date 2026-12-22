package dev.abros.rivet.core;

import com.sun.nio.file.ExtendedOpenOption;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/** On Windows the process handle can signal exit before file handles are released. */
public final class CrashProcess {
    private CrashProcess() {}

    public static void awaitRelease(Path directory) throws Exception {
        if (!System.getProperty("os.name").startsWith("Windows")) return;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (var files = Files.walk(directory)) {
            for (Path file : files.filter(p -> p.endsWith("child.log")
                    || p.getFileName().toString().endsWith(".lock")).toList()) {
                while (true) {
                    // A probe never opens the repository or replays a transaction.
                    try (var channel = FileChannel.open(file, StandardOpenOption.WRITE,
                            ExtendedOpenOption.NOSHARE_WRITE);
                         var lock = channel.tryLock()) {
                        if (lock != null) break;
                        throw new IOException("Child still holds " + file.getFileName());
                    } catch (IOException busy) {
                        if (System.nanoTime() >= deadline) throw busy;
                    }
                    Thread.sleep(25);
                }
            }
        }
    }
}
