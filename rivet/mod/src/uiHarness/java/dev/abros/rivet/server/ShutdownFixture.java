package dev.abros.rivet.server;

import dev.abros.rivet.core.PgDatabase;
import dev.abros.rivet.core.ServerWorkQueues;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;

/** Real lifecycle probe in a disposable server; never included in the distributed JAR. */
@EventBusSubscriber(modid = "rivet")
public final class ShutdownFixture {
    private static boolean modules() { return "modules".equals(System.getenv("RIVET_SHUTDOWN_FIXTURE")); }
    private static boolean storage() { return "storage".equals(System.getenv("RIVET_SHUTDOWN_FIXTURE")); }
    private static final CountDownLatch entered = new CountDownLatch(modules() ? 7 : storage() ? 5 : 3);
    private static final CountDownLatch finished = new CountDownLatch(modules() ? 7 : storage() ? 5 : 3);
    private static final CountDownLatch release = new CountDownLatch(1);
    private static final java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
    private static PgDatabase database;
    private static boolean enabled() { return modules() || storage() || "true".equals(System.getenv("RIVET_SHUTDOWN_FIXTURE")); }

    @SubscribeEvent public static void started(ServerStartedEvent event) throws Exception {
        if (!enabled()) return;
        database = ServerDatabase.get();
        if (storage()) {
            ((ExecutorService) field(ServerPack.class, "publications", null)).execute(ShutdownFixture::blocked);
            ((ExecutorService) field(ServerTerrain.class, "reader", null)).execute(ShutdownFixture::blocked);
            for (String name : java.util.List.of("journal", "renderer")) {
                var owner = field(ServerTerrain.class, name, null);
                ((ExecutorService) field(owner.getClass(), "worker", owner)).execute(ShutdownFixture::blocked);
                if (name.equals("renderer")) {
                    var tiles = field(owner.getClass(), "tiles", owner);
                    ((ExecutorService) field(tiles.getClass(), "worker", tiles)).execute(ShutdownFixture::blocked);
                }
            }
        } else if (modules()) {
            for (var entry : java.util.Map.of(AuthServer.class, "WORK", ServerSkins.class, "WORK",
                    ServerChatHistory.class, "worker", ServerPlayerStatistics.class, "writer", ServerApiKeys.class, "worker").entrySet())
                ((ExecutorService) field(entry.getKey(), entry.getValue(), null)).execute(ShutdownFixture::blocked);
            var domains = field(ServerApi.class, "domains", null);
            ((ExecutorService) field(domains.getClass(), "workers", domains)).execute(ShutdownFixture::blocked);
            var publisher = field(ServerNotifications.class, "publisher", null);
            ((ExecutorService) field(publisher.getClass(), "worker", publisher)).execute(ShutdownFixture::blocked);
        } else {
            ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.WRITE, ShutdownFixture::blocked);
            var trade = (ServerTrades) field(ServerTrades.class, "active", null);
            var runtime = trade.runtime();
            ((ServerTradeStorage) field(ServerTradeRuntimeV2.class, "storage", runtime)).worker().execute(ShutdownFixture::blocked);
            ((TradeRuntimeNotifications) field(ServerTradeRuntimeV2.class, "notices", runtime)).worker().execute(ShutdownFixture::blocked);
        }
        if (!entered.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Shutdown workers did not enter");
        System.out.println("RIVET_SHUTDOWN_ARMED: scope=" + (modules() ? "modules" : storage() ? "storage" : "data") + ", workers ignore interruption");
        event.getServer().halt(false);
    }

    private static Object field(Class<?> type, String name, Object owner) throws Exception {
        var field = type.getDeclaredField(name); field.setAccessible(true); return field.get(owner);
    }

    private static void blocked() {
        entered.countDown();
        while (release.getCount() != 0) {
            try { release.await(); } catch (InterruptedException ignored) { /* emulate stuck external I/O */ }
        }
        try { database.transaction(() -> { try (var query = database.connection().createStatement()) { query.execute("SELECT 1"); } return null; }); }
        catch (Throwable problem) { failure.compareAndSet(null, problem); }
        finally { finished.countDown(); }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void stopped(ServerStoppedEvent event) throws Exception {
        if (!enabled()) return;
        try {
            if (modules() || storage() ? ModuleWorkers.finishStop() : ServerDataRuntime.finishStop() || ServerTrades.finishStop())
                throw new IllegalStateException("Timed-out workers lost their owner");
            if (ServerDatabase.reset() || ServerDatabase.get() != database)
                throw new IllegalStateException("Database closed or replaced under live workers");
            database.transaction(() -> {
                try (var query = database.connection().createStatement(); var result = query.executeQuery("SELECT 1")) {
                    if (!result.next() || result.getInt(1) != 1) throw new IllegalStateException("Retained database unavailable");
                }
                return null;
            });
            if (!modules() && !storage()) {
                boolean dataDenied = false, tradeDenied = false;
                try { ServerDataRuntime.start(); } catch (IllegalStateException expected) { dataDenied = true; }
                try { ServerTrades.start(event.getServer()); } catch (IllegalStateException expected) { tradeDenied = true; }
                if (!dataDenied || !tradeDenied) throw new IllegalStateException("A replacement owner started during drain");
            }
            release.countDown();
            if (!finished.await(5, TimeUnit.SECONDS) || failure.get() != null)
                throw new IllegalStateException("Draining worker lost its database", failure.get());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!ServerDatabase.reset()) {
                if (System.nanoTime() > deadline) throw new IllegalStateException("Workers failed to drain after release");
                TimeUnit.MILLISECONDS.sleep(25);
            }
            boolean closed = false;
            try { database.transaction(() -> null); } catch (Exception expected) { closed = true; }
            if (!closed || !ServerDatabase.reset()) throw new IllegalStateException("Final close is not complete/idempotent");
            System.out.println("RIVET_SHUTDOWN_OK: stores retained during timeout, restart denied, final close after termination");
        } finally { release.countDown(); }
    }
}
