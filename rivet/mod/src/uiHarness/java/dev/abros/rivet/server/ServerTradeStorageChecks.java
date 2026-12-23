package dev.abros.rivet.server;

import dev.abros.rivet.core.TradeBook;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import static dev.abros.rivet.server.TradeStorageFixtureChecks.*;

/** Uses actual NBT files and the native IO adapter, but no game inventory/entity simulation.
 * Full Q05 Minecraft crash fixtures remain a separate activation requirement. */
final class ServerTradeStorageChecks {
    private final Path root;
    ServerTradeStorageChecks(Path root) throws java.io.IOException { this.root = root; Files.createDirectories(root); }
    private final String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString();
    private ServerTradeStorage open() throws Exception {
        Files.createDirectories(root.resolve("playerdata"));
        return await(ServerTradeStorage.open(root.resolve("trades"), root.resolve("playerdata")));
    }
    private static <T> T await(CompletableFuture<T> future) throws Exception { return future.get(10, TimeUnit.SECONDS); }
    private static void eventually(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean());
    }
    private static void close(ServerTradeStorage storage) throws Exception { storage.stopAccepting(); eventually(storage::terminated); }
    private void receipt(String value) throws Exception {
        var data = new CompoundTag(); var forge = new CompoundTag(); forge.putString(ServerTrades.RECEIPT, value);
        data.put("NeoForgeData", forge); NbtIo.writeCompressed(data, root.resolve("playerdata").resolve(a + ".dat"));
    }
    private String create(ServerTradeStorage storage) throws Exception { return await(storage.create(a, "Alice", b, "Bob", 10, 1000, 10)).deals.keySet().iterator().next(); }

    void pendingTransferRejectsNormalHydrationAndCompletionUsesThePhysicalNbtReceipt() throws Exception {
        var storage = open(); String id = create(storage); receipt("");
        try {
            var prepared = await(storage.prepare(id, change -> change.edit(a, 1, List.of(new TradeBook.Item("fixture", 64)), 100), a, null));
            var read = new AtomicBoolean();
            var rejected = storage.query(repository -> { read.set(true); return repository.view(id); });
            assertInstanceOf(IllegalArgumentException.class, assertThrows(ExecutionException.class, () -> await(rejected)).getCause());
            assertFalse(read.get());
            assertThrows(ExecutionException.class, () -> await(storage.commit(prepared)), "No receipt yet: ownership cannot commit");
            receipt(prepared.ticket().receipt()); var completed = await(storage.commit(prepared));
            assertEquals(64, completed.view().deals.get(id).left.getFirst().count());
            assertEquals(64, await(storage.query(repository -> repository.deal(id))).left.getFirst().count());
        } finally { close(storage); }
        var reopened = open();
        try { assertEquals(64, await(reopened.query(repository -> repository.deal(id))).left.getFirst().count()); }
        finally { close(reopened); }
    }

    void missingBaselineRefusesPreparationAndLeavesTheDraftEmpty() throws Exception {
        var storage = open(); String id = create(storage);
        try {
            assertThrows(ExecutionException.class, () -> await(storage.prepare(id,
                    change -> change.edit(a, 1, List.of(new TradeBook.Item("fixture", 64)), 100), a, null)));
            assertTrue(await(storage.query(repository -> repository.deal(id))).left.isEmpty());
        } finally { close(storage); }
    }
    void commandReservationRejectsNormalWorkUntilGameAuthorization() throws Exception {
        var storage = open(); String id = create(storage); var read = new AtomicBoolean();
        try {
            var reserved = await(storage.reserve());
            assertThrows(ExecutionException.class, () -> await(storage.query(repository -> { read.set(true); return repository.deal(id); })));
            assertFalse(read.get());
            assertThrows(ExecutionException.class, () -> await(storage.cancel(new ServerTradeStorage.Reservation())));
            await(storage.cancel(reserved));
            assertEquals(1L, await(storage.view(id)).book().deals.get(id).revision);
            var accepted = await(storage.reserve());
            await(storage.mutate(accepted, id, change -> change.edit(a, 1, List.of(new TradeBook.Item("fixture", 64)), 100)));
            assertEquals(64, await(storage.view(id)).book().deals.get(id).left.getFirst().count());
        } finally { close(storage); }
    }

    void maintenanceCheckpointsTheRealThresholdAndPreservesTheSelectedDeal() throws Exception {
        var storage = open(); String id = create(storage); String component = "A".repeat(1024 * 1024); int count = 64;
        try {
            for (int index = 0; index < 80 && await(storage.query(repository -> repository.disk().journalBytes())) < 64L * 1024 * 1024; index++) {
                count = count == 64 ? 63 : 64; int next = count;
                await(storage.mutate(id, change -> change.edit(a, change.deal().revision, List.of(new TradeBook.Item(component, next)), 100)));
            }
            long before = await(storage.query(repository -> repository.disk().journalBytes()));
            assertTrue(before >= 64L * 1024 * 1024, "Actual WAL threshold reached");
            var first = await(storage.maintain()); assertTrue(first.checkpointed(), "Threshold creates a durable checkpoint");
            while (first.more()) first = await(storage.maintain());
            assertTrue(await(storage.query(repository -> repository.disk().journalBytes())) < before, "Redundant physical prefix reclaimed");
            assertEquals(count, await(storage.view(id)).book().deals.get(id).left.getFirst().count());
            assertEquals(component, await(storage.view(id)).book().deals.get(id).left.getFirst().data());
            assertFalse(await(storage.maintain()).checkpointed(), "Maintenance does not rewrite an unchanged checkpoint");
        } finally { close(storage); }
        var reopened = open();
        try { assertEquals(count, await(reopened.view(id)).book().deals.get(id).left.getFirst().count()); }
        finally { close(reopened); }
    }

    void stoppedWorkerRetainsItsRepositoryUntilTheActualOperationExits() throws Exception {
        var storage = open(); String id = create(storage); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        storage.query(repository -> {
            entered.countDown();
            while (release.getCount() != 0) try { release.await(); } catch (InterruptedException ignored) { }
            return repository.deal(id);
        });
        assertTrue(entered.await(10, TimeUnit.SECONDS)); storage.stopAccepting(); storage.worker().shutdownNow();
        assertFalse(storage.terminated());
        assertThrows(ExecutionException.class, () -> await(ServerTradeStorage.open(root.resolve("trades"), root.resolve("playerdata"))));
        release.countDown(); eventually(storage::terminated);
        var reopened = open(); try { assertEquals(id, await(reopened.query(repository -> repository.deal(id))).id); } finally { close(reopened); }
    }

    void replacementWorkerCannotCloseTheOriginalOwnersRepositoryBeforeItsFinally() throws Exception {
        var storage = open(); create(storage); var pool = (ThreadPoolExecutor) storage.worker();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>(); var replacementRan = new AtomicBoolean();
        var owner = await(storage.query(repository -> Thread.currentThread())); owner.setUncaughtExceptionHandler((thread, error) -> failure.compareAndSet(null, error));
        var original = pool.getThreadFactory();
        pool.setThreadFactory(action -> {
            var delegate = original.newThread(action); var finished = new CountDownLatch(1);
            var replacement = new Thread(() -> {
                try { delegate.run(); } catch (Throwable error) { failure.set(error); }
                finally { replacementRan.set(true); finished.countDown(); }
            }, "Rivet trade replacement fixture") {
                @Override public synchronized void start() {
                    super.start();
                    try {
                        if (!finished.await(10, TimeUnit.SECONDS)) throw new AssertionError("Replacement did not drain stopped jobs");
                        // Original owner is still inside processWorkerExit/start(), before its finally.
                        assertFalse(storage.terminated(), "Pool termination cannot precede actual owner-store close");
                    } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
                }
            };
            replacement.setDaemon(true); return replacement;
        });
        var fatal = storage.query(repository -> { entered.countDown(); release.await(); throw new AssertionError("injected owner failure"); });
        assertTrue(entered.await(10, TimeUnit.SECONDS)); var queued = new ArrayList<CompletableFuture<?>>();
        for (int i = 0; i < 20; i++) queued.add(storage.query(repository -> { fail("Stopped replacement accessed the repository"); return null; }));
        release.countDown(); assertThrows(ExecutionException.class, () -> await(fatal));
        eventually(storage::terminated); owner.join(10_000);
        assertTrue(replacementRan.get()); assertInstanceOf(AssertionError.class, failure.get()); assertEquals("injected owner failure", failure.get().getMessage());
        assertTrue(queued.stream().allMatch(CompletableFuture::isCompletedExceptionally));
        var reopened = open(); close(reopened);
    }

    void failedStartupRetainsOwnerBeforeActiveIsAssigned(net.minecraft.server.MinecraftServer server) throws Exception {
        var storage = open(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        storage.query(repository -> {
            entered.countDown();
            while (release.getCount() != 0) try { release.await(); } catch (InterruptedException ignored) { }
            return null;
        });
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            server.submit(ServerTrades::stop).get(35, TimeUnit.SECONDS);
            // Executor termination can precede repository.close() in the owner's outer finally.
            // Wait on the fixture thread, keeping all lifecycle access on the server thread.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!await(server.submit(ServerTrades::finishStop))) {
                if (System.nanoTime() >= deadline)
                    throw new AssertionError("Previous Trade owner did not close before failed construction");
                Thread.sleep(10);
            }
            server.submit(() -> {
                assertTrue(ServerTrades.finishStop(), "No active Trade runtime before failed construction");
                ServerTrades.retainStartup(storage); storage.stopAccepting(); storage.worker().shutdownNow();
                assertFalse(storage.terminated());
                assertFalse(ServerTrades.finishStop(), "A failed constructor's live owner must block restart");
                assertThrows(IllegalStateException.class, () -> ServerTrades.start(server));
            }).get(10, TimeUnit.SECONDS);
        } finally { release.countDown(); close(storage); }
        server.submit(() -> {
            assertTrue(ServerTrades.finishStop());
            assertTrue(ServerTrades.finishStop(), "Final owner release is idempotent");
        }).get(10, TimeUnit.SECONDS);
    }
}
