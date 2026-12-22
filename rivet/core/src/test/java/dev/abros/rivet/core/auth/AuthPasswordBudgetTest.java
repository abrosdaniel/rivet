package dev.abros.rivet.core.auth;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AuthPasswordBudgetTest {
    @Test void boundsActiveAndQueuedWorkAndReleasesAfterFailure() throws Exception {
        var budget = new AuthPasswordBudget(1, 1, Duration.ofSeconds(3));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> budget.execute(() -> {
                entered.countDown();
                try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { throw new AssertionError(failure); }
                throw new IllegalStateException("KDF failed");
            }));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var second = workers.submit(() -> budget.execute(() -> 42));
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (budget.state().waiting() != 1 && System.nanoTime() < deadline) Thread.sleep(1);
                assertEquals(1, budget.state().active());
                assertEquals(1, budget.state().waiting());
                assertThrows(AuthPasswordBudget.Busy.class, () -> budget.execute(() -> fail("Overflow executed")));
            } finally { release.countDown(); }
            assertInstanceOf(IllegalStateException.class, assertThrows(java.util.concurrent.ExecutionException.class, () -> first.get(3, TimeUnit.SECONDS)).getCause());
            assertEquals(42, second.get(3, TimeUnit.SECONDS));
            assertEquals(new AuthPasswordBudget.Snapshot(1, 0, 0, 1), budget.state());
            assertEquals(7, budget.execute(() -> 7));
        } finally { release.countDown(); }
    }

    @Test void interruptionDoesNotRunWorkOrLeakAdmission() {
        var budget = new AuthPasswordBudget(1, 0, Duration.ofSeconds(1));
        Thread.currentThread().interrupt();
        try {
            assertThrows(AuthPasswordBudget.Busy.class, () -> budget.execute(() -> fail("Cancelled KDF executed")));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
        assertEquals(new AuthPasswordBudget.Snapshot(1, 0, 0, 1), budget.state());
        assertEquals(42, budget.execute(() -> 42));
    }

    @Test void expiredWaitDoesNotRunWorkAndReleasesAdmission() throws Exception {
        var budget = new AuthPasswordBudget(1, 1, Duration.ofMillis(30));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var first = worker.submit(() -> budget.execute(() -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { throw new AssertionError(failure); }
                return 1;
            }));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertThrows(AuthPasswordBudget.Busy.class,
                        () -> budget.execute(() -> fail("Expired KDF executed")));
                assertEquals(new AuthPasswordBudget.Snapshot(1, 1, 0, 1), budget.state());
            } finally { release.countDown(); }
            assertEquals(1, first.get(3, TimeUnit.SECONDS));
            assertEquals(42, budget.execute(() -> 42));
            assertEquals(new AuthPasswordBudget.Snapshot(1, 0, 0, 1), budget.state());
        } finally { release.countDown(); }
    }
}
