package dev.abros.rivet.server;

import com.mojang.brigadier.arguments.StringArgumentType;
import dev.abros.rivet.core.TradeBook;
import java.util.List;
import java.util.UUID;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Explicit isolated fixture only; excluded from distributed artifacts. */
@EventBusSubscriber(modid = "rivet")
public final class TradeCrashFixture {
    private static String fault = "";
    private static ServerPlayer opening;
    private static String openingId;
    private static int retryTicks;
    private static UUID faultPlayer;

    private static void openFixture(ServerPlayer player, String id) {
        opening = player;
        openingId = id;
        retryTicks = 0;
    }
    private static boolean enabled() { return "true".equals(System.getenv("RIVET_TRADE_CRASH_FIXTURE")); }

    @SubscribeEvent
    public static void joined(net.neoforged.neoforge.event.entity.EntityJoinLevelEvent event) {
        if (enabled() && event.getEntity() instanceof ItemEntity item && !event.getLevel().isClientSide) {
            item.setPickUpDelay(6000);
            if (fault.equals("join-uuid")) item.setUUID(UUID.randomUUID());
            if (fault.equals("join-marker")) item.getPersistentData().remove(TradeDropPersistence.MARKER);
            if (fault.equals("join-items")) item.setItem(item.getItem().copyWithCount(1));
        }
    }

    @SubscribeEvent
    public static void tossing(net.neoforged.neoforge.event.entity.item.ItemTossEvent event) {
        if (!enabled()) return;
        if (fault.equals("serialize")) {
            var source = event.getEntity();
            var broken = new ItemEntity(source.level(), source.getX(), source.getY(), source.getZ(), new ItemStack(Items.STONE)) {
                @Override public boolean save(net.minecraft.nbt.CompoundTag data) { return false; }
            };
            ((net.minecraft.server.level.ServerLevel) source.level()).addFreshEntity(broken);
        }
        if (fault.equals("uuid")) event.getEntity().setUUID(UUID.randomUUID());
        if (fault.equals("marker")) event.getEntity().getPersistentData().remove(TradeDropPersistence.MARKER);
        if (fault.equals("chunk")) event.getEntity().setPos(event.getEntity().getX() + 32, event.getEntity().getY(), event.getEntity().getZ());
    }

    @SubscribeEvent
    public static void tick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        if (!enabled()) return;
        if (faultPlayer != null && event.getServer().getPlayerList().getPlayer(faultPlayer) == null) {
            // Logout replaces player.dat during the disconnect tick. Do not kill
            // that independent save when testing an injected trade I/O failure.
            System.out.println("RIVET_TRADE_CRASH_DISCONNECT_COMPLETE");
            faultPlayer = null;
        }
        if (opening != null) {
            if (opening.containerMenu instanceof TradeMenu || event.getServer().getPlayerList().getPlayer(opening.getUUID()) != opening) opening = null;
            else if (retryTicks-- <= 0 && ServerTrades.require(opening).available()
                    && TradeDropPersistence.ready(opening.serverLevel(), opening.chunkPosition())) {
                // A concurrent maintenance job can reject an asynchronous view.
                // Only repeat the read, never the seed or a transfer.
                ServerTrades.open(opening, openingId);
                retryTicks = 40;
            }
        }
        var samples = dev.abros.rivet.core.PerformanceMetrics.snapshot();
        var blocked = samples.get("trade.drop.block");
        if (blocked == null || blocked.count() == lastMeasurement) return;
        lastMeasurement = blocked.count();
        samples.forEach((name, value) -> {
            if (name.startsWith("trade.")) System.out.println("RIVET_TRADE_CRASH_TIMING " + name + " count=" + value.count()
                    + " meanMs=" + value.meanMillis() + " maxMs=" + value.maxNanos() / 1_000_000.0 + " failed=" + value.failures());
        });
    }
    private static long lastMeasurement;

    @SubscribeEvent
    public static void started(net.neoforged.neoforge.event.server.ServerStartedEvent event) {
        if (!enabled()) return;
        {
            var server = event.getServer();
            TradeCandidateFixture.storage(TradeCandidateFixture.active()).query(repository -> repository.rejectedDrops())
                    .whenComplete((rejected, error) -> server.execute(() -> {
                        if (error != null) throw new IllegalStateException("RIVET_TRADE_CRASH_FAILED recovery tombstones", error);
                        System.out.println("RIVET_TRADE_CRASH_TOMBSTONES " + rejected.size());
                        if ("true".equals(System.getenv("RIVET_TRADE_CRASH_FAR"))) {
                            for (var drop : rejected.values()) if (server.overworld().hasChunk(drop.chunkX(), drop.chunkZ()))
                                throw new IllegalStateException("RIVET_TRADE_CRASH_FAILED recovery loaded a remote entity chunk");
                            System.out.println("RIVET_TRADE_CRASH_UNLOADED_RECOVERY " + rejected.size());
                        }
                    }));
        }
    }

    private static ItemStack expected() {
        var item = new ItemStack(Items.DIAMOND, 64);
        item.set(DataComponents.CUSTOM_NAME, Component.literal("Trade crash conservation fixture"));
        var data = new net.minecraft.nbt.CompoundTag();
        data.putString("fixture", "rivet-q05");
        data.putIntArray("payload", new int[]{17, 23, 42});
        item.set(DataComponents.CUSTOM_DATA, net.minecraft.world.item.component.CustomData.of(data));
        return item;
    }

    @SubscribeEvent
    public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if (!enabled()) return;
        event.getDispatcher().register(Commands.literal("tradeCrashProof").requires(source -> source.getEntity() == null)
                .then(Commands.argument("player", EntityArgument.player())
                .then(Commands.argument("nonce", StringArgumentType.word()).executes(context -> {
                    proof(EntityArgument.getPlayer(context, "player"), StringArgumentType.getString(context, "nonce"), () -> {});
                    return 1;
                }))));
        event.getDispatcher().register(Commands.literal("tradeCrash")
                .then(Commands.argument("operation", StringArgumentType.word()).executes(context -> {
                    var player = context.getSource().getPlayerOrException();
                    var service = ServerTrades.require(player);
                    String operation = StringArgumentType.getString(context, "operation");
                    operation(player, service, operation);
                    return 1;
                })));
    }

    private record Ownership(String deal, long sequence, long escrow, long cursor) {}

    /** Query exactly the isolated fixture deal, never hydrate or sum an archive. */
    private static Ownership ownership(dev.abros.rivet.core.trade.TradeRepository repository, String who, TradeBook.Item expected) throws Exception {
        var page = repository.administration(null, 2);
        if (page.rows().size() != 1 || page.next() != null) throw new IllegalStateException("RIVET_TRADE_CRASH_FAILED fixture must contain exactly one deal");
        String id = TradeCandidateFixture.latest(repository, deal -> deal.visible(who)).id();
        var view = repository.view(id); var deal = view.require(id, who); long escrow = 0, cursor = 0;
        for (var item : deal.left) escrow += count(item, expected);
        for (var item : deal.right) escrow += count(item, expected);
        for (var item : view.cursors.values()) cursor += count(item, expected);
        return new Ownership(id, repository.sequence(), escrow, cursor);
    }

    /** A live repository proof is emitted before any intentional game-thread blocking boundary. */
    static void proof(ServerPlayer player, String nonce, Runnable done) {
        if (!TradeCandidateFixture.enabled()) throw new IllegalStateException("Proof requires an isolated Trade fixture");
        if (!nonce.matches("[A-Za-z0-9_-]{1,80}")) throw new IllegalArgumentException("Invalid proof identity");
        String who = player.getStringUUID(); var expected = TradeItems.encode(expected(), player.registryAccess());
        var root = player.server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("rivet/trades");
        TradeCandidateFixture.onGame(player, TradeCandidateFixture.storage(ServerTrades.require(player)).query(repository -> {
            var owned = ownership(repository, who, expected); var pointer = bounded(root.resolve("CURRENT"));
            String target = dev.abros.rivet.core.Json.str(pointer, "target");
            if (!target.matches("v2-[0-9a-f-]{36}") || !UUID.fromString(target.substring(3)).toString().equals(target.substring(3)))
                throw new IllegalStateException("RIVET_TRADE_CRASH_FAILED invalid storage target");
            var directory = root.resolve(target); var head = bounded(directory.resolve("HEAD")); var prepared = bounded(directory.resolve("PREPARED"));
            if (head.get("sequence").getAsLong() != owned.sequence() || prepared.get("sequence").getAsLong() != 0)
                throw new IllegalStateException("RIVET_TRADE_CRASH_FAILED proof is not a stable acknowledged cut");
            var result = new com.google.gson.JsonObject(); result.addProperty("storage", "v2"); result.addProperty("nonce", nonce);
            result.addProperty("deal", owned.deal()); result.addProperty("sequence", owned.sequence()); result.addProperty("escrow", owned.escrow()); result.addProperty("cursor", owned.cursor());
            result.addProperty("target", target); result.addProperty("headHash", head.get("hash").getAsString());
            result.addProperty("headSha256", hash(directory.resolve("HEAD"))); result.addProperty("preparedSha256", hash(directory.resolve("PREPARED")));
            return result;
        }), result -> { System.out.println("RIVET_TRADE_CRASH_PROOF " + result); done.run(); });
    }
    private static com.google.gson.JsonObject bounded(java.nio.file.Path path) throws Exception {
        if (!java.nio.file.Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) || java.nio.file.Files.size(path) > 4096)
            throw new IllegalStateException("RIVET_TRADE_CRASH_FAILED invalid proof metadata");
        return dev.abros.rivet.core.Json.parse(java.nio.file.Files.readString(path), 4096);
    }
    private static String hash(java.nio.file.Path path) throws Exception {
        bounded(path);
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(path)));
    }
    private static void operation(ServerPlayer player, ServerTrades service, String operation) {
        var storage = TradeCandidateFixture.storage(service); String who = player.getStringUUID();
        if (operation.equals("seed")) {
            player.getInventory().clearContent();
            if ("true".equals(System.getenv("RIVET_TRADE_CRASH_FAR"))) {
                var distant = new net.minecraft.world.level.ChunkPos(256, 256);
                if (TradeDropPersistence.ready(player.serverLevel(), distant)
                        || player.serverLevel().getChunkSource().hasChunk(256, 256)) {
                    throw new IllegalStateException("Trade readiness probe must not load a distant chunk");
                }
                player.serverLevel().getChunk(256, 256); player.teleportTo(4096.5, 150, 4096.5);
                player.getAbilities().flying = true; player.onUpdateAbilities();
            }
            String name = player.getGameProfile().getName(); long now = System.currentTimeMillis();
            var item = TradeItems.encode(expected(), player.registryAccess());
            TradeCandidateFixture.onGame(player, storage.query(repository -> {
                if (!repository.administration(null, 1).rows().isEmpty()) throw new IllegalStateException("Crash fixture requires a new world");
                String id = repository.create(who, name, new UUID(0, 1).toString(), "CrashRecipient", now, 86400000, 1, ignored -> "");
                TradeCandidateFixture.change(repository, id, mutation -> mutation.edit(who, mutation.deal().revision, List.of(item), 100));
                return id;
            }), id -> {
                player.server.saveEverything(false, true, true);
                proof(player, "baseline", () -> {
                    openFixture(player, id); System.out.println("RIVET_TRADE_CRASH_BASELINE expected=64");
                });
            });
        } else if (operation.equals("open")) {
            fault = System.getenv().getOrDefault("RIVET_TRADE_CRASH_FAULT", "");
            if (!fault.isEmpty()) faultPlayer = player.getUUID();
            if (java.util.Set.of("write", "sync", "after-write", "after-sync", "autosave").contains(fault)) {
                try { TradeCrashStorage.install(player.serverLevel(), fault); } catch (Exception error) { throw new IllegalStateException(error); }
            }
            TradeCandidateFixture.onGame(player, storage.query(repository -> TradeCandidateFixture.latest(repository, deal -> deal.visible(who)).id()), id -> openFixture(player, id));
        } else if (operation.equals("verify")) {
            var expected = TradeItems.encode(expected(), player.registryAccess());
            TradeCandidateFixture.onGame(player, storage.query(repository -> ownership(repository, who, expected)), owned -> {
                long inventory = 0, world = 0;
                for (var stack : ServerTrades.inventory(player)) inventory += count(TradeItems.encode(stack, player.registryAccess()), expected);
                for (var item : player.serverLevel().getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(128)))
                    if (item.getItem().is(Items.DIAMOND)) world += count(TradeItems.encode(item.getItem(), player.registryAccess()), expected);
                long total = owned.escrow() + owned.cursor() + inventory + world;
                long expectedTotal = "player-save".equals(System.getenv("RIVET_TRADE_CRASH_PICKUP")) ? 128 : 64;
                System.out.println("RIVET_TRADE_CRASH_RECOVERY expected=" + expectedTotal + " actual=" + total + " escrow=" + owned.escrow()
                        + " cursor=" + owned.cursor() + " inventory=" + inventory + " world=" + world);
                if (total != expectedTotal) throw new IllegalStateException("RIVET_TRADE_CRASH_FAILED item conservation or components changed");
                System.out.println("RIVET_TRADE_CRASH_RECOVERY_OK");
            });
        } else throw new IllegalArgumentException("Unknown crash fixture command");
    }

    private static long count(TradeBook.Item item, TradeBook.Item expected) {
        if (item == null) return 0;
        if (!item.data().equals(expected.data())) throw new IllegalStateException("RIVET_TRADE_CRASH_FAILED item components differ");
        return item.count();
    }
}
