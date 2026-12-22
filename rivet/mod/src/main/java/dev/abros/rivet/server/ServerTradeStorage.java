package dev.abros.rivet.server;

import dev.abros.rivet.core.LocalizedExecutor;
import dev.abros.rivet.core.PerformanceMetrics;
import dev.abros.rivet.core.TradeBook;
import dev.abros.rivet.core.TradeJournal;
import dev.abros.rivet.core.trade.TradeLedger;
import dev.abros.rivet.core.trade.TradeMigration;
import dev.abros.rivet.core.trade.TradeMutation;
import dev.abros.rivet.core.trade.TradeRepository;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Native Trade storage boundary.
 * One IO owner holds the repository. All Minecraft world/inventory operations stay with the
 * caller's game thread, between prepare and completion. Normal queued reads refuse pending work
 * before hydration; reserved queue slots keep commit/abort from waiting for an archive scan. */
final class ServerTradeStorage {
    @FunctionalInterface interface Query<T> { T run(TradeRepository repository) throws Exception; }
    @FunctionalInterface interface Change { void apply(TradeMutation mutation) throws Exception; }
    record Prepared(TradeLedger.Ticket ticket, String deal) {}
    record Opening(ServerTradeStorage owner, CompletableFuture<ServerTradeStorage> ready) {}
    record Reservation() {}
    record View(long sequence, TradeBook book) {}
    record Completed(long sequence, TradeBook view, Map<String, TradeJournal.Drop> rejectedDrops) {}
    record Maintenance(dev.abros.rivet.core.trade.TradeRepository.Disk disk, long checkedAt, boolean checkpointed, boolean more, boolean warning) {}
    private final LocalizedExecutor worker;
    private final Semaphore admission = new Semaphore(60);
    private final AtomicBoolean stopping = new AtomicBoolean(), ownerClosed = new AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicLong rejectedRequests = new java.util.concurrent.atomic.AtomicLong();
    private final AtomicReference<Thread> ioOwner = new AtomicReference<>();
    private final Map<CompletableFuture<?>, Boolean> outstanding = new ConcurrentHashMap<>();
    private TradeRepository repository;
    private TradePlayerReceipts receipts;
    private Prepared pending;
    private Reservation reservation;
    private boolean cleanupPending = true;

    /** Executor counters only; repository and pending transfer state stay on the IO owner. */
    com.google.gson.JsonObject queueDiagnostics() {
        var result = new com.google.gson.JsonObject();
        result.addProperty("active", worker.getActiveCount());
        result.addProperty("queued", worker.getQueue().size());
        result.addProperty("capacity", 64);
        result.addProperty("completed", worker.getCompletedTaskCount());
        result.addProperty("rejected", rejectedRequests.get());
        result.addProperty("stopping", stopping.get());
        return result;
    }

    private ServerTradeStorage() {
        worker = new LocalizedExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64), action -> {
            var thread = new Thread(() -> {
                try { action.run(); }
                finally {
                    // Also runs after shutdownNow interrupts a stuck worker. A retained repository
                    // is never closed by a different thread while its IO operation is still alive.
                    if (Thread.currentThread() == ioOwner.get()) {
                        try { if (repository != null) repository.close(); ownerClosed.set(true); }
                        catch (IOException error) { com.mojang.logging.LogUtils.getLogger().error("Rivet Trade repository close failed", error); }
                    }
                }
            }, "Rivet trade storage");
            // ThreadPoolExecutor can replace a failed worker before its wrapper finally finishes.
            // Such a replacement may drain rejected jobs, but cannot read or close this owner store.
            ioOwner.compareAndSet(null, thread); thread.setDaemon(true); return thread;
        }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy(), true);
    }

    /** Caller owns Minecraft's world lock and has not admitted players. Startup migration and
     * complete physical receipt enumeration happen on the IO owner, never by a lazy game read. */
    static CompletableFuture<ServerTradeStorage> open(Path trades, Path playerData) {
        return beginOpen(trades, playerData).ready();
    }
    /** Preserve the actual owner before awaiting startup, including timeout and cancellation. */
    static Opening beginOpen(Path trades, Path playerData) {
        var storage = new ServerTradeStorage();
        var opened = storage.submit(false, () -> {
            storage.receipts = new TradePlayerReceipts(playerData);
            Path target;
            try (var migration = TradeMigration.open(trades, storage.receipts::legacy)) {
                migration.convert(); migration.fence(); target = migration.activate();
            }
            UUID store = UUID.fromString(target.getFileName().toString().substring(3));
            storage.repository = TradeRepository.open(target, store, storage.receipts.all());
            return storage;
        });
        opened.whenComplete((value, error) -> { if (error != null) storage.stopAccepting(); });
        return new Opening(storage, opened);
    }
    <T> CompletableFuture<T> query(Query<T> query) { return normal(() -> query.run(repository)); }
    CompletableFuture<View> view(String id) { return normal(() -> new View(repository.sequence(), repository.view(id))); }

    /** Build against the current one-deal view on the IO owner. This preserves the latest global
     * notice sequence without rebasing the caller's expected deal revision or cursor ownership. */
    CompletableFuture<Prepared> prepare(String id, Change change, String player, TradeJournal.Drop drop) {
        return normal(() -> {
            var mutation = new TradeMutation(repository.view(id), id); change.apply(mutation);
            var ticket = repository.prepare(mutation.seal(), player, drop, receipts::read);
            return pending = new Prepared(ticket, id);
        });
    }
    CompletableFuture<Completed> commit(Prepared prepared) {
        return submit(false, () -> {
            matching(prepared);
            long started = System.nanoTime(); boolean failed = true;
            try {
                repository.commit(prepared.ticket(), receipts::read);
                var result = new Completed(repository.sequence(), repository.view(prepared.deal()), repository.rejectedDrops());
                pending = null; failed = false; return result;
            } finally { PerformanceMetrics.record("trade.journal.commit", System.nanoTime() - started, failed); }
        });
    }
    CompletableFuture<Completed> abort(Prepared prepared, boolean unmaterialized) {
        return submit(false, () -> {
            matching(prepared); repository.abort(prepared.ticket(), unmaterialized, receipts::read);
            var result = new Completed(repository.sequence(), repository.view(prepared.deal()), repository.rejectedDrops()); pending = null; return result;
        });
    }
    CompletableFuture<Completed> mutate(String id, Change change) {
        return normal(() -> mutateNow(id, change));
    }
    /** Admission is granted at the front of the IO queue, before the game thread rechecks rights.
     * No metadata PREPARE is durable yet; shutdown/cancellation can safely abandon this lease. */
    CompletableFuture<Reservation> reserve() { return normal(() -> reservation = new Reservation()); }
    CompletableFuture<Void> cancel(Reservation expected) {
        return submit(false, () -> { matching(expected); reservation = null; return null; });
    }
    CompletableFuture<Completed> mutate(Reservation expected, String id, Change change) {
        return submit(false, () -> {
            matching(expected);
            try { return mutateNow(id, change); }
            finally { reservation = null; }
        });
    }
    private Completed mutateNow(String id, Change change) throws Exception {
        var mutation = new TradeMutation(repository.view(id), id); change.apply(mutation);
        var ticket = repository.prepare(mutation.seal(), "", null, receipts::read);
        repository.commit(ticket, receipts::read);
        return new Completed(repository.sequence(), repository.view(id), repository.rejectedDrops());
    }
    CompletableFuture<TradeBook> create(String a, String nameA, String b, String nameB, long now, long lifetime, int limit) {
        return normal(() -> repository.view(repository.create(a, nameA, b, nameB, now, lifetime, limit, receipts::read)));
    }
    CompletableFuture<View> createView(String a, String nameA, String b, String nameB, long now, long lifetime, int limit) {
        return normal(() -> {
            String id = repository.create(a, nameA, b, nameB, now, lifetime, limit, receipts::read);
            return new View(repository.sequence(), repository.view(id));
        });
    }
    CompletableFuture<Void> inbox(String owner, boolean value) { return normal(() -> { repository.inbox(owner, value, receipts::read); return null; }); }
    CompletableFuture<Void> delivered(java.util.List<TradeBook.Notice> notices) { return normal(() -> { repository.delivered(notices, receipts::read); return null; }); }
    CompletableFuture<Maintenance> maintain() {
        return normal(() -> {
            var disk = repository.disk(); long checkedAt = System.currentTimeMillis();
            long reserve = Math.max(128L * 1024 * 1024, Math.addExact(Math.multiplyExact(disk.checkpointBytes(), 2), 64L * 1024 * 1024));
            boolean warning = disk.usableBytes() < Math.max(512L * 1024 * 1024, reserve * 2), checkpointed = false;
            if (disk.usableBytes() < 64L * 1024 * 1024) throw new IOException("Trade storage has insufficient free space for a safe pending transfer; free disk space and restart");
            long started = System.nanoTime(); boolean failed = true;
            try {
                if (disk.journalBytes() >= 64L * 1024 * 1024 && disk.usableBytes() >= reserve) {
                    repository.checkpoint(); cleanupPending = true; checkpointed = true;
                }
                if (cleanupPending) cleanupPending = repository.compact(32).more();
                failed = false; return new Maintenance(disk, checkedAt, checkpointed, cleanupPending, warning);
            } finally { PerformanceMetrics.record("trade.maintenance", System.nanoTime() - started, failed); }
        });
    }

    private void matching(Prepared prepared) throws IOException {
        if (prepared == null || pending != prepared) throw new IOException("Trade completion does not own the pending transfer");
    }
    private void matching(Reservation expected) throws IOException {
        if (expected == null || reservation != expected || pending != null) throw new IOException("Trade command does not own its IO reservation");
    }
    private <T> CompletableFuture<T> normal(java.util.concurrent.Callable<T> action) {
        return submit(true, () -> {
            if (pending != null || reservation != null) throw new IllegalArgumentException("trade.busy");
            return action.call();
        });
    }
    private <T> CompletableFuture<T> submit(boolean normal, java.util.concurrent.Callable<T> action) {
        var result = new CompletableFuture<T>();
        if (stopping.get() || normal && !admission.tryAcquire()) {
            rejectedRequests.incrementAndGet();
            result.completeExceptionally(new RejectedExecutionException("Trade storage queue is unavailable")); return result;
        }
        outstanding.put(result, Boolean.TRUE);
        try {
            worker.execute(() -> {
                try {
                    if (stopping.get()) throw new RejectedExecutionException("Trade storage is stopping");
                    if (Thread.currentThread() != ioOwner.get()) { stopAccepting(); throw new IllegalStateException("Trade IO owner changed; recovery is required"); }
                    result.complete(action.call());
                } catch (Throwable error) {
                    result.completeExceptionally(error);
                    if (error instanceof Error fatal) { stopAccepting(); throw fatal; }
                }
                finally { outstanding.remove(result); if (normal) admission.release(); }
            });
        } catch (RejectedExecutionException error) {
            rejectedRequests.incrementAndGet();
            outstanding.remove(result); if (normal) admission.release(); result.completeExceptionally(error);
        }
        return result;
    }
    void stopAccepting() {
        if (!stopping.compareAndSet(false, true)) return;
        // A cancelled reply does not prove rollback. Server lifecycle has stopped admitting users;
        // physical receipts/anchors decide any in-flight mutation on the next startup.
        for (var future : outstanding.keySet()) future.completeExceptionally(new RejectedExecutionException("Trade storage is stopping"));
        outstanding.clear();
        worker.shutdown();
    }
    ExecutorService worker() { return worker; }
    boolean terminated() { return worker.isTerminated() && ownerClosed.get(); }
}
