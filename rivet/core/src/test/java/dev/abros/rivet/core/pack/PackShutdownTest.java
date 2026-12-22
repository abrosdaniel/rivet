package dev.abros.rivet.core.pack;

import java.net.Socket;
import java.nio.file.Path;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PackShutdownTest {
    @TempDir Path root;

    @Test void closedListenerDoesNotPretendItsUninterruptibleTransferHasTerminated() throws Exception {
        root = root.toRealPath();
        var publisher = new PackPublisher(root.resolve("source"), root.resolve("published"));
        var server = new PackServer(publisher, root.resolve("identity"), "127.0.0.1", 0, true, 0, 0, 0);
        int port = server.port();
        var field = PackServer.class.getDeclaredField("workers");field.setAccessible(true);
        var worker = (ExecutorService)field.get(server);
        var entered = new CountDownLatch(1);var release = new CountDownLatch(1);
        worker.execute(() -> {
            entered.countDown();
            while (release.getCount() != 0) try { release.await(); } catch (InterruptedException ignored) {}
        });
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));server.close();
            assertFalse(server.terminated());server.close();
            assertThrows(java.io.IOException.class, () -> { try (var socket = new Socket("127.0.0.1", port)) {} });
        } finally {
            release.countDown();server.close();assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
        }
        assertTrue(server.terminated());
    }
}
