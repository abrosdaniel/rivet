package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.network.TradeWire;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.MenuProvider;
import net.neoforged.neoforge.network.PacketDistributor;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** Game-thread navigation ownership. Cancelling a view never rolls back a committed trade. */
public final class ServerTradeNavigation {
    private static final Set<String> COMMANDS = Set.of("trades", "trade", "tradeopen", "tradeinbox", "tradeadmin");
    // Values must not retain the weak player key; an in-flight ticket owns its connection explicitly.
    private static final Map<ServerPlayer, Session> sessions = new WeakHashMap<>();
    private static Ticket dispatch;
    private static final class Session {
        long lastRequest, generation;
        double tokens = 8;
        long refill = System.nanoTime();
    }
    public record Ticket(ServerPlayer player, long generation, long request) {}

    public static void request(ServerPlayer player, long request, String command) {
        if (request <= 0 || !connected(player)) return;
        var session = sessions.computeIfAbsent(player, ignored -> new Session());
        if (request <= session.lastRequest) return;
        session.lastRequest = request;
        session.generation++;
        if (command.isEmpty()) return; // Cancellation is never rate limited.
        String[] parts = command.split(" ", 3);
        if (parts.length < 2 || !parts[0].equals("rivet") || !COMMANDS.contains(parts[1]) || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0) return;
        long now = System.nanoTime();
        session.tokens = Math.min(8, session.tokens + Math.max(0, now - session.refill) / 250_000_000.0);
        session.refill = now;
        if (session.tokens < 1) { ServerTrades.error(player, new IllegalArgumentException("trade.busy")); return; }
        session.tokens--;
        var ticket = new Ticket(player, session.generation, request);
        continueWith(ticket, () -> player.server.getCommands().performPrefixedCommand(player.createCommandSourceStack(), command));
    }

    public static Ticket begin(ServerPlayer player) {
        if (dispatch != null && dispatch.player() == player && current(dispatch)) return dispatch;
        var session = sessions.computeIfAbsent(player, ignored -> new Session());
        return new Ticket(player, ++session.generation, 0); // Ordinary typed commands remain supported.
    }

    public static boolean current(Ticket ticket) {
        var session = sessions.get(ticket.player());
        return connected(ticket.player()) && session != null && session.generation == ticket.generation();
    }

    private static boolean connected(ServerPlayer player) {
        return player.server.getPlayerList().getPlayer(player.getUUID()) == player
                && player.connection.isAcceptingMessages() && player.isAlive() && AuthServer.authenticated(player);
    }

    public static void continueWith(Ticket ticket, Runnable action) {
        if (!current(ticket)) return;
        var previous = dispatch;
        dispatch = ticket;
        try { action.run(); } finally { dispatch = previous; }
    }

    public static void send(Ticket ticket, JsonObject body, List<TradeWire.Change> changes) {
        if (!current(ticket)) return;
        body.addProperty("navigation", ticket.request());
        PacketDistributor.sendToPlayer(ticket.player(), new TradeWire.State(body.toString(), changes));
    }

    public static void open(Ticket ticket, String id, MenuProvider provider) {
        if (!current(ticket)) return;
        ticket.player().openMenu(provider, buffer -> {
            buffer.writeUtf(id);
            if (ticket.player().connection.hasChannel(TradeWire.Navigate.TYPE)) buffer.writeLong(ticket.request());
        });
    }

    private ServerTradeNavigation() {}
}
