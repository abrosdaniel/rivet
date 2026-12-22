package dev.abros.rivet.server;

import dev.abros.rivet.core.CommunityStore;
import dev.abros.rivet.core.PlayerSessions;
import dev.abros.rivet.core.ServerWorkQueues;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;

/** Shared data lifetime. Queued work drains before its stores and moderation data close. */
final class ServerDataRuntime {
    private static volatile ServerWorkQueues queues;
    private static ServerWorkQueues draining;
    private static volatile CommunityStore community;
    private static final PlayerSessions<ServerGamePacketListenerImpl> sessions = new PlayerSessions<>();

    static void install() {
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, (PlayerEvent.PlayerLoggedInEvent event) -> {
            if (queues != null && event.getEntity() instanceof ServerPlayer player) {
                sessions.open(player.getUUID(), player.connection);
                ServerClientDelivery.views().remove(player.getUUID());
                ServerChangeDelivery.forget(player.getUUID());
            }
        });
        // Feature cleanup sees the departing session; a late logout cannot close its replacement.
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, (PlayerEvent.PlayerLoggedOutEvent event) -> {
            if (event.getEntity() instanceof ServerPlayer player && sessions.close(player.getUUID(), player.connection)) {
                ServerClientDelivery.views().remove(player.getUUID());
                ServerChangeDelivery.forget(player.getUUID());
            }
        });
    }

    static void start() throws Exception {
        if (!finishStop()) throw new IllegalStateException("Previous Rivet data workers have not stopped; retry after they finish or restart the process");
        sessions.clear();
        ServerClientDelivery.views().clear();
        var settings = ServerDatabase.settings();
        community = new CommunityStore(ServerDatabase.get(), settings.modules().sections(settings.community()),
                settings.modules());
        community.retention(settings.number("retention.reportDays"), settings.number("retention.trashDays"), settings.number("retention.auditEntries"));
        ServerExtras.start(net.neoforged.fml.loading.FMLPaths.GAMEDIR.get().resolve("rivet"), community);
        queues = new ServerWorkQueues();
    }

    static ServerWorkQueues workers() {
        var current = queues;
        if (current == null) throw new RejectedExecutionException("Rivet data workers are stopped");
        return current;
    }
    static boolean owns(ServerWorkQueues owner) { return queues == owner; }
    static PlayerSessions<ServerGamePacketListenerImpl> sessions() { return sessions; }
    static CommunityStore community() {
        var current = community;
        if (current == null) throw new IllegalStateException("Rivet data is stopped");
        return current;
    }
    static void stop() {
        sessions.clear();
        ServerClientDelivery.views().clear();
        var previous = queues != null ? queues : draining;
        queues = null;
        draining = previous;
        if (previous != null && !previous.stop(Duration.ofSeconds(5), Duration.ofSeconds(5)))
            com.mojang.logging.LogUtils.getLogger().error("Rivet data workers still running; retaining their stores and blocking server restart until termination");
        finishStop();
    }
    /** Owning server thread only. Keep the old generation intact until its last worker exits. */
    static boolean finishStop() {
        if (queues != null || draining != null && !draining.terminated()) return false;
        ServerExtras.stop();
        community = null;
        draining = null;
        return true;
    }
    private ServerDataRuntime() {}
}
