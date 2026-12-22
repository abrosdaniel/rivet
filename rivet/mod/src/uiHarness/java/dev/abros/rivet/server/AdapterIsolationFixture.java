package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.api.RivetApi;
import dev.abros.rivet.compat.IndexorBindings;
import dev.abros.rivet.compat.IndexorBridge;
import dev.abros.rivet.server.compat.CompatibilityRegistry;
import java.util.Set;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Actual loader and optional-mixin rejection; no external credentials or player data. */
@EventBusSubscriber(modid = "rivet")
public final class AdapterIsolationFixture {
    private static final String CASE = System.getenv("RIVET_ADAPTER_ISOLATION_CASE");
    private static int ticks;
    private static boolean done;

    @SubscribeEvent public static void tick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        if (CASE == null || done || ++ticks < 40) return;
        try {
            boolean present = !CASE.equals("absent"), supported = CASE.equals("supported");
            if (!Set.of("absent", "supported", "unsupported").contains(CASE)) throw new IllegalArgumentException("Unknown fixture case");
            var rows = CompatibilityRegistry.diagnostics();
            JsonObject indexor = null, luckperms = null;
            for (var row : rows) {
                var value = row.getAsJsonObject();
                if (value.get("id").getAsString().equals("indexor")) indexor = value;
                if (value.get("id").getAsString().equals("luckperms")) luckperms = value;
            }
            check(indexor != null && luckperms != null, "Adapter diagnostics missing");
            if (!luckperms.get("available").getAsBoolean() && ticks < 200) return;
            check(luckperms.get("available").getAsBoolean(), "An unrelated supported adapter is unavailable");
            check(indexor.get("detected").getAsBoolean() == present, "Incorrect detection state");
            check(indexor.get("available").getAsBoolean() == supported, "Unsupported implementation enabled");
            check(indexor.get("runtimeState").getAsString().equals(supported ? "READY" : present ? "INCOMPATIBLE" : "ABSENT"), "Incorrect adapter runtime state");
            check(indexor.get("apiState").getAsString().equals(supported ? "SUPPORTED" : present ? "UNSUPPORTED" : "NOT_CHECKED"), "Incorrect API support state");
            check(indexor.get("verification").getAsString().equals("NOT_RUN"), "A probe claims a regression certificate");
            if (present) {
                for (String type : new String[]{"ledger.events.LedgerEventHandler", "ledger.core.LedgerManager", "ledger.storage.SQLiteStorage", "ledger.storage.JsonStorage", "ledger.commands.InspectCommand"})
                    check(IndexorBridge.class.isAssignableFrom(Class.forName(type)) == supported, "Partial optional mixin application: " + type);
                check(event.getServer().getCommands().getDispatcher().getRoot().getChild("ledger") != null, "Upstream commands were removed");
            }
            for (int n = 0; n < 20; n++) check(IndexorBindings.CAPABILITY.available() == supported, "Repeated support check changed result");
            for (var row : CompatibilityRegistry.diagnostics())
                if (row.getAsJsonObject().get("id").getAsString().equals("indexor")) indexor = row.getAsJsonObject();
            check(indexor.get("totalFailures").getAsInt() == (present && !supported ? 1 : 0), "Unsupported probe repeatedly consumed failures");
            check(indexor.get("available").getAsBoolean() == supported, "Repeated probes changed adapter availability");
            var api = RivetApi.connect("rivet").orElseThrow();
            check(api.serverStatus().status().maximumPlayers() > 0 && ServerMap.worldId() != null, "Base API or Map failed to start");
            check(Set.of("READY", "BUSY").contains(ServerTrades.diagnostics(event.getServer()).get("state").getAsString()), "Trade failed to start");
            done = true;
            System.out.println("RIVET_ADAPTER_ISOLATION_OK case=" + CASE + " optionalMixins=" + supported + " luckperms=true baseApi=true map=true trade=true");
        } catch (Throwable failure) {
            done = true; System.out.println("RIVET_ADAPTER_ISOLATION_FAILED case=" + CASE); failure.printStackTrace();
        }
    }
    private static void check(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }
    private AdapterIsolationFixture() {}
}
