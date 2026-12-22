package dev.abros.rivet.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Real SkinWire ingress/worker/response regression for a busy server tick. */
@EventBusSubscriber(modid = "rivet", value = Dist.CLIENT)
public final class SkinStallHarness {
    private static int step;
    private static long deadline, next;
    private static boolean ownership;

    @SubscribeEvent public static void chat(net.neoforged.neoforge.client.event.ClientChatReceivedEvent event){
        if(System.getenv("RIVET_SKIN_STALL_ADDRESS")!=null&&event.getMessage().getString().equals("RIVET_SKIN_OWNERSHIP_OK"))ownership=true;
    }

    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        String address = System.getenv("RIVET_SKIN_STALL_ADDRESS");
        if (address == null || step == 99) return;
        var mc = Minecraft.getInstance();
        long now = System.currentTimeMillis();
        try {
            if (step == 0) {
                if (!(mc.screen instanceof TitleScreen)) return;
                deadline = now + 90000;
                ConnectScreen.startConnecting(mc.screen, mc, ServerAddress.parseString(address),
                        new ServerData("Skin stall fixture", address, ServerData.Type.OTHER), false, null);
                step = 1;
                return;
            }
            if (now > deadline) throw new IllegalStateException("Skin stall timeout step=" + step);
            if (mc.player == null || !SkinClient.available() || now < next) return;
            if (step == 1) {
                if (SkinClient.busy || !SkinClient.library.has("profile")) return;
                var begin=new com.google.gson.JsonObject();begin.addProperty("op","begin");begin.addProperty("request","ownership-fixture");begin.addProperty("name","Ownership fixture");begin.addProperty("slim",false);begin.addProperty("size",64);
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(new dev.abros.rivet.network.SkinWire.Request(begin.toString()));
                mc.getConnection().sendCommand("skinStallFixture ownership");
                step=5;
            } else if (step==5) {
                if(!ownership)return;
                mc.getConnection().sendCommand("skinStallFixture arm");
                next = now + 700;
                step = 2;
            } else if (step == 2) {
                SkinClient.command("list", "", false);
                if (!SkinClient.busy) throw new IllegalStateException("Real list request did not start");
                next = now + 700;
                step = 3;
            } else if (step == 3) {
                mc.getConnection().sendCommand("skinStallFixture stall");
                next = now + 3700;
                step = 4;
            } else if (step == 4) {
                if (SkinClient.busy) return;
                if (!SkinClient.status.isEmpty() || !SkinClient.library.has("profile")) {
                    throw new IllegalStateException("A slow tick turned a valid skin list into an error");
                }
                System.out.println("RIVET_SKIN_STALL_OK: pending upload ownership and library response survive stale logout and slow tick");
                step = 99;
                mc.stop();
            }
        } catch (Throwable failure) {
            System.out.println("RIVET_SKIN_STALL_FAILED step=" + step);
            failure.printStackTrace();
            step = 99;
            mc.stop();
        }
    }
}
