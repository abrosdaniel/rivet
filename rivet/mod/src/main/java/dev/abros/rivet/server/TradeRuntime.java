package dev.abros.rivet.server;

import dev.abros.rivet.core.TradeBook;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;

/** Native module service boundary; inventory mutations stay on their owning game thread. */
interface TradeRuntime {
    /** Snapshot on the game thread; must not query files or wait for the IO owner. */
    com.google.gson.JsonObject diagnostics();
    boolean usable();
    boolean available();
    void stop();
    boolean terminated();
    void tick();
    boolean pendingDrop(ItemEntity item);
    void resolveDrop(ItemEntity item);
    boolean rejectedDrop(ItemEntity item);
    void list(ServerPlayer player, int tab, int page);
    void create(ServerPlayer player, String name);
    void open(ServerPlayer player, String id);
    void inbox(ServerPlayer player);
    TradeBook view(String id, String who);
    void action(ServerPlayer player, TradeMenu menu, String action);
    void transfer(ServerPlayer player, TradeMenu menu, List<ItemStack> before, List<ItemStack> after,
                  List<TradeBook.Item> offer, ItemStack cursor, ItemStack dropped);
    void closed(ServerPlayer player, String id);
    void refresh();
    void adminList(ServerPlayer player, int page);
    void adminDetail(ServerPlayer player, String id, int event, int page);
    void adminChange(ServerPlayer player, String id, long revision, String operation, String reason);
}
