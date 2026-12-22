package dev.abros.rivet.client;

import com.google.gson.JsonParser;
import dev.abros.rivet.server.TradeMenu;
import dev.abros.rivet.network.TradeWire;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Actual queued list/create/native-open/admin requests, cancelled or superseded. */
final class TradeNavigationHarness {
    private static int step, round;
    private static String id;
    private static Screen unrelated;
    private static java.util.function.Consumer<TradeWire.State> receiver;
    private static TradeWire.State held;
    static boolean tick(Minecraft client) throws Exception {
        if (step == 0) { raw(client, "rivet trade RivetTradeB"); step++; }
        else if (step == 1 && client.player.containerMenu instanceof TradeMenu menu) {
            id = menu.dealId; client.player.closeContainer(); step++;
        } else if (step == 2) {
            client.setScreen(new MarkerScreen()); raw(client, "tradeFixture navHold"); step++;
        } else if (step == 3 && proof("ready")) {
            String command = switch (round) {
                case 0, 5 -> "rivet trades";
                case 1, 4 -> "rivet tradeopen " + id;
                case 2 -> "rivet trade RivetTradeB";
                default -> "rivet tradeadmin";
            };
            TradeClient.command(command); step++;
        } else if (step == 4) {
            if (round < 4) { unrelated = new MarkerScreen(); client.setScreen(unrelated); }
            else TradeClient.command(round == 4 ? "rivet trades 1 0" : "rivet tradeadmin");
            raw(client, "tradeFixture navRelease"); step++;
        } else if (step == 5 && proof("done")) {
            check(!(client.player.containerMenu instanceof TradeMenu), "cancelled native open did not arrive");
            if (round < 4) check(client.screen == unrelated, "late reply preserved unrelated screen " + round);
            else if (round == 4) { if (!(client.screen instanceof TradeListScreen)) return false; }
            else if (!(client.screen instanceof TradeAdminScreen)) return false;
            System.out.println("RIVET_TRADE_NAVIGATION_CLIENT_OK round=" + (round + 1));
            if (++round < 6) step = 2; else { raw(client, "rivet tradeopen " + id); step++; }
        } else if (step == 6 && client.player.containerMenu instanceof TradeMenu menu && client.screen instanceof TradeScreen) {
            check(menu.dealId.equals(id), "raw command still opens exact native trade");
            client.player.closeContainer(); step++;
        } else if (step == 7) {
            client.setScreen(new MarkerScreen());
            receiver = TradeWire.receive;
            TradeWire.receive = state -> {
                var body = JsonParser.parseString(state.json()).getAsJsonObject();
                if (body.get("kind").getAsString().equals("list")) held = state;
                else receiver.accept(state);
            };
            TradeClient.command("rivet trades"); step++;
        } else if (step == 8 && held != null) {
            // Hold a real decoded network response across the user's navigation.
            TradeWire.receive = receiver;
            long request = JsonParser.parseString(held.json()).getAsJsonObject().get("navigation").getAsLong();
            check(request > 0, "actual reply carries negotiated request identity");
            unrelated = new MarkerScreen(); client.setScreen(unrelated);
            receiver.accept(held); held = null;
            check(client.screen == unrelated, "already-received stale list cannot reopen the view");
            raw(client, "tradeFixture navInflight_" + request); step++;
        } else if (step == 9 && proof("inflightClosed")) {
            check(client.screen == unrelated, "in-flight native open preserved the unrelated screen");
            check(client.player.containerMenu == client.player.inventoryMenu, "stale native container was closed on both sides");
            System.out.println("RIVET_TRADE_NAVIGATION_INFLIGHT_OK");
            return true;
        }
        return false;
    }
    private static boolean proof(String phase) throws Exception {
        Path file = Path.of("../trade-navigation-proof.json"); if (!Files.isRegularFile(file)) return false;
        var data = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        return data.get("round").getAsInt() == (phase.equals("inflightClosed") ? round : round + 1) && data.get("phase").getAsString().equals(phase);
    }
    private static void raw(Minecraft client, String command) { client.getConnection().sendCommand(command); }
    private static void check(boolean pass, String reason) { if (!pass) throw new IllegalStateException(reason); }
    private static final class MarkerScreen extends Screen { MarkerScreen() { super(Component.literal("Navigation fixture")); } }
    private TradeNavigationHarness() {}
}
