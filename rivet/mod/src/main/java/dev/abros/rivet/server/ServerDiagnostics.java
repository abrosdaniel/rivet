package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.Rivet;
import dev.abros.rivet.core.*;
import dev.abros.rivet.core.auth.AuthPasswordBudget;
import dev.abros.rivet.server.compat.CompatibilityRegistry;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.loading.FMLPaths;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

/** Explicit local export. Captured runtime owners survive neither logout nor server restart. */
final class ServerDiagnostics {
    private static final AtomicReference<ServerWorkQueues> exporting = new AtomicReference<>();

    record Probe(boolean healthy, long millis) {
        String messageKey() { return healthy ? "rivet.core.available_e9ce37f1" : "rivet.core.unavailable_b0beb52f"; }
    }

    /** Worker-only. Never resolve a different runtime's database from a queued request. */
    static Probe probe(PgDatabase database) {
        long started = System.nanoTime();
        boolean healthy;
        try {
            database.transaction(() -> {
                try (var query = database.connection().createStatement()) { query.execute("SELECT 1"); }
                return null;
            });
            healthy = true;
        } catch (Exception unavailable) { healthy = false; }
        return new Probe(healthy, (System.nanoTime() - started) / 1_000_000);
    }

    static void request(ServerPlayer player, FailureTracker failures) {
        var source = player.createCommandSourceStack();
        var workers = ServerDataRuntime.workers();
        var database = ServerDatabase.get();
        var snapshot = ServerFeatures.clientDiagnostics(player.server);
        snapshot.addProperty("version", Rivet.VERSION);
        snapshot.add("recentErrors", failures.snapshot());
        snapshot.addProperty("luckPerms", ServerIntegration.luckPermsEnabled());
        snapshot.addProperty("plasmoVoice", net.neoforged.fml.ModList.get().isLoaded("plasmovoice"));
        snapshot.addProperty("simpleVoiceChat", net.neoforged.fml.ModList.get().isLoaded("voicechat"));
        workers.execute(ServerWorkQueues.Lane.READ, () -> {
            var result = probe(database);
            LocalizedText.key(result.messageKey()).put(snapshot, "database");
            if (result.healthy()) snapshot.addProperty("databaseMillis", result.millis());
            player.server.execute(Messages.capture(() -> {
                if (current(source, workers)) ServerFeatures.send(player, snapshot);
            }));
        });
    }

    static int status(CommandSourceStack source) {
        try (var locale = Messages.locale(source.getEntity() instanceof ServerPlayer player
                ? player.clientInformation().language() : "ru_ru")) {
            if (!ServerCommands.allowed(source, "rivet.diagnostics")) return 0;
            var workers = ServerDataRuntime.workers();
            var database = ServerDatabase.get();
            String base = "Rivet " + Rivet.VERSION + "\nAuth: "
                    + Messages.text(AuthServer.enabled() ? "rivet.ui.enabled_bbbf3850" : "rivet.ui.disabled_0b48cc87")
                    + "\nLuckPerms: " + Messages.text(ServerIntegration.luckPermsEnabled()
                        ? "rivet.core.integration_enabled_a01d0fab" : "rivet.core.integration_disabled_43d5f24c")
                    + "\nPlasmo Voice: " + installed("plasmovoice")
                    + "\nSimple Voice Chat: " + installed("voicechat")
                    + Messages.text("rivet.core.players_59cfba06") + source.getServer().getPlayerCount()
                    + Messages.text("rivet.core.pack_c7ff3d0c") + ServerIntegration.requiredHash();
            workers.execute(ServerWorkQueues.Lane.READ, () -> {
                String text = base + Messages.text("rivet.core.database_e7691b20") + Messages.text(probe(database).messageKey());
                source.getServer().execute(Messages.capture(() -> {
                    if (current(source, workers)) ServerCommands.reply(source, text);
                }));
            });
            return 1;
        } catch (Exception failure) { ServerCommands.error(source, failure); return 0; }
    }

    private static String installed(String id) {
        return Messages.text(net.neoforged.fml.ModList.get().isLoaded(id)
                ? "rivet.ui.installed_62843b26" : "rivet.ui.not_installed_32ab765c");
    }

    static int export(CommandSourceStack source, FailureTracker failures) {
        try (var locale = Messages.locale(source.getEntity() instanceof ServerPlayer player
                ? player.clientInformation().language() : "ru_ru")) {
            if (!ServerCommands.allowed(source, "rivet.diagnostics")) return 0;
            var workers = ServerDataRuntime.workers();
            var previous = exporting.get();
            // shutdownNow can remove an export before its finally block ever starts.
            // Only a terminated old owner may relinquish that unstarted request.
            if (previous != null && !previous.terminated() || !exporting.compareAndSet(previous, workers)) {
                ServerCommands.reply(source, Messages.text("rivet.core.diagnostics.export_busy")); return 0;
            }
            try {
                var database = ServerDatabase.get();
                var settings = ServerDatabase.settings();
                var directory = FMLPaths.GAMEDIR.get();
                var captured = new JsonObject();
                captured.add("trade", ServerTrades.diagnostics(source.getServer()));
                var delivery = ServerChangeDelivery.diagnostics();
                captured.add("adapters", CompatibilityRegistry.diagnostics());
                var modules = new JsonObject();
                modules.addProperty("builder", settings.flag("pack.enabled"));
                modules.addProperty("auth", AuthServer.enabled());
                for (String id : java.util.List.of("map", "chat", "trade")) modules.addProperty(id, settings.flag(id + ".enabled"));
                modules.addProperty("skin", settings.flag("skins.enabled"));
                for (String id : java.util.List.of("groups", "reports", "server")) modules.addProperty(id, settings.modules().enabled(id));
                captured.add("modules", modules);
                workers.execute(ServerWorkQueues.Lane.READ, () -> {
                    try {
                        captured.add("queues", Json.GSON.toJsonTree(workers.snapshot()));
                        captured.add("databasePool", Json.GSON.toJsonTree(database.poolState()));
                        captured.add("passwordWork", Json.GSON.toJsonTree(AuthPasswordBudget.snapshot()));
                        captured.add("recentErrors", failures.snapshot());
                        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
                        captured.addProperty("system", os.contains("win") ? "windows" : os.contains("mac") ? "macos" : os.contains("linux") ? "linux" : "other");
                        captured.addProperty("architecture", switch (System.getProperty("os.arch", "")) {
                            case "aarch64", "arm64" -> "arm64"; case "amd64", "x86_64" -> "x64"; default -> "other";
                        });
                        captured.addProperty("javaFeature", Runtime.version().feature());
                        var runtime = Runtime.getRuntime();
                        captured.addProperty("heapUsedBytes", runtime.totalMemory() - runtime.freeMemory());
                        captured.addProperty("heapMaxBytes", runtime.maxMemory());
                        var outbox = new JsonObject();
                        outbox.add("delivery", delivery); captured.add("outbox", outbox);
                        var probe = probe(database);
                        captured.addProperty("databaseHealthy", probe.healthy());
                        captured.addProperty("databaseLatencyMs", probe.millis());
                        if (probe.healthy()) try {
                            var backlog = Json.GSON.toJsonTree(ChangeOutbox.backlog(database, System.currentTimeMillis())).getAsJsonObject();
                            backlog.entrySet().forEach(entry -> outbox.add(entry.getKey(), entry.getValue()));
                        } catch (Exception unavailable) { captured.addProperty("databaseDetailsUnavailable", true); }
                        captured.add("timings", Json.GSON.toJsonTree(PerformanceMetrics.snapshot()));
                        var report = SupportReport.capture(Rivet.VERSION, captured);
                        BoundedDelivery.run(source.getServer(), () -> {
                            if (!current(source, workers)) throw new CancellationException();
                        }, 2000);
                        var path = report.write(directory);
                        source.getServer().execute(Messages.capture(() -> {
                            if (current(source, workers)) ServerCommands.reply(source,
                                    Messages.text("rivet.core.diagnostics.export_saved") + "rivet/diagnostics/" + path.getFileName());
                        }));
                    } catch (Exception failure) {
                        source.getServer().execute(Messages.capture(() -> {
                            if (current(source, workers)) ServerCommands.error(source, failure);
                        }));
                    } finally { exporting.compareAndSet(workers, null); }
                });
                ServerCommands.reply(source, Messages.text("rivet.core.diagnostics.export_started"));
                return 1;
            } catch (Exception failure) {
                exporting.compareAndSet(workers, null); ServerCommands.error(source, failure); return 0;
            }
        } catch (Exception failure) { ServerCommands.error(source, failure); return 0; }
    }

    private static boolean current(CommandSourceStack source, ServerWorkQueues owner) {
        return ServerDataRuntime.owns(owner) && ServerCommands.allowed(source, "rivet.diagnostics")
                && (!(source.getEntity() instanceof ServerPlayer player) || ServerFeatures.currentPlayer(player));
    }
    private ServerDiagnostics() {}
}
