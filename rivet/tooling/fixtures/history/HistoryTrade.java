package dev.abros.rivet.history;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeBook;
import dev.abros.rivet.core.TradeJournal;
import dev.abros.rivet.server.TradeItems;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Synthetic migration baseline, written by the exact published old public journal before its owner starts. */
@EventBusSubscriber(modid = "rivet_history_fixture")
public final class HistoryTrade {
    private static final UUID OTHER = UUID.fromString("0c5736ac-d4f3-4c03-b0b7-e213db5edd90");
    public static final String RECEIPT = "0dad74a8-78af-4804-8efc-e5ebd3df0481";
    private static Path expected(MinecraftServer server) { return server.getWorldPath(LevelResource.ROOT).resolve("rivet-history-trade.json"); }

    @SubscribeEvent public static void before(net.neoforged.neoforge.event.server.ServerAboutToStartEvent event) {
        if (!"seed".equals(System.getenv("RIVET_HISTORY_PHASE"))) return;
        try {
            var server = event.getServer();
            var directory = server.getWorldPath(LevelResource.ROOT).resolve("rivet/trades");
            check(!Files.exists(expected(server)) && !Files.exists(directory.resolve("book.json"))
                    && !Files.exists(directory.resolve("CURRENT")), "Historical Trade seed must be new");
            var book = new TradeBook();
            String a = HistoryData.ID.toString(), b = OTHER.toString();
            long now = System.currentTimeMillis();
            var nested = new ItemStack(Items.SHULKER_BOX);
            nested.set(DataComponents.CUSTOM_NAME, Component.literal("Historical escrow container"));
            nested.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(new ItemStack(Items.DIAMOND, 11))));
            var tool = new ItemStack(Items.DIAMOND_PICKAXE);
            tool.setDamageValue(19);tool.set(DataComponents.CUSTOM_NAME, Component.literal("Historical escrow tool"));
            var active = book.create(a, HistoryData.NAME, b, "HistoricalOffline", false, now, 86400000, 10);
            book.edit(active.id, a, active.revision, List.of(TradeItems.encode(nested, server.registryAccess()), TradeItems.encode(tool, server.registryAccess())), 100);
            book.action(active.id, a, active.revision, "send", now);
            book.edit(active.id, b, active.revision, List.of(TradeItems.encode(new ItemStack(Items.DIAMOND, 9), server.registryAccess())), 100);
            book.action(active.id, b, active.revision, "publish", now);
            book.edit(active.id, b, active.revision, List.of(TradeItems.encode(new ItemStack(Items.DIAMOND, 10), server.registryAccess())), 100);
            book.cursors.put(a, TradeItems.encode(new ItemStack(Items.EMERALD, 7), server.registryAccess()));
            book.cursorDeals.put(a, active.id);
            var completed = book.create(a, HistoryData.NAME, b, "HistoricalOffline", false, now + 1, 86400000, 10);
            book.edit(completed.id, a, completed.revision, List.of(TradeItems.encode(new ItemStack(Items.IRON_INGOT, 31), server.registryAccess())), 100);
            book.action(completed.id, a, completed.revision, "send", now);
            book.edit(completed.id, b, completed.revision, List.of(TradeItems.encode(new ItemStack(Items.GOLD_INGOT, 17), server.registryAccess())), 100);
            book.action(completed.id, b, completed.revision, "publish", now);
            book.action(completed.id, a, completed.revision, "accept", now);
            book.closedInbox.add(b);book.blocked.put(b, Set.of(a));
            check(active.active() && active.dirty(b) && completed.status.equals("completed"), "Historical Trade seed invariants");
            var journal = new TradeJournal(directory);
            journal.prepare(Json.GSON.toJsonTree(book).getAsJsonObject(), "", RECEIPT);
            journal.commit();
            var baseline = new JsonObject();
            baseline.addProperty("fixture", "synthetic published legacy Trade migration baseline");
            baseline.addProperty("playerReceipt", RECEIPT);
            baseline.add("book", Json.GSON.toJsonTree(book));
            Files.writeString(expected(server), baseline.toString());
            System.out.println("RIVET_HISTORY_TRADE_SEEDED deals=2 cursor=1 synthetic=true publishedWriter=true");
        } catch (Throwable error) {
            System.out.println("RIVET_HISTORY_TRADE_FAILED seed");
            throw new IllegalStateException("Historical Trade fixture seed failed", error);
        }
    }

    /** Called on the game thread. Candidate reads execute only through the existing storage IO owner. */
    public static CompletableFuture<Void> verify(MinecraftServer server) {
        try {
            var baseline = Json.parse(Files.readString(expected(server)), 65536);
            var expected = Json.GSON.fromJson(baseline.getAsJsonObject("book"), TradeBook.class);
            check(expected.deals.size() == 2 && expected.cursors.size() == 1 && expected.noticeSequence > 0, "Incomplete Trade baseline");
            var type = Class.forName("dev.abros.rivet.server.ServerTrades");
            var active = field(type, "active", null);
            check(active != null, "Native Trade owner not active");
            if ("legacy".equals(System.getenv("RIVET_HISTORY_TRADE_FORMAT"))) {
                // Read-only verification of the published runtime, not a second journal owner or a disk-only assertion.
                equal(expected, field(type, "book", active), "Published Trade runtime differs from seed");
                System.out.println("RIVET_HISTORY_TRADE_OK format=legacy deals=2 cursor=1 history=true components=true");
                return CompletableFuture.completedFuture(null);
            }
            check("v2".equals(System.getenv("RIVET_HISTORY_TRADE_FORMAT")), "Unknown Trade fixture format");
            var runtimeMethod = type.getDeclaredMethod("runtime");runtimeMethod.setAccessible(true);
            var runtime = runtimeMethod.invoke(active);
            check(runtime.getClass().getName().equals("dev.abros.rivet.server.ServerTradeRuntimeV2"), "Bounded Trade runtime not active");
            var storage = field(runtime.getClass(), "storage", runtime);
            var queryType = Class.forName("dev.abros.rivet.server.ServerTradeStorage$Query");
            var query = Proxy.newProxyInstance(queryType.getClassLoader(), new Class<?>[]{queryType}, (proxy, method, args) -> {
                check(method.getName().equals("run"), "Unexpected Trade fixture callback");
                var repository = args[0];
                for (var deal : expected.deals.values()) {
                    var actual = (TradeBook) invoke(repository, "view", new Class<?>[]{String.class}, deal.id);
                    equal(deal, actual.deals.get(deal.id), "Trade escrow or published draft changed");
                    equal(expected.cursors, actual.cursors, "Trade cursor changed");
                    equal(expected.cursorDeals, actual.cursorDeals, "Trade cursor ownership changed");
                    check(expected.noticeSequence == actual.noticeSequence, "Trade notice sequence changed");
                    var audits = expected.history.get(deal.id);
                    check(((Integer) invoke(repository, "historySize", new Class<?>[]{String.class}, deal.id)) == audits.size(), "Trade history count changed");
                    equal(audits, invoke(repository, "history", new Class<?>[]{String.class, int.class, int.class}, deal.id, 0, 100), "Trade history changed");
                }
                for (var snapshot : expected.snapshots.entrySet())
                    equal(snapshot.getValue(), invoke(repository, "snapshot", new Class<?>[]{String.class}, snapshot.getKey()), "Trade historical components changed");
                check(!(Boolean) invoke(repository, "inboxOpen", new Class<?>[]{String.class}, OTHER.toString()), "Trade inbox control changed");
                check((Boolean) invoke(repository, "blocked", new Class<?>[]{String.class, String.class}, OTHER.toString(), HistoryData.ID.toString()), "Trade block control changed");
                var pending = (List<?>) invoke(repository, "pendingNotices", new Class<?>[]{int.class}, 32);
                for (Object notice : pending) {
                    var actual = (TradeBook.Notice) notice;
                    equal(expected.notices.get(actual.recipient() + ":" + actual.deal()), actual, "Trade pending notice changed");
                }
                System.out.println("RIVET_HISTORY_TRADE_OK format=v2 deals=2 cursor=1 history=true components=true controls=true");
                return null;
            });
            var queryMethod = storage.getClass().getDeclaredMethod("query", queryType);queryMethod.setAccessible(true);
            @SuppressWarnings("unchecked") var result = (CompletableFuture<Void>) queryMethod.invoke(storage, query);
            return result;
        } catch (Throwable error) { return CompletableFuture.failedFuture(error); }
    }

    private static Object field(Class<?> type, String name, Object owner) throws Exception {
        var value = type.getDeclaredField(name);value.setAccessible(true);return value.get(owner);
    }
    private static Object invoke(Object owner, String name, Class<?>[] types, Object... arguments) throws Exception {
        return owner.getClass().getMethod(name, types).invoke(owner, arguments);
    }
    private static void equal(Object expected, Object actual, String message) {
        check(Json.GSON.toJsonTree(expected).equals(Json.GSON.toJsonTree(actual)), message);
    }
    private static void check(boolean valid, String message) { if (!valid) throw new IllegalStateException(message); }
    private HistoryTrade() {}
}
