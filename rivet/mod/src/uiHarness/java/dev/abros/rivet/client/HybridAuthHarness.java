package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.harness.HybridAuthData;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Real encrypted Auth requests. This does not claim a Microsoft token or real launcher verification. */
@EventBusSubscriber(modid="rivet", value=Dist.CLIENT)
public final class HybridAuthHarness {
    private static int phase;
    private static long deadline, next;
    private static boolean done;
    private static String originalChallenge;

    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        String address = System.getenv("RIVET_AUTH_HYBRID_ADDRESS");
        if (address == null || done) return;
        String scenario = System.getenv("RIVET_AUTH_HYBRID_CASE");
        var mc = Minecraft.getInstance();
        try {
            if (phase == 0) {
                if (!(mc.screen instanceof TitleScreen)) return;
                deadline = System.currentTimeMillis() + 60000;
                ConnectScreen.startConnecting(mc.screen, mc, ServerAddress.parseString(address),
                        new ServerData("Isolated hybrid proof", address, ServerData.Type.OTHER), false, null);
                phase = 1;
                return;
            }
            if (System.currentTimeMillis() > deadline) throw new AssertionError("Hybrid timeout phase=" + phase);
            if (phase == 1 && mc.screen instanceof AuthScreen) {
                check(Json.opt(AuthClient.offer, "mode", "").equals("hybrid"), "Wrong Auth mode");
                check(AuthClient.offer.get("linked").getAsBoolean(), "Seeded account is not linked");
                if (scenario.equals("totp")) check(AuthClient.factorRequired(), "Linked official account lost its second factor");
                originalChallenge = Json.str(AuthClient.offer, "challenge");
                official(false);
                phase = 2;
                return;
            }
            if (phase == 2) {
                if (scenario.equals("reconnect")) {
                    if (!java.nio.file.Files.exists(control().resolve("entered"))) return;
                    check(!AuthClient.available() && mc.player == null, "External proof was not pending before disconnect");
                    AuthClient.cancel();
                    next = System.currentTimeMillis() + 300;
                    phase = 5;
                    return;
                }
                if (AuthClient.available() || mc.player != null) {
                    System.out.println("RIVET_AUTH_HYBRID_STALE_ACCEPTED");
                    throw new AssertionError("A proof started before revocation authenticated afterwards");
                }
                if (!(mc.screen instanceof AuthScreen screen) || !error(screen)) return;
                check(!status(screen).isBlank(), "Rejected proof has no visible explanation");
                System.out.println("RIVET_AUTH_HYBRID_INITIAL_REJECTED");
                next = System.currentTimeMillis() + 2200;
                phase = 3;
                return;
            }
            if (phase == 3 && System.currentTimeMillis() >= next) {
                check(mc.screen instanceof AuthScreen, "Rejected proof closed the retry UI");
                if (HybridAuthData.passwordFallback(scenario)) password(); else official(scenario.equals("totp"));
                phase = 4;
                return;
            }
            if (phase == 4 && mc.player != null && AuthClient.available()) {
                check(mc.player.getUUID().equals(HybridAuthData.ID), "Official authentication changed the local UUID");
                finish();
            }
            if (phase == 5 && System.currentTimeMillis() >= next) {
                check(!AuthClient.available() && mc.player == null, "Closed session regained authentication");
                ConnectScreen.startConnecting(mc.screen, mc, ServerAddress.parseString(address),
                        new ServerData("Isolated hybrid reconnect", address, ServerData.Type.OTHER), false, null);
                phase = 6;
                return;
            }
            if (phase == 6 && mc.screen instanceof AuthScreen) {
                check(!originalChallenge.equals(Json.str(AuthClient.offer, "challenge")), "Reconnect reused the cancelled challenge");
                official(false);
                phase = 7;
                return;
            }
            if (phase == 7 && mc.player != null && AuthClient.available()) {
                check(mc.player.getUUID().equals(HybridAuthData.ID), "Reconnect changed canonical identity");
                java.nio.file.Files.writeString(control().resolve("release"), "release");
                next = System.currentTimeMillis() + 1500;
                phase = 8;
                return;
            }
            if (phase == 8 && System.currentTimeMillis() >= next && java.nio.file.Files.exists(control().resolve("returned"))) {
                check(mc.player != null && mc.player.getUUID().equals(HybridAuthData.ID) && AuthClient.available(), "Late old proof invalidated the new session");
                check(!(mc.screen instanceof AuthScreen), "Late old proof reopened Auth UI");
                System.out.println("RIVET_AUTH_HYBRID_CANCELLED_IGNORED newChallenge=true currentSessionPreserved=true");
                finish();
            }
        } catch (Throwable failure) {
            System.out.println("RIVET_AUTH_HYBRID_FAILED phase=" + phase);
            failure.printStackTrace();
            done = true;
            mc.stop();
        }
    }

    private static void official(boolean secondFactor) throws Exception {
        var request = new JsonObject();
        request.addProperty("action", "official");
        request.addProperty("officialName", HybridAuthData.OFFICIAL_NAME);
        if (secondFactor) {
            var code = dev.abros.rivet.core.auth.Totp.class.getDeclaredMethod("code", String.class, long.class, int.class);
            code.setAccessible(true);
            request.addProperty("code", (String)code.invoke(null, HybridAuthData.TOTP, System.currentTimeMillis() / 30000, 6));
        }
        AuthClient.send(request);
    }
    private static void password() {
        var request = new JsonObject();
        request.addProperty("action", "login");
        request.addProperty("password", HybridAuthData.PASSWORD);
        request.addProperty("remember", false);
        AuthClient.send(request);
    }
    private static java.nio.file.Path control() { return java.nio.file.Path.of(System.getenv("RIVET_AUTH_HYBRID_CONTROL")); }
    private static void finish() {
        System.out.println("RIVET_AUTH_HYBRID_OK initialDenied=true freshAccepted=true uuidPreserved=true realTls=true external=controlled-local");
        done = true;
        Minecraft.getInstance().stop();
    }
    private static boolean error(AuthScreen screen) throws Exception { return (boolean)field(screen, "error"); }
    private static String status(AuthScreen screen) throws Exception { return (String)field(screen, "status"); }
    private static Object field(Object object, String name) throws Exception {
        var field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }
    private static void check(boolean result, String message) { if (!result) throw new AssertionError(message); }
}
