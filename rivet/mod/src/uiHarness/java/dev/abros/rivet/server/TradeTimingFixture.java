package dev.abros.rivet.server;

import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.PerformanceMetrics;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Explicit isolated native timing window. No production timer/configuration is added. */
@EventBusSubscriber(modid = "rivet")
public final class TradeTimingFixture {
    private static String phase;
    private static long tickStart;
    static boolean operation(ServerPlayer player, String operation) throws Exception {
        if (!"true".equals(System.getenv("RIVET_TRADE_FIXTURE"))) return false;
        if (operation.equals("timingInventory") || operation.equals("timingDrop")) {
            phase = operation.equals("timingInventory") ? "inventory" : "drop";
            PerformanceMetrics.clear(); PerformanceMetrics.detailed(true);
            Files.writeString(Path.of("../trade-timing-ready.txt"), phase); return true;
        }
        if (!operation.equals("timingReportInventory") && !operation.equals("timingReportDrop")) return false;
        String expected = operation.equals("timingReportInventory") ? "inventory" : "drop";
        if (!expected.equals(phase)) throw new IllegalStateException("Unexpected Trade timing phase");
        var aggregate = PerformanceMetrics.snapshot(); var distribution = PerformanceMetrics.distributions();
        String key = expected.equals("inventory") ? "trade.player.persist" : "trade.drop.block";
        int count = expected.equals("inventory") ? 200 : 100;
        if (!aggregate.containsKey(key) || aggregate.get(key).count() != count || aggregate.get(key).failures() != 0
                || !distribution.containsKey(key) || distribution.get(key).samples() != count)
            throw new IllegalStateException("Trade timing window missed actual native saves: " + key);
        if (!(player.containerMenu instanceof TradeMenu menu)) throw new IllegalStateException("Timing container closed");
        int inventory = player.getInventory().countItem(net.minecraft.world.item.Items.DIAMOND);
        int escrow = menu.getSlot(0).getItem().getCount();
        int world = player.serverLevel().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, player.getBoundingBox().inflate(64))
                .stream().filter(item -> item.getItem().is(net.minecraft.world.item.Items.DIAMOND)).mapToInt(item -> item.getItem().getCount()).sum();
        if (inventory + escrow + world != 256 || !menu.getCarried().isEmpty()) throw new IllegalStateException("Trade timing conservation failed");
        var report = new com.google.gson.JsonObject(); report.addProperty("phase", expected); report.addProperty("samples", count);
        report.addProperty("inventory", inventory); report.addProperty("escrow", escrow); report.addProperty("world", world);
        report.add("aggregate", Json.GSON.toJsonTree(aggregate)); report.add("distribution", Json.GSON.toJsonTree(distribution));
        report.addProperty("scope", "One isolated actual client/server; native saves and tick timings, not multi-player load or live TPS guarantee");
        Files.writeString(Path.of("../trade-timing-" + expected + ".json"), Json.GSON.toJson(report));
        phase = null; PerformanceMetrics.detailed(false);
        System.out.println("RIVET_TRADE_NATIVE_TIMING_OK phase=" + expected + " samples=" + count);
        return true;
    }
    @SubscribeEvent public static void before(net.neoforged.neoforge.event.tick.ServerTickEvent.Pre event) { if (phase != null) tickStart = System.nanoTime(); }
    @SubscribeEvent public static void after(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        if (phase != null && tickStart != 0) PerformanceMetrics.record("trade.fixture.tick", System.nanoTime() - tickStart, false);
        tickStart = 0;
    }
    private TradeTimingFixture() {}
}
