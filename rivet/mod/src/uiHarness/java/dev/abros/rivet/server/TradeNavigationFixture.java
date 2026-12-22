package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Test-only IO barrier. The client still uses the negotiated production transport. */
@EventBusSubscriber(modid = "rivet")
public final class TradeNavigationFixture {
    private static final Path PROOF = Path.of("../trade-navigation-proof.json");
    private static CountDownLatch held;
    private static int round;
    private static ServerPlayer inflightPlayer;
    private static TradeMenu inflightMenu;
    private static long deadline;
    static boolean operation(ServerPlayer player, String operation) {
        if (!operation.equals("navHold") && !operation.equals("navRelease") && !operation.startsWith("navInflight_")) return false;
        var storage = TradeCandidateFixture.storage(ServerTrades.require(player));
        if (operation.startsWith("navInflight_")) {
            long request = Long.parseLong(operation.substring("navInflight_".length()));
            if (request <= 0 || inflightMenu != null) throw new IllegalStateException("Invalid in-flight fixture request");
            String who = player.getStringUUID();
            TradeCandidateFixture.onGame(player, storage.query(repository -> TradeCandidateFixture.latest(repository, deal -> deal.visible(who)).id()), id -> {
                // Deliberately bypass the server ticket guard: model a packet sent before cancellation.
                var runtime = (ServerTradeRuntimeV2) ServerTrades.require(player).runtime();
                TradeCandidateFixture.onGame(player, storage.view(id), view -> {
                    try {
                        var pin = ServerTradeRuntimeV2.class.getDeclaredMethod("pin", ServerTradeStorage.View.class);
                        pin.setAccessible(true); pin.invoke(runtime, view);
                    } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
                    player.openMenu(new net.minecraft.world.SimpleMenuProvider((container, inventory, owner) -> new TradeMenu(container, inventory, id), net.minecraft.network.chat.Component.literal("In-flight native fixture")), buffer -> { buffer.writeUtf(id); buffer.writeLong(request); });
                    inflightPlayer = player; inflightMenu = (TradeMenu) player.containerMenu;
                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                });
            });
        } else if (operation.equals("navHold")) {
            if (held != null) throw new IllegalStateException("Navigation fixture barrier already active");
            var release = new CountDownLatch(1); held = release; int current = ++round;
            TradeCandidateFixture.onGame(player, storage.query(repository -> {
                proof(current, "ready");
                if (!release.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("Navigation fixture barrier timed out");
                return null;
            }), ignored -> {});
        } else {
            if (held == null) throw new IllegalStateException("Navigation fixture barrier missing");
            held.countDown(); held = null; int current = round;
            TradeCandidateFixture.onGame(player, storage.query(repository -> repository.sequence()), ignored -> {
                if (player.containerMenu instanceof TradeMenu) throw new IllegalStateException("Cancelled navigation opened native menu");
                try { proof(current, "done"); } catch (Exception failure) { throw new IllegalStateException(failure); }
                System.out.println("RIVET_TRADE_NAVIGATION_SERVER_OK round=" + current);
            });
        }
        return true;
    }
    @SubscribeEvent
    public static void tick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) throws Exception {
        if (inflightMenu == null) return;
        if (inflightPlayer.containerMenu == inflightMenu) {
            if (System.nanoTime() > deadline) throw new IllegalStateException("Client did not close the stale native container");
            return;
        }
        if (inflightPlayer.containerMenu != inflightPlayer.inventoryMenu) throw new IllegalStateException("Unexpected replacement native container");
        inflightMenu = null; inflightPlayer = null;
        proof(round, "inflightClosed");
        System.out.println("RIVET_TRADE_NAVIGATION_INFLIGHT_SERVER_OK");
    }
    private static void proof(int round, String phase) throws Exception {
        var data = new JsonObject(); data.addProperty("round", round); data.addProperty("phase", phase);
        var temp = PROOF.resolveSibling("trade-navigation-proof.tmp"); Files.writeString(temp, data.toString());
        Files.move(temp, PROOF, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }
    private TradeNavigationFixture() {}
}
