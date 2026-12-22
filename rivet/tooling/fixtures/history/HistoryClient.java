package dev.abros.rivet.history;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.world.item.Items;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Same isolated client/address before and after restore: pins and UI authentication are real. */
@EventBusSubscriber(modid = "rivet_history_fixture", value = Dist.CLIENT)
public final class HistoryClient {
    private static int step;
    private static long deadline;
    private static boolean submitted, world;

    @SubscribeEvent public static void chat(net.neoforged.neoforge.client.event.ClientChatReceivedEvent event) {
        if (System.getenv("RIVET_HISTORY_ADDRESS") != null
                && event.getMessage().getString().equals("RIVET_HISTORY_WORLD_OK")) world = true;
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        String address = System.getenv("RIVET_HISTORY_ADDRESS");
        if (address == null || step == 99) return;
        var mc = Minecraft.getInstance();
        try {
            long now = System.currentTimeMillis();
            if (step == 0) {
                if (!(mc.screen instanceof TitleScreen)) return;
                HistoryData.verifyArtifact();
                deadline = now + 120000;
                ConnectScreen.startConnecting(mc.screen, mc, ServerAddress.parseString(address),
                        new ServerData("Backup restore fixture", address, ServerData.Type.OTHER), false, null);
                step = 1;
                return;
            }
            if (now > deadline) throw new IllegalStateException("Backup login timeout step=" + step);
            if (mc.screen != null && mc.screen.getClass().getSimpleName().equals("AuthScreen") && !submitted) {
                var auth = mc.screen;
                var factor = (EditBox) field(auth, "factor");
                if (factor == null) throw new IllegalStateException("Restored account has no TOTP challenge");
                ((EditBox) field(auth, "password")).setValue(HistoryData.PASSWORD);
                factor.setValue(HistoryData.code(now));
                var remember = auth.getClass().getDeclaredField("remember");
                remember.setAccessible(true);
                remember.setBoolean(auth, false);
                ((Button) field(auth, "submit")).onPress();
                submitted = true;
                return;
            }
            if (mc.player == null || mc.getConnection() == null) return;
            if (!submitted) throw new IllegalStateException("Fixture bypassed password/TOTP UI");
            if (!mc.player.getUUID().equals(HistoryData.ID)) throw new IllegalStateException("Restored client UUID differs");
            if (step == 1) {
                mc.getConnection().sendCommand("historyFixture " + System.getenv("RIVET_HISTORY_PHASE"));
                step = 2;
            } else if (world) {
                var inventory = mc.player.getInventory();
                if (!inventory.getItem(0).is(Items.SHULKER_BOX) || inventory.getItem(13).getCount() != 29
                        || !inventory.getItem(1).is(Items.DIAMOND_PICKAXE) || inventory.getItem(1).getDamageValue() != 37) return;
                System.out.println("RIVET_HISTORY_CLIENT_OK: real Auth UI/TOTP, UUID, native inventory and world container");
                step = 99;
                mc.stop();
            }
        } catch (Throwable failure) {
            System.out.println("RIVET_HISTORY_CLIENT_FAILED step=" + step);
            failure.printStackTrace();
            step = 99;
            mc.stop();
        }
    }
}
