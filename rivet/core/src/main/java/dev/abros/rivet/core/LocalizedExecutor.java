package dev.abros.rivet.core;

import java.util.concurrent.*;

/** Bounded worker pool which preserves the originating request's language. */
public final class LocalizedExecutor extends ThreadPoolExecutor {
    private final boolean trackQueueAge;
    public LocalizedExecutor(int core, int maximum, long keepAlive, TimeUnit unit,
                             BlockingQueue<Runnable> queue, ThreadFactory threads,
                             RejectedExecutionHandler rejection) {
        this(core, maximum, keepAlive, unit, queue, threads, rejection, false);
    }

    public LocalizedExecutor(int core, int maximum, long keepAlive, TimeUnit unit,
                             BlockingQueue<Runnable> queue, ThreadFactory threads,
                             RejectedExecutionHandler rejection, boolean trackQueueAge) {
        super(core, maximum, keepAlive, unit, queue, threads, rejection);
        this.trackQueueAge = trackQueueAge;
    }

    @Override public void execute(Runnable command) {
        // Submitted futures must remain visible to purge(), cancellation and shutdownNow().
        super.execute(command instanceof LocalizedFuture<?> ? command
                : trackQueueAge ? new QueuedRunnable(Messages.capture(command), System.nanoTime()) : Messages.capture(command));
    }

    /** Observes only waiting work, without retaining payloads or completed tasks. */
    public long oldestQueuedMillis() {
        if (!trackQueueAge) return 0;
        long now = System.nanoTime(), oldest = 0;
        for (Runnable command : getQueue()) {
            if (command instanceof Future<?> future && future.isCancelled()) continue;
            if (command instanceof Queued queued) oldest = Math.max(oldest, now - queued.enqueuedNanos());
        }
        return TimeUnit.NANOSECONDS.toMillis(oldest);
    }

    @Override protected <T> RunnableFuture<T> newTaskFor(Callable<T> action) {
        return new LocalizedFuture<>(action, trackQueueAge ? System.nanoTime() : 0);
    }

    @Override protected <T> RunnableFuture<T> newTaskFor(Runnable action, T value) {
        return new LocalizedFuture<>(Executors.callable(action,value), trackQueueAge ? System.nanoTime() : 0);
    }

    private interface Queued { long enqueuedNanos(); }
    private record QueuedRunnable(Runnable action, long enqueuedNanos) implements Runnable, Queued {
        @Override public void run() { action.run(); }
    }
    private static final class LocalizedFuture<T> extends FutureTask<T> implements Queued {
        private final Runnable localized;
        private final long enqueuedNanos;
        LocalizedFuture(Callable<T> action, long enqueuedNanos) {
            super(action); this.enqueuedNanos = enqueuedNanos; localized = Messages.capture(super::run);
        }
        @Override public long enqueuedNanos() { return enqueuedNanos; }
        @Override public void run() { localized.run(); }
    }
}
