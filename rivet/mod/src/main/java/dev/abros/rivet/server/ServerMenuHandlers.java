package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;

/** Composition of migrated menu use cases. Registrations never capture a server runtime. */
final class ServerMenuHandlers {
    record Request(ServerPlayer player, CommunityStore store, LatencyHistory latency, FailureTracker failures) {}

    private static final MenuRoutes<Request> ROUTES = new MenuRoutes<>(List.of(
            new MenuRoutes.Route<>("studioAck", "studio", "", (r,q) -> ServerStudio.acknowledge(r.player(),q)),
            new MenuRoutes.Route<>("studio", "studio", "rivet.studio.access", (r,q) -> ServerStudio.request(r.player(),q)),
            new MenuRoutes.Route<>("players", "players", "", (r, q) -> ServerPlayers.request(r.player(), q, r.store())),
            new MenuRoutes.Route<>("menuData", "menu", "", ServerMenuHandlers::menu),
            new MenuRoutes.Route<>("history", "menu", "rivet.admin", (r, q) -> ServerPlayerAdministration.history(r.player(), q, r.store())),
            new MenuRoutes.Route<>("playerAdministration", "admin-tools", "rivet.admin", (r, q) -> ServerPlayerAdministration.player(r.player(), q, r.store())),
            new MenuRoutes.Route<>("adminDashboard", "menu", "rivet.admin", (r, q) -> ServerDashboard.request(r.player(), q, r.store(), r.latency(), r.failures())),
            new MenuRoutes.Route<>("diagnostics", "menu", "rivet.diagnostics", (r, q) -> ServerDiagnostics.request(r.player(), r.failures()))
    ), new MenuRoutes.Policy<>() {
        public void module(Request r, JsonObject query) {
            if (ServerFeatures.communityStore() != r.store() || !ServerFeatures.currentPlayer(r.player()) || !AuthServer.authenticated(r.player()))
                throw new CommunityFailure(CommunityFailure.Code.FORBIDDEN, Messages.text("rivet.core.session_ended_a40ca6d3"));
            ServerDatabase.settings().modules().serverRequest(query);
        }
        public void feature(Request r, String feature) {
            if (!ServerIntegration.supports(r.player(), feature))
                throw new IllegalArgumentException(Messages.text("rivet.core.feature_unavailable_b7ec5840"));
        }
        public void permission(Request r, String permission) {
            if (permission.isEmpty()) return;
            boolean allowed = permission.equals("rivet.admin") ? ServerFeatures.admin(r.player()) : ServerCommands.allowed(r.player(), permission);
            if (!allowed) throw new CommunityFailure(CommunityFailure.Code.FORBIDDEN, Messages.text("rivet.core.insufficient_permissions_3f48d3d9"));
        }
    });

    static boolean handle(ServerPlayer player, JsonObject query, CommunityStore store, LatencyHistory latency, FailureTracker failures) throws Exception {
        return ROUTES.dispatch(new Request(player, store, latency, failures), query);
    }

    private static void menu(Request request, JsonObject query) {
        var data = ServerFeatures.message("menuData", "");
        data.addProperty("request", Json.opt(query, "request", ""));
        data.add("menu", ServerExtras.menu());
        ServerFeatures.sendPage(request.player(), query, data);
    }

    private ServerMenuHandlers() {}
}
