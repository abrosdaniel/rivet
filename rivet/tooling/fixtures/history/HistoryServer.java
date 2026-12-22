package dev.abros.rivet.history;

import com.mojang.brigadier.arguments.StringArgumentType;
import dev.abros.rivet.core.auth.AuthFactorVault;
import dev.abros.rivet.core.PgDatabase;
import dev.abros.rivet.core.ServerSettings;
import dev.abros.rivet.core.auth.AuthStore;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLPaths;

/** Historical published-code fixture: public core APIs, real Auth UI, player NBT and world container. */
@EventBusSubscriber(modid = "rivet_history_fixture")
public final class HistoryServer {
    private static String phase() { return System.getenv("RIVET_HISTORY_PHASE"); }

    @SubscribeEvent public static void started(net.neoforged.neoforge.event.server.ServerStartedEvent event) {
        String phase = phase();
        if (phase == null) return;
        var directory = FMLPaths.GAMEDIR.get().resolve("rivet");
        CompletableFuture.runAsync(() -> {
            try (var database = new PgDatabase(ServerSettings.load(directory.getParent()).database())) {
                HistoryData.verifyArtifact();
                var vault = AuthFactorVault.open(directory);
                var auth = new AuthStore(database, 6, vault);
                if (phase.equals("seed")) {
                    check(auth.account(HistoryData.NAME) == null, "Seed database must be empty");
                    auth.register(HistoryData.NAME, HistoryData.ID.toString(),
                            HistoryData.PASSWORD.toCharArray(), System.currentTimeMillis());
                    database.transaction(() -> {
                        try (var query = database.connection().prepareStatement(
                                "INSERT INTO auth_factors(account,secret,last_step) VALUES(?,?,-1)")) {
                            query.setString(1, HistoryData.ID.toString());
                            query.setString(2, vault.seal(HistoryData.ID.toString(), "totp", HistoryData.TOTP));
                            query.executeUpdate();
                        }
                        return null;
                    });
                } else check(phase.equals("verify"), "Unknown backup phase");
                check(auth.account(HistoryData.NAME).uuid().equals(HistoryData.ID.toString()), "Auth UUID not restored");
                check(auth.secondFactor(HistoryData.NAME), "TOTP not enabled");
                event.getServer().execute(() -> HistoryTrade.verify(event.getServer()).whenComplete((ignored, failure) -> {
                    if (failure == null) System.out.println("RIVET_HISTORY_READY phase=" + phase);
                    else {
                        System.out.println("RIVET_HISTORY_SERVER_FAILED trade");
                        failure.printStackTrace();
                    }
                }));
            } catch (Throwable failure) {
                System.out.println("RIVET_HISTORY_SERVER_FAILED startup");
                failure.printStackTrace();
            }
        });
    }

    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if (phase() == null) return;
        event.getDispatcher().register(Commands.literal("historyFixture")
                .then(Commands.argument("phase", StringArgumentType.word()).executes(context -> {
                    try {
                        var player = context.getSource().getPlayerOrException();
                        check(player.getUUID().equals(HistoryData.ID), "Fixture actor UUID required");
                        String phase = StringArgumentType.getString(context, "phase");
                        check(phase.equals(phase()), "Wrong fixture phase");
                        if (phase.equals("seed")) seed(player);
                        verify(player);
                        player.server.getPlayerList().saveAll();
                        player.server.saveEverything(false, true, true);
                        System.out.println("RIVET_HISTORY_WORLD_OK phase=" + phase + " uuid=true inventory=true components=true container=true");
                        player.sendSystemMessage(Component.literal("RIVET_HISTORY_WORLD_OK"));
                    } catch (Throwable failure) {
                        System.out.println("RIVET_HISTORY_SERVER_FAILED world");
                        failure.printStackTrace();
                    }
                    return 1;
                })));
    }

    private static ItemStack box() {
        var box = new ItemStack(Items.SHULKER_BOX);
        box.set(DataComponents.CUSTOM_NAME, Component.literal("Backup preservation"));
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(new ItemStack(Items.DIAMOND, 37))));
        return box;
    }

    private static ItemStack tool() {
        var tool = new ItemStack(Items.DIAMOND_PICKAXE);
        tool.setDamageValue(37);
        tool.set(DataComponents.CUSTOM_NAME, Component.literal("Restored tool"));
        return tool;
    }

    private static void seed(ServerPlayer player) {
        player.getInventory().clearContent();
        player.getInventory().setItem(0, box());
        player.getInventory().setItem(1, tool());
        player.getInventory().setItem(13, new ItemStack(Items.EMERALD, 29));
        var position = player.blockPosition().offset(3, 0, 0);
        player.serverLevel().setBlockAndUpdate(position, Blocks.BARREL.defaultBlockState());
        var barrel = (BarrelBlockEntity) player.serverLevel().getBlockEntity(position);
        check(barrel != null, "Fixture barrel creation failed");
        barrel.setItem(0, new ItemStack(Items.DIAMOND, 31));
        barrel.setChanged();
        var saved = player.getPersistentData();
        // Synthetic baseline provenance is explicit; this is migration preservation, not a transfer/crash rehearsal.
        saved.putString("rivetTradeReceipt", HistoryTrade.RECEIPT);
        saved.putInt("rivetBackupX", position.getX());
        saved.putInt("rivetBackupY", position.getY());
        saved.putInt("rivetBackupZ", position.getZ());
        saved.putBoolean("rivetBackupPrepared", true);
        player.getInventory().setChanged();
        player.inventoryMenu.broadcastChanges();
    }

    private static void verify(ServerPlayer player) {
        check(ItemStack.matches(player.getInventory().getItem(0), box()), "Nested inventory components differ");
        check(ItemStack.matches(player.getInventory().getItem(1), tool()), "Tool components differ");
        check(ItemStack.matches(player.getInventory().getItem(13), new ItemStack(Items.EMERALD, 29)), "Inventory count differs");
        var saved = player.getPersistentData();
        check(saved.getString("rivetTradeReceipt").equals(HistoryTrade.RECEIPT), "Persisted legacy Trade receipt differs");
        check(saved.getBoolean("rivetBackupPrepared"), "Player persistent state missing");
        var position = new BlockPos(saved.getInt("rivetBackupX"), saved.getInt("rivetBackupY"), saved.getInt("rivetBackupZ"));
        player.serverLevel().getChunkAt(position);
        check(player.serverLevel().getBlockEntity(position) instanceof BarrelBlockEntity, "Restored world container missing");
        var barrel = (BarrelBlockEntity) player.serverLevel().getBlockEntity(position);
        check(ItemStack.matches(barrel.getItem(0), new ItemStack(Items.DIAMOND, 31)), "Restored world container items differ");
    }

    private static void check(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
}
