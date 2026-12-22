package dev.abros.rivet.server;

import com.mojang.brigadier.arguments.StringArgumentType;
import java.util.concurrent.CountDownLatch;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Compares the post-handoff lifecycle with an ordinary native drop, without pretending it is atomic. */
@EventBusSubscriber(modid = "rivet")
public final class TradePickupFixture {
    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if (!"true".equals(System.getenv("RIVET_TRADE_CRASH_FIXTURE"))) return;
        event.getDispatcher().register(Commands.literal("tradePickup").requires(source -> source.getEntity() == null)
                .then(Commands.argument("player", EntityArgument.player())
                .then(Commands.argument("boundary", StringArgumentType.word()).executes(context -> {
                    var player = EntityArgument.getPlayer(context, "player");
                    String boundary = StringArgumentType.getString(context, "boundary");
                    player.closeContainer();
                    if ("true".equals(System.getenv("RIVET_TRADE_CRASH_VANILLA"))) {
                        var service = ServerTrades.require(player);
                        {
                            String who = player.getStringUUID();
                            TradeCandidateFixture.onGame(player, TradeCandidateFixture.storage(service).query(repository -> {
                                String id = TradeCandidateFixture.latest(repository, deal -> deal.visible(who)).id();
                                var deal = repository.deal(id); var item = deal.left.getFirst();
                                if (deal.left.size() != 1 || !deal.right.isEmpty()) throw new IllegalStateException("Unexpected vanilla control escrow");
                                TradeCandidateFixture.change(repository, id, mutation -> mutation.edit(who, deal.revision, java.util.List.of(), 100));
                                return item;
                            }), item -> {
                                var drop = player.drop(TradeItems.decode(item, player.registryAccess()), false, false);
                                if (drop == null) throw new IllegalStateException("Missing native control drop");
                                player.server.saveEverything(false, true, true);
                                provenCheckpoint(player, boundary);
                            });
                            return 1;
                        }
                    } else provenCheckpoint(player, boundary);
                    return 1;
                }))));
    }

    private static void provenCheckpoint(ServerPlayer player, String boundary) {
        TradeCrashFixture.proof(player, "pickup-" + boundary, () -> checkpoint(player, boundary));
    }

    private static void checkpoint(ServerPlayer player, String boundary) {
        var items = player.serverLevel().getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(128))
                .stream().filter(item -> item.getItem().is(Items.DIAMOND)).toList();
        if (items.size() != 1 || items.getFirst().getItem().getCount() != 64) throw new IllegalStateException("Unexpected pickup baseline");
        var item = items.getFirst();
        if (ServerTrades.pendingDrop(item)) throw new IllegalStateException("World handoff is still pending");
        if (!boundary.equals("before")) {
            item.setNoPickUpDelay();
            item.playerTouch(player);
            int inventory = ServerTrades.inventory(player).stream().filter(stack -> stack.is(Items.DIAMOND)).mapToInt(stack -> stack.getCount()).sum();
            if (!item.isRemoved() || inventory != 64) throw new IllegalStateException("Native pickup did not finish");
            if (boundary.equals("player-save")) {
                ((dev.abros.rivet.mixin.TradePlayerSaveInvoker) player.server.getPlayerList()).rivet$saveTradePlayer(player);
            }
        }
        System.out.println("RIVET_TRADE_PICKUP_CHECKPOINT " + boundary);
        try { new CountDownLatch(1).await(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
    }
}
