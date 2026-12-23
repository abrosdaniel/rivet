package dev.abros.rivet.server;

import dev.abros.rivet.core.PerformanceMetrics;
import dev.abros.rivet.core.TradeBook;
import dev.abros.rivet.core.TradeJournal;
import dev.abros.rivet.core.WorkerShutdown;
import dev.abros.rivet.core.trade.TradeIndex;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.neoforge.common.NeoForge;

/** Native Trade runtime backed by the versioned per-deal repository.
 * Game thread owns pins, inventories and ItemEntity. IO owns the repository; no archive map is exposed. */
final class ServerTradeRuntimeV2 implements TradeRuntime {
    private record Boot(long sequence, Map<String, TradeJournal.Drop> rejected, Map<String, String> closedCursors) {}
    private final MinecraftServer server;
    private final ServerTradeStorage storage;
    private final TradeRuntimeNotifications notices;
    private final Map<String, ServerTradeStorage.View> pins = new HashMap<>();
    private final Map<String, String> closedCursors = new LinkedHashMap<>();
    private final ArrayDeque<String> expiring = new ArrayDeque<>();
    private final Set<UUID> pendingDrops = new HashSet<>();
    private Map<String, TradeJournal.Drop> rejected;
    private boolean busy, failed;
    private volatile boolean stopping;
    private long observed, nextExpiry, nextMaintenance, nextDiskWarning;
    private ServerTradeStorage.Maintenance lastMaintenance;

    @Override public com.google.gson.JsonObject diagnostics() {
        if (!server.isSameThread()) throw new IllegalStateException("Trade diagnostics require the game thread");
        var result = new com.google.gson.JsonObject();
        result.addProperty("state", failed ? "FAILED" : stopping ? "STOPPING" : busy ? "BUSY" : "READY");
        result.addProperty("sequence", observed);
        result.addProperty("openViews", pins.size());
        result.addProperty("pendingDrops", pendingDrops.size());
        result.add("queue", storage.queueDiagnostics());
        if (lastMaintenance != null) {
            result.addProperty("diskCheckedAt", lastMaintenance.checkedAt());
            result.addProperty("journalBytes", lastMaintenance.disk().journalBytes());
            result.addProperty("checkpointBytes", lastMaintenance.disk().checkpointBytes());
            result.addProperty("usableBytes", lastMaintenance.disk().usableBytes());
            result.addProperty("lowSpace", lastMaintenance.warning());
        }
        return result;
    }

    ServerTradeRuntimeV2(MinecraftServer server) throws Exception {
        this.server = server;
        var opening = ServerTradeStorage.beginOpen(server.getWorldPath(LevelResource.ROOT).resolve("rivet/trades"), server.getWorldPath(LevelResource.PLAYER_DATA_DIR));
        storage = opening.owner();
        try {
            opening.ready().get(120, TimeUnit.SECONDS);
            var boot = storage.query(repository -> {
                var closed = new HashMap<String, String>(); var links = repository.cursorDeals();
                for (String owner : repository.cursors().keySet()) {
                    String id = links.get(owner); TradeIndex.Metadata selected = null;
                    if (id == null) {
                        for (var tab : List.of(TradeIndex.Tab.INCOMING, TradeIndex.Tab.OUTGOING, TradeIndex.Tab.CLOSED)) {
                            var rows = repository.page(owner, tab, null, 1).rows();
                            if (!rows.isEmpty() && (selected == null || selected.ordinal() < rows.getFirst().ordinal())) selected = rows.getFirst();
                        }
                        if (selected != null) id = selected.id();
                    }
                    if (id != null && !repository.deal(id).active()) closed.put(owner, id);
                }
                return new Boot(repository.sequence(), repository.rejectedDrops(), Map.copyOf(closed));
            }).get(120, TimeUnit.SECONDS);
            observed = boot.sequence(); rejected = boot.rejected(); closedCursors.putAll(boot.closedCursors());
            notices = new TradeRuntimeNotifications(storage, ServerDatabase.get());
        } catch (Exception error) {
            // Construction precedes ServerTrades.active assignment. Even a cancelled readiness
            // future must retain its IO owner until migration/recovery and close actually finish.
            ServerTrades.retainStartup(storage);
            storage.stopAccepting(); WorkerShutdown.stop(java.time.Duration.ofSeconds(25), java.time.Duration.ofSeconds(5), storage.worker()); throw error;
        }
    }
    @Override public boolean usable() { return !failed && !stopping; }
    @Override public boolean available() { return usable() && !busy; }
    @Override public void stop() {
        stopping = true; notices.stopAccepting(); storage.stopAccepting();
        if (!WorkerShutdown.stop(java.time.Duration.ofSeconds(25), java.time.Duration.ofSeconds(5), storage.worker(), notices.worker()))
            com.mojang.logging.LogUtils.getLogger().error("Rivet Trade workers are still running; retaining their stores and blocking restart");
    }
    @Override public boolean terminated() { return storage.terminated() && notices.terminated(); }
    @Override public boolean pendingDrop(ItemEntity item) { return pendingDrops.contains(item.getUUID()) || rejected.containsKey(item.getStringUUID()); }
    @Override public boolean rejectedDrop(ItemEntity item) { return rejected.containsKey(item.getStringUUID()); }
    @Override public void resolveDrop(ItemEntity item) {
        if (rejectedDrop(item)) item.discard();
        else if (!pendingDrops.contains(item.getUUID()) && item.getPersistentData().contains(TradeDropPersistence.MARKER)) item.getPersistentData().remove(TradeDropPersistence.MARKER);
    }
    private void release(ItemEntity drop) { if (drop != null) { pendingDrops.remove(drop.getUUID()); drop.getPersistentData().remove(TradeDropPersistence.MARKER); } }
    @Override public TradeBook view(String id, String who) {
        var pin = pins.get(id); if (pin == null) throw new IllegalArgumentException("trade.busy");
        pin.book().require(id, who); return pin.book();
    }
    private void pin(ServerTradeStorage.View view) {
        String id = view.book().deals.keySet().iterator().next(); var previous = pins.get(id);
        if (previous == null || previous.sequence() <= view.sequence()) pins.put(id, view);
        observed = Math.max(observed, view.sequence());
    }
    private void completed(ServerTradeStorage.Completed result) {
        pin(new ServerTradeStorage.View(result.sequence(), result.view())); rejected = result.rejectedDrops(); notices.changed();
    }
    private boolean player(ServerPlayer player) {
        return usable() && player.server == server && server.getPlayerList().getPlayer(player.getUUID()) == player
                && player.connection.getConnection().isConnected() && player.isAlive() && AuthServer.authenticated(player);
    }
    private boolean staff(ServerPlayer player, String right) { return player(player) && ServerCommands.allowed(player, "rivet.trade.view") && ServerCommands.allowed(player, right); }
    private ServerTradeNavigation.Ticket navigation(ServerPlayer player) { return ServerTradeNavigation.begin(player); }
    private boolean current(ServerPlayer player, ServerTradeNavigation.Ticket request) { return player(player) && ServerTradeNavigation.current(request); }
    private <T> void query(ServerPlayer player, CompletableFuture<T> future, Consumer<T> reply) {
        future.whenComplete((value, error) -> server.execute(() -> {
            if (!player(player)) return;
            if (error != null) error(player, error); else try { reply.accept(value); } catch (Exception failure) { error(player, failure); }
        }));
    }
    private <T> void mutate(ServerPlayer player, Supplier<CompletableFuture<T>> operation, Consumer<T> reply) {
        if (!available()) { if (player != null) ServerTrades.error(player, new IllegalArgumentException("trade.busy")); return; }
        busy = true;
        try {
            operation.get().whenComplete((value, error) -> server.execute(() -> {
                if (stopping || failed) return; busy = false;
                if (error != null) { error(player, error); return; }
                try { reply.accept(value); } catch (Exception failure) { error(player, failure); }
            }));
        } catch (Exception error) { busy = false; error(player, error); }
    }
    private void error(ServerPlayer player, Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof java.util.concurrent.CompletionException || cause instanceof java.util.concurrent.ExecutionException) && cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof IllegalArgumentException || cause instanceof RejectedExecutionException) {
            if (player != null && player(player)) ServerTrades.error(player, cause instanceof RejectedExecutionException ? new IllegalArgumentException("trade.busy") : (Exception) cause);
            return;
        }
        fail(cause);
    }
    private void fail(Throwable error) {
        if (failed || stopping) return; failed = true; busy = false; notices.stopAccepting(); storage.stopAccepting();
        com.mojang.logging.LogUtils.getLogger().error("Rivet trade storage failed; transfers suspended until recovery", error);
        for (var player : server.getPlayerList().getPlayers()) if (player.containerMenu instanceof TradeMenu) {
            player.closeContainer(); player.connection.disconnect(Component.translatable("rivet.trade.storage"));
        }
    }
    @Override public void list(ServerPlayer player, int tab, int page) {
        var request = navigation(player); String who = player.getStringUUID();
        query(player, storage.query(repository -> TradeRuntimeViews.page(repository, who, tab, page, false)), result -> {
            if (current(player, request)) ServerTradeNavigation.send(request, TradeRuntimeViews.playerList(player, result, tab, page), List.of());
        });
    }
    @Override public void create(ServerPlayer player, String name) {
        var identity = new PlayerDirectory(server).byName(name).orElseThrow(() -> new IllegalArgumentException("trade.player"));
        String who = player.getStringUUID(), ownName = player.getGameProfile().getName(), other = identity.getId().toString(), otherName = identity.getName();
        long now = System.currentTimeMillis(), lifetime = ServerDatabase.settings().number("trade.days") * 86400000L; int limit = ServerDatabase.settings().number("trade.maxOutgoing");
        var request = navigation(player); var previousMenu = player.containerMenu;
        mutate(player, () -> storage.createView(who, ownName, other, otherName, now, lifetime, limit), result -> {
            observed = Math.max(observed, result.sequence());
            if (current(player, request) && player.containerMenu == previousMenu) {
                pin(result); ServerTradeNavigation.continueWith(request, () -> open(player, result.book().deals.keySet().iterator().next()));
            }
        });
    }
    @Override public void open(ServerPlayer player, String id) {
        if (!available()) throw new IllegalArgumentException("trade.busy");
        var request = navigation(player); var previousMenu = player.containerMenu;
        query(player, storage.view(id), result -> {
            if (!current(player, request) || player.containerMenu != previousMenu) return;
            if (!available()) throw new IllegalArgumentException("trade.busy");
            if (result.sequence() < observed) { ServerTradeNavigation.continueWith(request, () -> open(player, id)); return; }
            result.book().require(id, player.getStringUUID()); pin(result); var deal = view(id, player.getStringUUID()).deals.get(id);
            ServerTradeNavigation.open(request, id, new SimpleMenuProvider((container, inventory, owner) -> new TradeMenu(container, inventory, id),
                    Component.translatable("rivet.trade.title", deal.a.equals(player.getStringUUID()) ? deal.nameB : deal.nameA)));
        });
    }
    @Override public void inbox(ServerPlayer player) {
        String who = player.getStringUUID(); var request = navigation(player); var previousMenu = player.containerMenu;
        mutate(player, () -> storage.query(repository -> repository.inboxOpen(who)).thenCompose(open -> storage.inbox(who, !open)), ignored -> {
            if (current(player, request) && player.containerMenu == previousMenu) ServerTradeNavigation.continueWith(request, () -> list(player, 0, 0));
        });
    }
    @Override public void action(ServerPlayer player, TradeMenu menu, String action) {
        String id = menu.dealId, who = player.getStringUUID(); long revision = menu.revision, now = System.currentTimeMillis();
        var deal = view(id, who).require(id, who);
        if (!action.equals("cancel") && !ServerDatabase.settings().flag("trade.enabled")) throw new IllegalArgumentException("trade.disabled");
        if (action.equals("accept")) {
            var other = server.getPlayerList().getPlayer(UUID.fromString(deal.a.equals(who) ? deal.b : deal.a)); int radius = ServerDatabase.settings().number("trade.radius");
            if (radius > 0 && (other == null || other.level() != player.level() || other.distanceToSqr(player) > (double) radius * radius)
                    || ServerDatabase.settings().flag("trade.sameDimension") && (other == null || other.level() != player.level())) throw new IllegalArgumentException("trade.distance");
        }
        mutate(player, () -> storage.mutate(id, change -> change.action(who, revision, action, now)), result -> { completed(result); refresh(); });
    }
    @Override public void transfer(ServerPlayer player, TradeMenu menu, List<ItemStack> before, List<ItemStack> after,
                                   List<TradeBook.Item> offer, ItemStack cursor, ItemStack dropped) {
        if (!available()) throw new IllegalArgumentException("trade.busy");
        String id = menu.dealId, who = player.getStringUUID(); long revision = menu.revision, now = System.currentTimeMillis();
        var pinned = view(id, who); var deal = pinned.require(id, who);
        var original = new ArrayList<TradeBook.Item>(deal.items(who)); for (var stack : before) original.add(TradeItems.encode(stack, player.registryAccess())); original.add(pinned.cursors.get(who));
        var proposed = new ArrayList<TradeBook.Item>(offer); for (var stack : after) proposed.add(TradeItems.encode(stack, player.registryAccess()));
        var carried = TradeItems.encode(cursor, player.registryAccess()); proposed.add(carried); proposed.add(TradeItems.encode(dropped, player.registryAccess())); TradeBook.conserve(original, proposed);
        if (deal.frozenAt > 0) throw new IllegalArgumentException("trade.frozen");
        if (deal.active() && !ServerDatabase.settings().flag("trade.enabled")) throw new IllegalArgumentException("trade.disabled");
        var items = List.copyOf(offer); int capacity = ServerDatabase.settings().number("trade.maxPositions");
        boolean dropping = !dropped.isEmpty(), inventory = !ServerTrades.same(before, after) || dropping, audit = !deal.active() && inventory;
        ServerTradeStorage.Change change = mutation -> {
            if (mutation.deal().revision != revision) throw new IllegalArgumentException("trade.changed");
            if (!mutation.deal().items(who).equals(items)) mutation.edit(who, revision, items, capacity);
            if (audit) mutation.record(who, dropping ? "drop" : "collect", "", now);
            mutation.cursor(who, carried);
        };
        ItemEntity entity = null;
        if (!dropped.isEmpty()) {
            var captured = player.captureDrops(new ArrayList<>());
            try { entity = player.drop(dropped.copy(), false, false); } finally { player.captureDrops(captured); }
            if (entity == null) { menu.reload(); return; } entity.setThrower(player);
            if (!ItemStack.matches(entity.getItem(), dropped)) throw new IllegalArgumentException("trade.conservation");
        }
        transfer(player, id, before, after, inventory, change, entity, this::refresh);
    }
    private void transfer(ServerPlayer player, String id, List<ItemStack> before, List<ItemStack> after, boolean inventory,
                          ServerTradeStorage.Change change, ItemEntity drop, Runnable done) {
        if (!available()) throw new IllegalArgumentException("trade.busy");
        if (drop != null && !TradeDropPersistence.ready(player.serverLevel(), drop.chunkPosition())) {
            throw new IllegalArgumentException("trade.dropLoading");
        }
        try { if (inventory) TradeNativePlayerSave.baseline(player); } catch (Exception error) { fail(error); return; }
        busy = true; var level = player == null ? null : player.serverLevel();
        TradeJournal.Drop intent = drop == null ? null : new TradeJournal.Drop(drop.getStringUUID(), level.dimension().location().toString(), drop.chunkPosition().x, drop.chunkPosition().z);
        if (drop != null) pendingDrops.add(drop.getUUID());
        String actor = inventory ? player.getStringUUID() : "";
        storage.prepare(id, change, actor, intent).whenComplete((prepared, error) -> server.execute(() -> {
            if (!usable()) return;
            if (error != null) { busy = false; release(drop); error(player, error); return; }
            if (player != null && (!player(player) || player.serverLevel() != level || !ServerTrades.same(before, ServerTrades.inventory(player)))) { abort(prepared, drop); return; }
            // A chunk can unload while PREPARE is queued. Abort before touching either owner.
            if (drop != null && !TradeDropPersistence.ready(level, drop.chunkPosition())) {
                abort(prepared, drop);
                ServerTrades.error(player, new IllegalArgumentException("trade.dropLoading"));
                return;
            }
            String receipt = prepared.ticket().receipt(); if (drop != null) drop.getPersistentData().putString(TradeDropPersistence.MARKER, receipt);
            boolean receiptStarted = false, committed = false; long blocked = System.nanoTime();
            try {
                if (inventory) {
                    for (int i = 0; i < 36; i++) player.getInventory().setItem(i, after.get(i).copy());
                    if (drop != null) {
                        var expected = drop.getItem().copy();
                        boolean rejected = NeoForge.EVENT_BUS.post(new net.neoforged.neoforge.event.entity.item.ItemTossEvent(drop, player)).isCanceled()
                                || !ItemStack.matches(expected, drop.getItem()) || !ServerTrades.same(after, ServerTrades.inventory(player));
                        TradeDropPersistence.verify(level, drop, intent, receipt);
                        if (rejected || !level.addFreshEntity(drop)) {
                            for (int i = 0; i < 36; i++) player.getInventory().setItem(i, before.get(i).copy());
                            if (drop.isAddedToLevel()) throw new IllegalStateException("Rejected Trade drop was inserted by another handler");
                            abort(prepared, drop); return;
                        }
                        if (!ItemStack.matches(expected, drop.getItem()) || !ServerTrades.same(after, ServerTrades.inventory(player))) throw new IllegalStateException("A join handler changed the pending Trade drop or inventory");
                        TradeDropPersistence.persist(level, drop, intent, receipt);
                    }
                    receiptStarted = true; TradeNativePlayerSave.receipt(player, receipt);
                }
                if (drop != null) {
                    // Identical Q05 handoff boundary: no collector/game tick between entity save
                    // and durable COMMIT/HEAD. Normal reads queued behind PREPARE do no disk work.
                    var result = storage.commit(prepared).get(30, TimeUnit.SECONDS); committed = true;
                    completed(result); release(drop); busy = false; done.run();
                } else storage.commit(prepared).whenComplete((result, failure) -> server.execute(() -> {
                    if (!usable()) return; busy = false;
                    if (failure != null) error(player, failure); else { completed(result); done.run(); }
                }));
            } catch (Exception failure) {
                if (inventory && !receiptStarted) for (int i = 0; i < 36; i++) player.getInventory().setItem(i, before.get(i).copy());
                fail(failure);
            } finally { if (drop != null) PerformanceMetrics.record("trade.drop.block", System.nanoTime() - blocked, !committed); }
        }));
    }
    private void abort(ServerTradeStorage.Prepared prepared, ItemEntity drop) {
        storage.abort(prepared, true).whenComplete((result, error) -> server.execute(() -> {
            if (!usable()) return; busy = false;
            if (error != null) fail(error); else { completed(result); release(drop); refresh(); }
        }));
    }
    @Override public void closed(ServerPlayer player, String id) { closedCursors.put(player.getStringUUID(), id); }
    @Override public void refresh() {
        for (var player : server.getPlayerList().getPlayers()) if (player.containerMenu instanceof TradeMenu menu) menu.reload();
        prune();
    }
    private void prune() {
        var visible = new HashSet<String>(); for (var player : server.getPlayerList().getPlayers()) if (player.containerMenu instanceof TradeMenu menu) visible.add(menu.dealId);
        pins.keySet().retainAll(visible);
    }
    @Override public void tick() {
        if (!usable()) return; notices.offer(); if (!available()) return;
        if (!closedCursors.isEmpty()) { restoreCursor(); return; }
        if (!expiring.isEmpty()) {
            String id = expiring.removeFirst(); long now = System.currentTimeMillis();
            mutate(null, () -> storage.mutate(id, change -> change.expire(now)), result -> { completed(result); refresh(); }); return;
        }
        long now = System.currentTimeMillis();
        if (now >= nextMaintenance) {
            nextMaintenance = now + 30000;
            mutate(null, storage::maintain, result -> {
                lastMaintenance = result;
                if (result.more()) nextMaintenance = System.currentTimeMillis() + 1000;
                if (result.warning() && System.currentTimeMillis() >= nextDiskWarning) {
                    nextDiskWarning = System.currentTimeMillis() + 300000;
                    com.mojang.logging.LogUtils.getLogger().warn("Rivet Trade storage is low on free disk space: availableMiB={}, journalMiB={}, checkpointMiB={}; free space before writes must be suspended",
                            result.disk().usableBytes() / 1048576, result.disk().journalBytes() / 1048576, result.disk().checkpointBytes() / 1048576);
                }
            });
            return;
        }
        if (now < nextExpiry) return; nextExpiry = now + 30000;
        mutate(null, () -> storage.query(repository -> repository.expiring(now, 32)), result -> {
            for (var entry : result) expiring.addLast(entry.id()); if (result.size() == 32) nextExpiry = now + 1000;
        });
    }
    private void restoreCursor() {
        var entry = closedCursors.entrySet().iterator().next(); String who = entry.getKey(), id = entry.getValue();
        mutate(null, () -> storage.view(id), frame -> {
            var current = frame.book(); var item = current.cursors.get(who); var deal = current.deals.get(id);
            if (item == null || deal.active()) { closedCursors.remove(who); prune(); return; }
            var actor = server.getPlayerList().getPlayer(UUID.fromString(who));
            if (actor != null && actor.containerMenu instanceof TradeMenu) { closedCursors.remove(who); return; }
            boolean online = actor != null && player(actor); List<ItemStack> before = online ? ServerTrades.inventory(actor) : null;
            List<ItemStack> after = online ? new ArrayList<>() : null; TradeBook.Item remainder = item;
            if (online) {
                for (var stack : before) after.add(stack.copy()); var cursor = TradeItems.decode(item, actor.registryAccess());
                for (int pass = 0; pass < 2 && !cursor.isEmpty(); pass++) for (int i = 0; i < after.size() && !cursor.isEmpty(); i++) {
                    var slot = after.get(i);
                    if (pass == 0 && !slot.isEmpty() && ItemStack.isSameItemSameComponents(slot, cursor) || pass == 1 && slot.isEmpty()) {
                        int count = Math.min(cursor.getCount(), cursor.getMaxStackSize() - slot.getCount());
                        if (count > 0) { after.set(i, cursor.copyWithCount(slot.getCount() + count)); cursor.shrink(count); }
                    }
                }
                remainder = TradeItems.encode(cursor, actor.registryAccess());
            }
            var left = new ArrayList<>(deal.items(who)); left.add(item); if (before != null) for (var stack : before) left.add(TradeItems.encode(stack, actor.registryAccess()));
            var right = new ArrayList<>(deal.items(who)); if (remainder != null) right.add(remainder); if (after != null) for (var stack : after) right.add(TradeItems.encode(stack, actor.registryAccess()));
            TradeBook.conserve(left, right); var restored = remainder; long revision = deal.revision;
            ServerTradeStorage.Change change = mutation -> {
                if (mutation.deal().revision != revision) throw new IllegalArgumentException("trade.changed");
                mutation.cursor(who, restored); mutation.restoreCursor(who);
                if (!mutation.deal().items(who).isEmpty()) mutation.notice(who, "returned");
            };
            transfer(online ? actor : null, id, before, after, online && !ServerTrades.same(before, after), change, null,
                    () -> { closedCursors.remove(who); refresh(); });
        });
    }
    @Override public void adminList(ServerPlayer player, int page) {
        var request = navigation(player); String who = player.getStringUUID();
        query(player, storage.query(repository -> TradeRuntimeViews.page(repository, who, 0, page, true)), result -> {
            if (current(player, request) && staff(player, "rivet.trade.view")) send(request, TradeRuntimeViews.adminList(player, result, page));
        });
    }
    @Override public void adminDetail(ServerPlayer player, String id, int event, int page) {
        var request = navigation(player);
        query(player, storage.query(repository -> TradeRuntimeViews.detail(repository, id, event, page)), result -> {
            if (current(player, request) && staff(player, "rivet.trade.view")) send(request, TradeRuntimeViews.adminDetail(player, result));
        });
    }
    @Override public void adminChange(ServerPlayer player, String id, long revision, String operation, String reason) {
        String right = switch (operation) { case "freeze", "unfreeze" -> "rivet.trade.freeze"; case "cancel" -> "rivet.trade.cancel"; default -> throw new IllegalArgumentException("trade.action"); };
        if (!staff(player, right)) throw new IllegalArgumentException("trade.denied");
        if (!available()) throw new IllegalArgumentException("trade.busy");
        String actor = player.getGameProfile().getName() + " (" + player.getStringUUID() + ")"; long now = System.currentTimeMillis();
        var request = navigation(player); var previousMenu = player.containerMenu;
        busy = true;
        storage.reserve().whenComplete((reserved, failure) -> server.execute(() -> {
            if (!usable()) return;
            if (failure != null) { busy = false; error(player, failure); return; }
            // Authorization cut: the command reached the owner queue and the current game
            // session still has the right. A later revocation cannot revoke an accepted commit.
            if (!staff(player, right)) {
                storage.cancel(reserved).whenComplete((ignored, error) -> server.execute(() -> {
                    if (!usable()) return; busy = false;
                    if (error != null) fail(error); else if (player(player)) ServerTrades.error(player, new IllegalArgumentException("trade.denied"));
                }));
                return;
            }
            storage.mutate(reserved, id, change -> change.moderate(revision, actor, operation, reason, now)).whenComplete((result, error) -> server.execute(() -> {
                if (!usable()) return; busy = false;
                if (error != null) { error(player, error); return; }
                completed(result); refresh();
                if (current(player, request) && player.containerMenu == previousMenu && staff(player, right)) ServerTradeNavigation.continueWith(request, () -> adminDetail(player, id, -1, 0));
            }));
        }));
    }
    private void send(ServerTradeNavigation.Ticket request, TradeRuntimeViews.Message message) { ServerTradeNavigation.send(request, message.body(), message.icons()); }
}
