package dev.abros.rivet.server;

import com.mojang.brigadier.arguments.StringArgumentType;
import dev.abros.rivet.core.TradeBook;
import java.util.List;
import java.util.UUID;
import net.minecraft.commands.Commands;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** One immutable synthetic dataset, served through the real Trade storage and transport. */
@EventBusSubscriber(modid = "rivet")
public final class UiConsumerFixture {
    private static String review;
    private static boolean seeding;
    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if (!"true".equals(System.getenv("RIVET_UI_CONSUMER_SERVER"))) return;
        event.getDispatcher().register(Commands.literal("uiConsumer").then(Commands.argument("scene", StringArgumentType.word()).executes(context -> {
            var player = context.getSource().getPlayerOrException();
            if (!player.getGameProfile().getName().equals("RivetMapTest")) throw new IllegalStateException("Unexpected fixture identity");
            String scene = StringArgumentType.getString(context, "scene");
            if (review != null) {
                if (scene.equals("review")) ServerTrades.open(player, review);
                else if (scene.equals("cards") || scene.equals("seed")) ServerTrades.list(player, 1, 0);
                else throw new IllegalArgumentException("Unknown fixture scene");
                return 1;
            }
            if (!scene.equals("seed") || seeding) throw new IllegalStateException("Dataset not ready");
            seeding = true;
            player.getInventory().clearContent();
            String who = player.getStringUUID(), name = player.getGameProfile().getName(), other = UUID.nameUUIDFromBytes("ui-consumer-offline".getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            long anchor = Long.parseLong(System.getenv("RIVET_UI_CONSUMER_ANCHOR"));
            if (Math.abs(System.currentTimeMillis() - anchor) > 86400000L) throw new IllegalArgumentException("Fixture timestamp must belong to this run");
            var diamond = TradeItems.encode(new ItemStack(Items.DIAMOND), player.registryAccess());
            var emerald = TradeItems.encode(new ItemStack(Items.EMERALD), player.registryAccess());
            var storage = TradeCandidateFixture.storage(ServerTrades.require(player));
            TradeCandidateFixture.onGame(player, storage.query(repository -> {
                if (!repository.administration(null, 1).rows().isEmpty()) throw new IllegalStateException("Fixture requires an empty Trade store");
                String last = null;
                for (int i = 0; i < 14; i++) {
                    String id = repository.create(who, name, other, "OfflineMerchant", anchor, 7 * 86400000L, 1000, ignored -> "");
                    int amount = i == 13 ? 128 : i + 1; boolean publish = i % 2 == 1;
                    TradeCandidateFixture.change(repository, id, mutation -> {
                        mutation.edit(who, mutation.deal().revision, List.of(new TradeBook.Item(diamond.data(), amount)), 100);
                        mutation.action(who, mutation.deal().revision, "send", anchor);
                        mutation.edit(other, mutation.deal().revision, List.of(new TradeBook.Item(emerald.data(), 64)), 100);
                        if (publish) mutation.action(other, mutation.deal().revision, "publish", anchor);
                    });
                    last = id;
                }
                String selected = last;
                TradeCandidateFixture.change(repository, selected, mutation -> {
                    mutation.edit(other, mutation.deal().revision, List.of(new TradeBook.Item(emerald.data(), 3000)), 100);
                    mutation.action(other, mutation.deal().revision, "publish", anchor);
                });
                if (repository.administration(null, 100).rows().size() != 14) throw new IllegalStateException("Fixture dataset size changed");
                return selected;
            }), id -> {
                review = id; seeding = false;
                System.out.println("RIVET_UI_CONSUMER_DATA_READY deals=14 publishedDifference=64:3000");
                ServerTrades.list(player, 1, 0);
            });
            return 1;
        })));
    }
    private UiConsumerFixture() {}
}
