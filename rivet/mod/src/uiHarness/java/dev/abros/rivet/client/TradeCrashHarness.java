package dev.abros.rivet.client;

import dev.abros.rivet.server.TradeMenu;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.world.inventory.ClickType;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Native container clicks; the supervising process kills the server after acknowledgment. */
@EventBusSubscriber(modid = "rivet", value = Dist.CLIENT)
public final class TradeCrashHarness {
    private static int step = -1;
    private static long deadline, next;
    private static boolean done;

    @SubscribeEvent
    public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        String address = System.getenv("RIVET_TRADE_CRASH_ADDRESS");
        String operation = System.getenv("RIVET_TRADE_CRASH_OPERATION");
        if (address == null || operation == null || done) return;
        var minecraft = Minecraft.getInstance();
        long now = System.currentTimeMillis();
        try {
            if (step < 0) {
                if (!(minecraft.screen instanceof TitleScreen)) return;
                deadline = now + 120000;
                ConnectScreen.startConnecting(minecraft.screen, minecraft, ServerAddress.parseString(address),
                        new ServerData("Trade crash fixture", address, ServerData.Type.OTHER), false, null);
                step = 0;
                return;
            }
            if (now > deadline) throw new IllegalStateException("Crash fixture timeout at " + operation + ":" + step);
            if (minecraft.player == null || !ServerMenuClient.available() || now < next) return;
            next = now + 500;
            if (step == 0) {
                step = 1;
                if (operation.equals("verify")) {
                    next = now + 3000;
                    return;
                }
                minecraft.getConnection().sendCommand("tradeCrash " + (operation.equals("seed") ? "seed" : "open"));
            } else if (operation.equals("verify")) {
                if (step == 1) {
                    minecraft.getConnection().sendCommand("tradeCrash verify");
                    step = 2;
                    next = now + 1000;
                    return;
                }
                System.out.println("RIVET_TRADE_CRASH_CLIENT_VERIFIED");
                done = true;
                minecraft.stop();
            } else if (minecraft.player.containerMenu instanceof TradeMenu menu) {
                if (operation.equals("seed")) {
                    if (menu.getSlot(0).getItem().getCount() != 64) return;
                    System.out.println("RIVET_TRADE_CRASH_CLIENT_SEEDED");
                    done = true;
                    minecraft.stop();
                } else if (operation.equals("hold")) {
                    if (menu.getSlot(0).getItem().getCount() != 64) return;
                    System.out.println("RIVET_TRADE_CRASH_ACK hold");
                    done = true;
                } else if (step == 1) {
                    if (menu.getSlot(0).getItem().getCount() != 64) throw new IllegalStateException("Missing fixture escrow");
                    minecraft.gameMode.handleInventoryMouseClick(menu.containerId, 0, operation.equals("drop") ? 1 : 0,
                            operation.equals("drop") ? ClickType.THROW : ClickType.PICKUP, minecraft.player);
                    step = 2;
                } else if (step == 2 && operation.equals("drag")) {
                    if (menu.getCarried().getCount() != 64) return;
                    minecraft.gameMode.handleInventoryMouseClick(menu.containerId, -999, 0, ClickType.PICKUP, minecraft.player);
                    step = 3;
                } else {
                    boolean cursor = operation.equals("cursor");
                    if (!menu.getSlot(0).getItem().isEmpty() || (cursor ? menu.getCarried().getCount() != 64 : !menu.getCarried().isEmpty())) return;
                    System.out.println("RIVET_TRADE_CRASH_ACK " + operation);
                    done = true; // Keep the connection alive until the external SIGKILL.
                }
            }
        } catch (Throwable failure) {
            System.out.println("RIVET_TRADE_CRASH_FAILED " + operation + ":" + step);
            failure.printStackTrace();
            done = true;
            minecraft.stop();
        }
    }
}
