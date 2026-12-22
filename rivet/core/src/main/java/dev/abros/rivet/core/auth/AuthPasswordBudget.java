package dev.abros.rivet.core.auth;

import dev.abros.rivet.core.Messages;
import dev.abros.rivet.core.PerformanceMetrics;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Shared by game and external API callers; this budget creates no threads. */
public final class AuthPasswordBudget {
    public record Snapshot(int capacity, int active, int waiting, long rejected) {}
    public static final class Busy extends IllegalArgumentException {
        Busy() { super(Messages.text("rivet.core.auth_busy_try_again_later_cddb40da")); }
    }
    // Argon2 uses 64 MiB per invocation. Reserve at most one eighth of the heap,
    // with one invocation as the minimum and two as the CPU/memory ceiling.
    private static final AuthPasswordBudget SHARED = new AuthPasswordBudget(
            (int)Math.max(1, Math.min(Math.min(2, Runtime.getRuntime().availableProcessors()), Runtime.getRuntime().maxMemory() / (8L * 64 * 1024 * 1024))),
            16, Duration.ofSeconds(2));
    private final Semaphore admission, work;
    private final int capacity;
    private final long timeoutNanos;
    private final AtomicInteger active = new AtomicInteger(), waiting = new AtomicInteger();
    private final AtomicLong rejected = new AtomicLong();

    AuthPasswordBudget(int capacity, int queue, Duration timeout) {
        if (capacity < 1 || queue < 0 || timeout.isNegative()) throw new IllegalArgumentException();
        this.capacity = capacity;
        this.timeoutNanos = timeout.toNanos();
        this.work = new Semaphore(capacity, true);
        this.admission = new Semaphore(capacity + queue, true);
    }
    public static Snapshot snapshot() { return SHARED.state(); }
    static <T> T compute(Supplier<T> operation) { return SHARED.execute(operation); }
    Snapshot state() { return new Snapshot(capacity, active.get(), waiting.get(), rejected.get()); }

    <T> T execute(Supplier<T> operation) {
        if (!admission.tryAcquire()) throw busy();
        boolean acquired = false;
        waiting.incrementAndGet();
        long queued = PerformanceMetrics.start();
        try {
            try { acquired = work.tryAcquire(timeoutNanos, TimeUnit.NANOSECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw busy(); }
            if (!acquired) throw busy();
        } finally {
            waiting.decrementAndGet();
            PerformanceMetrics.end("auth.kdf.queue", queued);
            if (!acquired) admission.release();
        }
        active.incrementAndGet();
        long started = PerformanceMetrics.start();
        try { return operation.get(); }
        finally {
            PerformanceMetrics.end("auth.kdf.work", started);
            active.decrementAndGet();
            work.release();
            admission.release();
        }
    }
    private Busy busy() { rejected.incrementAndGet(); return new Busy(); }
}
