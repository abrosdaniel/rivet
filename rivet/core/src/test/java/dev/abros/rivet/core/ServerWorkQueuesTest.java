package dev.abros.rivet.core;

import dev.abros.rivet.core.modules.ModuleRuntime;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static dev.abros.rivet.core.ServerWorkQueues.Lane.*;
import static org.junit.jupiter.api.Assertions.*;

class ServerWorkQueuesTest {
    private static final Duration WAIT = Duration.ofSeconds(3);

    @Test void ageCountsWaitingTasksAndReleasesCancelledAndCompletedWork() throws Exception {
        var queues=new ServerWorkQueues();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        try {
            queues.execute(CONTROL,()->{entered.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
            assertTrue(entered.await(3,TimeUnit.SECONDS));
            assertEquals(0,queues.snapshot().get(CONTROL).oldestAgeMillis(),"Running work is not queued");
            var cancelled=queues.submit(CONTROL,()->fail("Cancelled work ran"));
            Thread.sleep(20);
            assertTrue(queues.snapshot().get(CONTROL).oldestAgeMillis()>0);
            assertTrue(cancelled.cancel(false));assertEquals(0,queues.snapshot().get(CONTROL).oldestAgeMillis());
            var completed=new CountDownLatch(1);queues.execute(CONTROL,completed::countDown);
            Thread.sleep(20);assertTrue(queues.snapshot().get(CONTROL).oldestAgeMillis()>0);
            release.countDown();assertTrue(completed.await(3,TimeUnit.SECONDS));
            assertEquals(0,queues.snapshot().get(CONTROL).oldestAgeMillis());
        } finally {release.countDown();assertTrue(queues.stop(WAIT,WAIT));}
    }

    @Test void fullWriteQueueDoesNotBlockReadsOrControlOrRunOnCaller() throws Exception {
        var queues = new ServerWorkQueues();
        var entered = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        var rejectedRan = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            for (int i = 0; i < 4; i++) queues.execute(WRITE, () -> {
                entered.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            for (int i = 0; i < 256; i++) queues.submit(WRITE, () -> {});
            assertEquals(256, queues.queued(WRITE));
            assertThrows(RejectedExecutionException.class, () -> queues.execute(WRITE, () -> rejectedRan.set(true)));
            assertFalse(rejectedRan.get());
            var full = queues.snapshot().get(WRITE);
            assertEquals(4, full.active());
            assertEquals(256, full.queued());
            assertEquals(256, full.capacity());
            assertEquals(1, full.rejected());
            assertFalse(full.stopping());
            queues.submit(READ, () -> {}).get(3, TimeUnit.SECONDS);
            queues.submit(CONTROL, () -> {}).get(3, TimeUnit.SECONDS);
        } finally { release.countDown(); assertTrue(queues.stop(WAIT, WAIT)); }
    }

    @Test void forcedStopCancelsQueuedFuturesAndFreshLifetimeAcceptsWork() throws Exception {
        var queues = new ServerWorkQueues();
        var entered = new CountDownLatch(1);
        try {
            queues.execute(CONTROL, () -> {
                entered.countDown();
                try { new CountDownLatch(1).await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var pending = queues.submit(CONTROL, () -> fail("Queued task must not run"));
            assertTrue(queues.stop(Duration.ZERO, WAIT));
            assertTrue(queues.snapshot().get(CONTROL).stopping());
            assertTrue(pending.isCancelled());
            assertThrows(CancellationException.class, () -> pending.get(1, TimeUnit.SECONDS));
            for (var lane : ServerWorkQueues.Lane.values())
                assertThrows(RejectedExecutionException.class, () -> queues.submit(lane, () -> {}));
            var fresh = new ServerWorkQueues();
            try { fresh.submit(CONTROL, () -> {}).get(3, TimeUnit.SECONDS); }
            finally { assertTrue(fresh.stop(WAIT, WAIT)); }
        } finally { queues.stop(Duration.ZERO, WAIT); }
    }

    @Test void optInMetricsSeparateQueueWaitAndExecutionWithoutPayloadLabels() throws Exception {
        var queues = new ServerWorkQueues();
        PerformanceMetrics.clear(); PerformanceMetrics.detailed(true);
        try {
            queues.submit(READ, () -> {}).get(3, TimeUnit.SECONDS);
            assertThrows(ExecutionException.class, () -> queues.submit(CONTROL,
                    () -> { throw new IllegalStateException("private input"); }).get(3, TimeUnit.SECONDS));
            var values = PerformanceMetrics.snapshot();
            assertEquals(1, values.get("queue.read.wait").count());
            assertEquals(1, values.get("queue.read.work").count());
            assertEquals(1, values.get("queue.control.work").failures());
            assertTrue(values.keySet().stream().allMatch(key -> key.matches("queue\\.(read|control)\\.(wait|work)")));
        } finally {
            queues.stop(WAIT, WAIT);
            PerformanceMetrics.detailed(false); PerformanceMetrics.clear();
        }
    }

    @Test void failedModuleStartStopsPartiallyStartedQueues() {
        var queues = new AtomicReference<ServerWorkQueues>();
        var runtime = new ModuleRuntime<Object>(List.of(new ModuleRuntime.Module<Object>("data", List.of(), c -> true,
                c -> { queues.set(new ServerWorkQueues()); queues.get().execute(READ, () -> {}); throw new IllegalStateException("Startup failed"); },
                c -> assertTrue(queues.get().stop(WAIT, WAIT)))));
        assertThrows(IllegalStateException.class, () -> runtime.start(new Object()));
        assertTrue(runtime.active().isEmpty());
        assertThrows(RejectedExecutionException.class, () -> queues.get().execute(READ, () -> {}));
    }

    @Test void timeoutDoesNotReportAnInterruptIgnoringWorkerAsTerminated() throws Exception {
        var queues = new ServerWorkQueues();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var running = queues.submit(WRITE, () -> {
                entered.countDown();
                while (release.getCount() != 0) {
                    try { release.await(); } catch (InterruptedException ignored) { /* controlled stuck I/O */ }
                }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertFalse(queues.stop(Duration.ZERO, Duration.ofMillis(5)));
            assertFalse(queues.terminated());
            assertFalse(running.isDone(), "Timeout must not pretend the operation has rolled back");
            assertThrows(RejectedExecutionException.class, () -> queues.submit(WRITE, () -> {}));
            release.countDown();
            running.get(3, TimeUnit.SECONDS);
            assertTrue(queues.stop(Duration.ZERO, WAIT));
            assertTrue(queues.terminated());
        } finally { release.countDown(); queues.stop(Duration.ZERO, WAIT); }
    }
}
