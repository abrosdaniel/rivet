package dev.abros.rivet.server;

import dev.abros.rivet.core.PerformanceMetrics;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/** Deliberately synchronous native durability boundary. It never changes world/inventory from IO. */
final class TradeNativePlayerSave {
    static void baseline(ServerPlayer player) throws Exception {
        gameThread(player); Path file = file(player);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) save(player, player.getPersistentData().getString(ServerTrades.RECEIPT));
    }
    static void receipt(ServerPlayer player, String receipt) throws Exception {
        gameThread(player); player.getPersistentData().putString(ServerTrades.RECEIPT, receipt); save(player, receipt);
    }
    private static void save(ServerPlayer player, String expected) throws Exception {
        long started = System.nanoTime(); boolean failed = true;
        try {
            ((dev.abros.rivet.mixin.TradePlayerSaveInvoker) player.server.getPlayerList()).rivet$saveTradePlayer(player);
            Path file = file(player);
            try (var channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { channel.force(true); }
            if (!System.getProperty("os.name", "").startsWith("Windows"))
                try (var directory = FileChannel.open(file.getParent(), StandardOpenOption.READ)) { directory.force(true); }
            if (!new TradePlayerReceipts(file.getParent()).read(player.getStringUUID()).equals(expected)) throw new IOException("Trade player receipt was not saved");
            failed = false;
        } finally { PerformanceMetrics.record("trade.player.persist", System.nanoTime() - started, failed); }
    }
    private static Path file(ServerPlayer player) { return player.server.getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve(player.getStringUUID() + ".dat"); }
    private static void gameThread(ServerPlayer player) {
        if (!player.server.isSameThread()) throw new IllegalStateException("Native Trade player save outside the game thread");
    }
    private TradeNativePlayerSave() {}
}
