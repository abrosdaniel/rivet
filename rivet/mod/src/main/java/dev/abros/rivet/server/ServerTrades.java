package dev.abros.rivet.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.abros.rivet.core.TradeBook;
import dev.abros.rivet.core.WorkerShutdown;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.common.NeoForge;

/** Native entry points and lifetime fence. The single Trade runtime owns the bounded repository,
 * while player inventories/entities remain on the game thread. Legacy files are migration input only. */
public final class ServerTrades {
    public static final String RECEIPT = "rivetTradeReceipt";
    private static ServerTrades active;
    private static ServerTradeStorage retainedStartup;
    private final MinecraftServer server;
    private final TradeRuntime runtime;
    private volatile boolean stopping;

    private ServerTrades(MinecraftServer server) throws Exception {
        this.server = server;
        runtime = new ServerTradeRuntimeV2(server);
    }
    TradeRuntime runtime() { return runtime; }
    static JsonObject diagnostics(MinecraftServer server) {
        if (!server.isSameThread()) throw new IllegalStateException("Trade diagnostics require the game thread");
        var service = active;
        if (service != null && service.server == server) return service.runtime.diagnostics();
        var result = new JsonObject();
        result.addProperty("state", retainedStartup != null ? "RECOVERING" : "UNAVAILABLE");
        return result;
    }
    static void retainStartup(ServerTradeStorage storage) {
        if (retainedStartup != null && retainedStartup != storage && !retainedStartup.terminated())
            throw new IllegalStateException("Previous Trade startup owner is still running");
        retainedStartup = Objects.requireNonNull(storage);
    }
    static void start(MinecraftServer server) throws Exception {
        if (!finishStop()) throw new IllegalStateException("Previous Rivet Trade workers have not stopped; retry after they finish or restart the process");
        active = new ServerTrades(server);
        for (var level : server.getAllLevels()) for (var entity : level.getAllEntities()) if (entity instanceof ItemEntity drop) resolveDrop(drop);
    }
    static void stop() {
        var pending = retainedStartup;
        if (pending != null) { pending.stopAccepting(); WorkerShutdown.stop(Duration.ofSeconds(25), Duration.ofSeconds(5), pending.worker()); }
        var service = active; if (service == null) return;
        service.stopping = true; service.runtime.stop(); finishStop();
    }
    static boolean finishStop() {
        var pending = retainedStartup;
        if (pending != null) { if (!pending.terminated()) return false; retainedStartup = null; }
        var service = active; if (service == null) return true;
        if (!service.stopping || !service.runtime.terminated()) return false;
        active = null; return true;
    }
    public static void install() {
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.EntityJoinLevelEvent event) -> {
            if (event.getLevel().isClientSide || !(event.getEntity() instanceof ItemEntity drop)) return;
            var service = active;
            if (service != null && service.runtime.rejectedDrop(drop)) { event.setCanceled(true); return; }
            resolveDrop(drop);
        });
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.player.PlayerEvent.Clone event) -> {
            if (event.getOriginal().getPersistentData().contains(RECEIPT)) event.getEntity().getPersistentData().putString(RECEIPT, event.getOriginal().getPersistentData().getString(RECEIPT));
        });
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) -> {
            var service = active; if (service != null && !service.stopping) service.runtime.tick();
        });
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.RegisterCommandsEvent event) -> {
            var root = Commands.literal("rivet")
                    .then(Commands.literal("trades").executes(context -> { list(context.getSource().getPlayerOrException()); return 1; })
                            .then(Commands.argument("tab", IntegerArgumentType.integer(0, 2)).then(Commands.argument("page", IntegerArgumentType.integer(0, 1000000))
                                    .executes(context -> { list(context.getSource().getPlayerOrException(), IntegerArgumentType.getInteger(context, "tab"), IntegerArgumentType.getInteger(context, "page")); return 1; }))))
                    .then(Commands.literal("trade").then(Commands.argument("player", StringArgumentType.word()).executes(context -> { create(context.getSource().getPlayerOrException(), StringArgumentType.getString(context, "player"), false); return 1; })))
                    .then(Commands.literal("gift").then(Commands.argument("player", StringArgumentType.word()).executes(context -> { create(context.getSource().getPlayerOrException(), StringArgumentType.getString(context, "player"), true); return 1; })))
                    .then(Commands.literal("tradeopen").then(Commands.argument("id", StringArgumentType.word()).executes(context -> { open(context.getSource().getPlayerOrException(), StringArgumentType.getString(context, "id")); return 1; })))
                    .then(Commands.literal("tradeinbox").executes(context -> {
                        var player = context.getSource().getPlayerOrException(); var service = require(player);
                        if (!service.available()) { error(player, new IllegalArgumentException("trade.busy")); return 0; }
                        service.runtime.inbox(player); return 1;
                    }));
            event.getDispatcher().register(root); TradeAdministration.register(event);
        });
    }
    /** Frozen pending handoff stays unavailable even when its owner is stopping or quarantined. */
    public static boolean pendingDrop(ItemEntity drop) {
        if (drop.level() == null || drop.level().isClientSide) return false;
        var service = active;
        return service == null ? drop.getPersistentData().contains(TradeDropPersistence.MARKER) : service.runtime.pendingDrop(drop);
    }
    private static void resolveDrop(ItemEntity drop) { var service = active; if (service != null) service.runtime.resolveDrop(drop); }
    static ServerTrades require(ServerPlayer player) {
        var service = active;
        if (service == null || service.server != player.server || service.stopping || !service.runtime.usable() || !AuthServer.authenticated(player) || !player.isAlive())
            throw new IllegalArgumentException("trade.unavailable");
        return service;
    }
    TradeBook view(String id, String who) { return runtime.view(id, who); }
    boolean available() { return !stopping && runtime.available(); }
    public static void list(ServerPlayer player) { list(player, 0, 0); }
    public static void list(ServerPlayer player, int tab, int page) {
        try {
            if (tab < 0 || tab > 2 || page < 0 || page > 100000) throw new IllegalArgumentException("trade.denied");
            require(player).runtime.list(player, tab, page);
        } catch (Exception failure) { error(player, failure); }
    }
    public static void create(ServerPlayer player, String name, boolean gift) {
        try {
            var service = require(player);
            if (!service.available()) throw new IllegalArgumentException("trade.busy");
            if (!ServerDatabase.settings().flag("trade.enabled")) throw new IllegalArgumentException("trade.disabled");
            service.runtime.create(player, name);
        } catch (Exception failure) { error(player, failure); }
    }
    public static void open(ServerPlayer player, String id) { try { require(player).runtime.open(player, id); } catch (Exception failure) { error(player, failure); } }
    void action(ServerPlayer player, TradeMenu menu, String action) { try { runtime.action(player, menu, action); } catch (Exception failure) { error(player, failure); menu.reload(); } }
    void transfer(ServerPlayer player, TradeMenu menu, List<ItemStack> before, List<ItemStack> after, List<TradeBook.Item> offer, ItemStack cursor) {
        transfer(player, menu, before, after, offer, cursor, ItemStack.EMPTY);
    }
    void transfer(ServerPlayer player, TradeMenu menu, List<ItemStack> before, List<ItemStack> after, List<TradeBook.Item> offer, ItemStack cursor, ItemStack dropped) {
        try { runtime.transfer(player, menu, before, after, offer, cursor, dropped); }
        catch (Exception failure) { error(player, failure); menu.reload(); }
    }
    static void closed(ServerPlayer player, String id) { var service = active; if (service != null) service.runtime.closed(player, id); }
    void refresh() { runtime.refresh(); }
    static List<ItemStack> inventory(ServerPlayer player) { var result = new ArrayList<ItemStack>(); for (int slot = 0; slot < 36; slot++) result.add(player.getInventory().getItem(slot).copy()); return result; }
    static boolean same(List<ItemStack> first, List<ItemStack> second) {
        if (first == null || second == null || first.size() != second.size()) return false;
        for (int index = 0; index < first.size(); index++) if (!ItemStack.matches(first.get(index), second.get(index))) return false;
        return true;
    }
    static JsonArray previews(List<TradeBook.Item> items, ServerPlayer player) {
        var result = new JsonArray();
        for (var item : items.stream().limit(3).toList()) {
            var stack = TradeItems.decode(item, player.registryAccess()); var icon = new JsonObject();
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(); icon.addProperty("id", id.length() <= 128 ? id : "minecraft:air");
            String name = stack.getHoverName().getString(); icon.addProperty("name", name.substring(0, Math.min(32, name.length()))); icon.addProperty("count", item.count()); result.add(icon);
        }
        return result;
    }
    static void error(ServerPlayer player, Exception failure) {
        String key = failure.getMessage(); player.sendSystemMessage(Component.translatable("rivet." + (key != null && key.startsWith("trade.") ? key : "trade.unavailable")));
    }
}
