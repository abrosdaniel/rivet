package dev.abros.rivet.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;

/** OP reads capture their store and viewer; live permissions are refreshed before delivery. */
final class ServerPlayerAdministration {
    static void player(ServerPlayer viewer, JsonObject request, CommunityStore store) {
        var query = request.deepCopy();
        var targetId = UUID.fromString(Json.str(query, "target"));
        String cursor = Json.opt(query, "cursor", "");
        ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.READ, () -> {
            try {
                JsonObject history;
                if (store.modules().enabled("reports")) history = store.recordCursor("moderation-history", targetId.toString(), cursor, 10);
                else {
                    history = new JsonObject(); history.add("entries", new JsonArray()); history.addProperty("nextCursor", "");
                }
                var data = ServerFeatures.message("playerAdministration", "");
                data.addProperty("request", Json.opt(query, "request", "")); data.add("history", history);
                viewer.server.execute(Messages.capture(() -> {
                    if (!current(viewer, store, "playerAdministration") || !ServerIntegration.supports(viewer, "admin-tools")) return;
                    var target = viewer.server.getPlayerList().getPlayer(targetId);
                    data.addProperty("online", target != null);
                    data.add("permissions", ServerIntegration.luckPermsEnabled() ? ServerPermissions.profile(targetId) : new JsonObject());
                    data.add("actions", target == null ? new JsonArray() : ServerExtras.actions(target));
                    ServerFeatures.sendPage(viewer, query, data);
                }));
            } catch (Exception failure) { failed(viewer, query, store, "playerAdministration", failure); }
        });
    }

    static void history(ServerPlayer viewer, JsonObject request, CommunityStore store) {
        var query = request.deepCopy();
        int page = ServerFeatures.bounded(query, "page", 100);
        String cursor = Json.opt(query, "cursor", "");
        ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.READ, () -> {
            try {
                var batch = store.recordCursor("audit", "", cursor, 10);
                var data = ServerFeatures.message("history", "");
                data.addProperty("page", page); data.addProperty("request", Json.opt(query, "request", ""));
                data.add("entries", batch.get("entries")); data.add("nextCursor", batch.get("nextCursor"));
                viewer.server.execute(Messages.capture(() -> {
                    if (current(viewer, store, "history")) ServerFeatures.sendPage(viewer, query, data);
                }));
            } catch (Exception failure) { failed(viewer, query, store, "history", failure); }
        });
    }

    private static boolean current(ServerPlayer player, CommunityStore store, String action) {
        return ServerFeatures.communityStore() == store && ServerFeatures.currentPlayer(player)
                && AuthServer.authenticated(player) && ServerFeatures.allowedAction(player, action);
    }
    private static void failed(ServerPlayer player, JsonObject query, CommunityStore store, String action, Exception failure) {
        player.server.execute(Messages.capture(() -> {
            if (current(player, store, action)) ServerFeatures.sendFailure(player, query, failure);
        }));
    }
    private ServerPlayerAdministration() {}
}
