package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.harness.MixedAuthData;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

@EventBusSubscriber(modid="rivet", value=Dist.CLIENT)
public final class MixedAuthHarness {
    private static int phase;
    private static long deadline;
    private static boolean done;
    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        String address = System.getenv("RIVET_AUTH_MIXED_ADDRESS");
        if (address == null || done) return;
        var mc = Minecraft.getInstance(); var control = Path.of(System.getenv("RIVET_AUTH_MIXED_CONTROL"));
        try {
            if (phase == 0) {
                if (!(mc.screen instanceof TitleScreen)) return;
                deadline = System.currentTimeMillis() + 60000;
                ConnectScreen.startConnecting(mc.screen, mc, ServerAddress.parseString(address), new ServerData("Isolated mixed Auth", address, ServerData.Type.OTHER), false, null);
                phase = 1; return;
            }
            if (System.currentTimeMillis() > deadline) throw new AssertionError("Mixed authentication timeout phase=" + phase);
            if (phase == 1 && mc.screen instanceof AuthScreen) {
                Files.writeString(control.resolve("client-ready"), "ready"); phase = 2; return;
            }
            if (phase == 2 && Files.exists(control.resolve("api-running"))) {
                var login = new JsonObject(); login.addProperty("action", "login"); login.addProperty("password", MixedAuthData.PASSWORD); login.addProperty("remember", false);
                AuthClient.send(login); phase = 3; return;
            }
            if (phase == 3 && Files.exists(control.resolve("passed"))) {
                if (mc.player == null || !AuthClient.available() || !mc.player.getUUID().equals(MixedAuthData.id(MixedAuthData.NAME)))
                    throw new AssertionError("HTTP workload interfered with the actual game session");
                System.out.println("RIVET_AUTH_MIXED_OK realTls=true realHttp=true uuidPreserved=true");
                done = true; mc.stop();
            }
        } catch (Throwable failure) { System.out.println("RIVET_AUTH_MIXED_FAILED phase=" + phase); failure.printStackTrace(); done = true; mc.stop(); }
    }
}
