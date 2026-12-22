package dev.abros.rivet.server;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModuleWorkersTest {
    @Test void sharedResourcesCloseOnlyAfterTheLastActualWorkerAndOnlyOnce() {
        var first = new AtomicBoolean();
        var second = new AtomicBoolean();
        var closes = new java.util.concurrent.atomic.AtomicInteger();
        ModuleWorkers.retain(new Object(), () -> first.get() && second.get(), closes::incrementAndGet);
        try {
            assertFalse(ModuleWorkers.finishStop());
            first.set(true);
            assertFalse(ModuleWorkers.finishStop());
            assertEquals(0, closes.get());
        } finally { first.set(true);second.set(true); }
        assertTrue(ModuleWorkers.finishStop());
        assertTrue(ModuleWorkers.finishStop());
        assertEquals(1, closes.get());
    }

    @Test void cancelledFutureAndExpiredShutdownDoNotReleaseTheOwner() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var result = executor.submit(() -> {
                entered.countDown();
                while (release.getCount() != 0) {
                    try { release.await(); }
                    catch (InterruptedException ignored) { /* uninterruptible external operation */ }
                }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            result.cancel(true);
            assertTrue(result.isDone());
            assertFalse(ModuleWorkers.stop(Duration.ZERO, Duration.ofMillis(10), executor));
            assertFalse(ModuleWorkers.finishStop());
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS));
            assertTrue(ModuleWorkers.finishStop());
        }
    }

    @Test void oneCompletedOwnerCannotReleaseAnotherRunningOwner() {
        var first = new AtomicBoolean();
        var second = new AtomicBoolean(true);
        ModuleWorkers.retain(first, first::get);
        ModuleWorkers.retain(second, second::get);
        try { assertFalse(ModuleWorkers.finishStop()); }
        finally { first.set(true); }
        assertTrue(ModuleWorkers.finishStop());
        assertTrue(ModuleWorkers.finishStop());
    }
}
