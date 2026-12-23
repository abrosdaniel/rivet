package dev.abros.rivet.server;

import dev.abros.rivet.core.TradeBook;
import dev.abros.rivet.core.trade.TradeIndex;
import dev.abros.rivet.core.trade.TradeMutation;
import dev.abros.rivet.core.trade.TradeRepository;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Isolated native probes for the production Trade runtime; absent from the shipped JAR. */
@EventBusSubscriber(modid = "rivet")
public final class TradeCandidateFixture {
    private record Revocation(ServerPlayer player, String deal, long revision, long deadline) {}
    private static Revocation revocation;
    static boolean enabled() {
        return "true".equals(System.getenv("RIVET_TRADE_FIXTURE"))
                || "true".equals(System.getenv("RIVET_TRADE_CRASH_FIXTURE"));
    }
    @SubscribeEvent public static void started(net.neoforged.neoforge.event.server.ServerStartedEvent event) {
        if (enabled()) { active(); System.out.println("RIVET_TRADE_STORAGE_V2_ACTIVE"); }
    }
    static ServerTrades active() {
        try {
            var field = ServerTrades.class.getDeclaredField("active"); field.setAccessible(true);
            var service = (ServerTrades) field.get(null);
            if (service == null || !(service.runtime() instanceof ServerTradeRuntimeV2)) throw new IllegalStateException("Trade runtime is not active");
            return service;
        } catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
    }
    static ServerTradeStorage storage(ServerTrades service) {
        if (!(service.runtime() instanceof ServerTradeRuntimeV2 runtime)) throw new IllegalStateException("Trade writer is not active");
        try {
            var field = ServerTradeRuntimeV2.class.getDeclaredField("storage"); field.setAccessible(true);
            return (ServerTradeStorage) field.get(runtime);
        } catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
    }
    static TradeIndex.Metadata latest(TradeRepository repository, Predicate<TradeIndex.Metadata> filter) {
        Long before = null;
        for (;;) {
            var page = repository.administration(before, 100);
            for (var row : page.rows()) if (filter.test(row)) return row;
            if (page.next() == null) throw new IllegalStateException("Fixture deal is missing");
            before = page.next();
        }
    }
    static <T> void onGame(ServerPlayer player, CompletableFuture<T> future, Consumer<T> done) {
        future.whenComplete((value, error) -> player.server.execute(() -> {
            if (error != null) throw new IllegalStateException("RIVET_TRADE_CANDIDATE_FIXTURE_FAILED", error);
            done.accept(value);
        }));
    }
    static void change(TradeRepository repository, String id, Consumer<TradeMutation> action) throws Exception {
        var mutation = new TradeMutation(repository.view(id), id); action.accept(mutation);
        // Fixture-only metadata seeding. No physical inventory is read/changed by this operation.
        var ticket = repository.prepare(mutation.seal(), "", null, ignored -> "");
        repository.commit(ticket, ignored -> "");
    }
    static boolean operation(ServerPlayer player, String operation) {
        if (enabled() && TradeNavigationFixture.operation(player, operation)) return true;
        if (!enabled() || !List.of("open", "completed", "active", "cards", "review", "queuedRevoke").contains(operation)) return false;
        var storage = storage(ServerTrades.require(player)); String who = player.getStringUUID(), name = player.getGameProfile().getName();
        if (operation.equals("queuedRevoke")) {
            if (!ServerCommands.allowed(player, "rivet.trade.freeze") || revocation != null) throw new IllegalStateException("Unexpected revocation fixture permissions/state");
            onGame(player, storage.query(repository -> repository.deal(latest(repository, TradeIndex.Metadata::active).id())), deal -> {
                var release = new java.util.concurrent.CountDownLatch(1);
                storage.query(repository -> {
                    player.server.execute(() -> {
                        try {
                            ((ServerTradeRuntimeV2) ServerTrades.require(player).runtime()).adminChange(player, deal.id, deal.revision, "freeze", "queued revocation fixture");
                            player.server.getPlayerList().deop(player.getGameProfile());
                            if (ServerCommands.allowed(player, "rivet.trade.freeze")) throw new IllegalStateException("Fixture revocation did not take effect");
                            ServerFeatures.sendState(player, false);
                            revocation = new Revocation(player, deal.id, deal.revision, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10));
                        } finally { release.countDown(); }
                    });
                    if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Fixture game authorization timed out");
                    return null;
                });
            });
            return true;
        }
        if (List.of("open", "completed", "active").contains(operation)) {
            onGame(player, storage.query(repository -> latest(repository, deal -> deal.visible(who)
                    && (!operation.equals("completed") || deal.status().equals("completed") && deal.items(who))
                    && (!operation.equals("active") || deal.status().equals("open"))).id()), id -> ServerTrades.open(player, id));
            return true;
        }
        var diamond = TradeItems.encode(new ItemStack(Items.DIAMOND), player.registryAccess());
        var emerald = TradeItems.encode(new ItemStack(Items.EMERALD, 64), player.registryAccess());
        long now = System.currentTimeMillis();
        onGame(player, storage.query(repository -> {
            var known = repository.deal(latest(repository, deal -> deal.a().equals(who)).id()); String latest = null;
            for (int i = 0; i < (operation.equals("review") ? 1 : 14); i++) {
                String id = repository.create(who, name, known.b, known.nameB, now, 86400000L, 1000, ignored -> "");
                int amount = operation.equals("review") || i == 13 ? 128 : i + 1; boolean publish = operation.equals("review") || i % 2 == 1;
                change(repository, id, mutation -> {
                    mutation.edit(who, mutation.deal().revision, List.of(new TradeBook.Item(diamond.data(), amount)), 100);
                    mutation.action(who, mutation.deal().revision, "send", now);
                    mutation.edit(known.b, mutation.deal().revision, List.of(emerald), 100);
                    if (publish) mutation.action(known.b, mutation.deal().revision, "publish", now);
                });
                latest = id;
            }
            return latest;
        }), id -> { if (operation.equals("review")) ServerTrades.open(player, id); else ServerTrades.list(player, 1, 0); });
        return true;
    }
    @SubscribeEvent public static void tick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        var pending = revocation; if (pending == null) return;
        if (System.nanoTime() > pending.deadline()) throw new IllegalStateException("RIVET_TRADE_QUEUED_REVOKE_FAILED timeout");
        var service = active(); if (!service.available()) return; revocation = null;
        onGame(pending.player(), storage(service).query(repository -> repository.deal(pending.deal())), deal -> {
            pending.player().server.getPlayerList().op(pending.player().getGameProfile());
            if (deal.frozenAt != 0 || deal.revision != pending.revision()) throw new IllegalStateException("RIVET_TRADE_QUEUED_REVOKE_FAILED revoked mutation committed");
            System.out.println("RIVET_TRADE_QUEUED_REVOKE_OK current rights checked after IO barrier");
            // The screen checks the client's current permissions on every tick.
            // Send the restored snapshot before returning the administrative list.
            ServerFeatures.sendState(pending.player(), false);
            service.runtime().adminList(pending.player(), 0);
        });
    }
    private TradeCandidateFixture() {}
}
