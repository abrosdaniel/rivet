package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import net.minecraft.server.level.ServerPlayer;

/** Read-only OP projection. Capture the owner on ingress and recheck access on delivery. */
final class ServerDashboard {
    static AdminDashboardView.Access access(ServerPlayer player) {
        return new AdminDashboardView.Access(
                ServerDatabase.settings().modules().enabled("reports") && ServerCommands.allowed(player, "rivet.reports"),
                ServerCommands.allowed(player, "rivet.diagnostics"), ServerCommands.allowed(player, "rivet.pack"),
                ServerCommands.allowed(player, "rivet.restart"), ServerCommands.allowed(player, "rivet.maintenance"),
                ServerFeatures.admin(player) && ServerDatabase.settings().flag("map.enabled"));
    }

    static void request(ServerPlayer player, JsonObject request, CommunityStore store,
                        LatencyHistory latency, FailureTracker failures) {
        var access = access(player);
        var viewer = new CommunityStore.Actor(player.getStringUUID(), player.getGameProfile().getName(), ServerFeatures.admin(player), false);
        var reports = ServerReportsModule.store();
        var database = ServerDatabase.get();
        var workers = ServerDataRuntime.workers();
        var delivery = access.diagnostics() ? ServerChangeDelivery.diagnostics() : null;
        var trade = access.diagnostics() ? ServerTrades.diagnostics(player.server) : null;
        long restartAt = ServerManagement.restartAt, maintenanceUntil = ServerManagement.maintenanceUntil;
        String packStatus = access.pack() ? Json.opt(ServerPack.status(), "status", "") : "";
        workers.execute(ServerWorkQueues.Lane.READ, () -> {
            try {
                var data = new JsonObject();
                if (access.diagnostics()) {
                    data.add("trade", trade);
                    long started = System.nanoTime();
                    var outbox = new JsonObject(); outbox.add("delivery", delivery); data.add("outbox", outbox);
                    try {
                        database.transaction(() -> {
                            try (var query = database.connection().createStatement()) { query.execute("SELECT 1"); }
                            return null;
                        });
                        data.addProperty("databaseHealthy", true);
                    } catch (Exception unavailable) {
                        data.addProperty("databaseHealthy", false);
                        failures.record("adminDashboard", unavailable, System.currentTimeMillis());
                    }
                    data.addProperty("databaseLatencyMs", (System.nanoTime() - started) / 1_000_000);
                }
                try {
                    if (!access.diagnostics() || data.get("databaseHealthy").getAsBoolean()) {
                    if (access.reports() && reports != null) {
                        for (var entry : reports.dashboard().entrySet()) data.add(entry.getKey(), entry.getValue());
                    }
                    if (access.map()) {
                        for (var entry : store.mapReviewSummary(viewer).entrySet()) data.add(entry.getKey(), entry.getValue());
                    }
                    if (access.diagnostics()) {
                        data.add("retention", store.retentionPreview(System.currentTimeMillis()));
                        var outbox = Json.GSON.toJsonTree(ChangeOutbox.backlog(database, System.currentTimeMillis())).getAsJsonObject();
                        outbox.add("delivery", delivery); data.add("outbox", outbox);
                    }
                    }
                } catch (Exception unavailable) {
                    if (!access.diagnostics()) throw unavailable;
                    // Keep operational counters usable during SQL failure. Missing SQL
                    // projections stay unknown rather than becoming misleading zeroes.
                    data.addProperty("databaseDetailsUnavailable", true);
                    failures.record("adminDashboard", unavailable, System.currentTimeMillis());
                }
                if (access.diagnostics()) {
                    data.add("latencyHistory", latency.snapshot());
                    data.add("recentErrors", failures.snapshot());
                    data.addProperty("storageQueue", workers.queued(ServerWorkQueues.Lane.WRITE));
                    data.addProperty("readQueue", workers.queued(ServerWorkQueues.Lane.READ));
                    data.add("queues", Json.GSON.toJsonTree(workers.snapshot()));
                    data.add("passwordWork", Json.GSON.toJsonTree(dev.abros.rivet.core.auth.AuthPasswordBudget.snapshot()));
                }
                if (access.pack()) {
                    data.addProperty("packStatus", packStatus);
                    data.addProperty("packReady", packStatus.equals("published"));
                }
                data.addProperty("kind", "community");
                data.addProperty("request", Json.opt(request, "request", ""));
                if (access.restart()) data.addProperty("restartAt", restartAt);
                if (access.maintenance()) data.addProperty("maintenanceUntil", maintenanceUntil);
                player.server.execute(Messages.capture(() -> {
                    if (current(player, store)) ServerFeatures.sendPage(player, request, AdminDashboardView.filter(data, access(player)));
                }));
            } catch (Exception failure) {
                player.server.execute(Messages.capture(() -> {
                    if (current(player, store)) ServerFeatures.sendFailure(player, request, failure);
                }));
            }
        });
    }

    private static boolean current(ServerPlayer player, CommunityStore store) {
        return ServerFeatures.communityStore() == store && ServerFeatures.currentPlayer(player)
                && AuthServer.authenticated(player) && ServerFeatures.allowedAction(player, "adminDashboard");
    }
    private ServerDashboard() {}
}
