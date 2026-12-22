package dev.abros.rivet.server;

import dev.abros.rivet.core.NotificationStore;
import dev.abros.rivet.core.PgDatabase;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/** Captured database lifetime; SQL idempotency precedes durable per-key receipt acknowledgment. */
final class TradeRuntimeNotifications {
    private final ServerTradeStorage storage;
    private final PgDatabase database;
    private final ExecutorService worker = new dev.abros.rivet.core.LocalizedExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(1), action -> { var thread = new Thread(action, "Rivet trade notifications"); thread.setDaemon(true); return thread; },
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    private boolean running, stopped;
    private long nextPoll, nextWarning;
    TradeRuntimeNotifications(ServerTradeStorage storage, PgDatabase database) { this.storage = storage; this.database = database; }
    synchronized void offer() {
        long now = System.currentTimeMillis();
        if (stopped || running || now < nextPoll) return;
        running = true; nextPoll = now + 1000;
        worker.execute(() -> {
            try {
                var pending = storage.query(repository -> repository.pendingNotices(32)).get(30, TimeUnit.SECONDS);
                if (!pending.isEmpty()) {
                    var store = new NotificationStore(database);
                    for (var notice : pending) store.trade(notice);
                    storage.delivered(pending).get(30, TimeUnit.SECONDS);
                    synchronized (this) { if (pending.size() == 32) nextPoll = 0; }
                }
            } catch (Exception error) {
                Throwable cause = error instanceof java.util.concurrent.ExecutionException ? error.getCause() : error;
                synchronized (this) {
                    if (cause instanceof IllegalArgumentException && "trade.busy".equals(cause.getMessage())) nextPoll = System.currentTimeMillis() + 100;
                    else {
                        nextPoll = System.currentTimeMillis() + 10000;
                        if (!stopped && System.currentTimeMillis() >= nextWarning) {
                            nextWarning = System.currentTimeMillis() + 30000;
                            com.mojang.logging.LogUtils.getLogger().warn("Rivet Trade notifications will retry from their durable journal", error);
                        }
                    }
                }
            } finally { synchronized (this) { running = false; } }
        });
    }
    synchronized void changed() { nextPoll = 0; }
    synchronized void stopAccepting() { stopped = true; worker.shutdown(); }
    ExecutorService worker() { return worker; }
    boolean terminated() { return worker.isTerminated(); }
}
