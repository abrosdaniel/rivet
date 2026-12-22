package dev.abros.rivet.core;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** One server lifetime owns all bounded data queues; callers cannot shut down individual lanes. */
public final class ServerWorkQueues {
    public enum Lane {
        WRITE(4, 256, "Rivet storage"), CONTROL(1, 64, "Rivet server changes"), READ(2, 64, "Rivet menu reads");
        private final int threads, capacity;
        private final String threadName;
        Lane(int threads, int capacity, String threadName) {
            this.threads = threads; this.capacity = capacity; this.threadName = threadName;
        }
    }
    private final EnumMap<Lane, LocalizedExecutor> pools = new EnumMap<>(Lane.class);
    private final EnumMap<Lane, AtomicLong> rejected = new EnumMap<>(Lane.class);
    public record Snapshot(int active, int queued, int capacity, long completed, long rejected, boolean stopping, long oldestAgeMillis) {}

    public ServerWorkQueues() {
        for (Lane lane : Lane.values()) {
            rejected.put(lane, new AtomicLong());
            pools.put(lane, pool(lane.threads, lane.capacity, lane.threadName, rejected.get(lane)));
        }
    }

    private static LocalizedExecutor pool(int threads, int capacity, String name, AtomicLong rejected) {
        return new LocalizedExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), task -> {
                    var thread = new Thread(task, name);
                    thread.setDaemon(true);
                    return thread;
                }, (task, executor) -> {
                    rejected.incrementAndGet();
                    throw new RejectedExecutionException("Rivet data queue unavailable");
                }, true);
    }

    public void execute(Lane lane, Runnable task) { pools.get(lane).execute(measured(lane, task)); }
    public Future<?> submit(Lane lane, Runnable task) { return pools.get(lane).submit(measured(lane, task)); }
    public int queued(Lane lane) { return pools.get(lane).getQueue().size(); }
    /** A timed-out stop is still a live owner of its stores. */
    public boolean terminated() { return pools.values().stream().allMatch(ExecutorService::isTerminated); }

    /** Constant-cardinality diagnostics; no task descriptions, identities or payloads. */
    public Map<Lane, Snapshot> snapshot() {
        var result = new EnumMap<Lane, Snapshot>(Lane.class);
        pools.forEach((lane, pool) -> result.put(lane, new Snapshot(pool.getActiveCount(), pool.getQueue().size(),
                lane.capacity, pool.getCompletedTaskCount(),
                rejected.get(lane).get(), pool.isShutdown(), pool.oldestQueuedMillis())));
        return Collections.unmodifiableMap(result);
    }

    private static Runnable measured(Lane lane, Runnable task) {
        java.util.Objects.requireNonNull(task);
        long enqueued = PerformanceMetrics.start();
        if (enqueued == 0) return task;
        String metric = "queue." + lane.name().toLowerCase(Locale.ROOT);
        return () -> {
            PerformanceMetrics.end(metric + ".wait", enqueued);
            long started = PerformanceMetrics.start();
            boolean failed = true;
            try { task.run(); failed = false; }
            finally { if (started != 0) PerformanceMetrics.record(metric + ".work", System.nanoTime() - started, failed); }
        };
    }

    public boolean stop(Duration grace, Duration forced) {
        return WorkerShutdown.stop(grace, forced,
                pools.get(Lane.CONTROL), pools.get(Lane.READ), pools.get(Lane.WRITE));
    }
}
