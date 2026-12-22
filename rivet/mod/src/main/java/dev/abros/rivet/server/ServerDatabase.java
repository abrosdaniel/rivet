package dev.abros.rivet.server;

import dev.abros.rivet.core.DatabaseSettings;
import dev.abros.rivet.core.PgDatabase;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.bus.api.EventPriority;

/** One startup attempt per server; database failures abort startup with a safe diagnostic. */
final class ServerDatabase {
    private static PgDatabase database;
    private static boolean attempted;
    private static dev.abros.rivet.core.ServerSettings settings;
    static dev.abros.rivet.core.ServerSettings settings(){if(settings==null)throw new IllegalStateException("Rivet server settings not loaded");return settings;}

    static synchronized void liveSettings(dev.abros.rivet.core.ServerSettings value){settings=value;}
    static void install() {
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST,
            (net.neoforged.neoforge.event.server.ServerAboutToStartEvent event) -> { if(!reset())throw new IllegalStateException("Rivet: previous server workers are still running; restart the process before opening another world"); try { settings=dev.abros.rivet.core.ServerSettings.load(net.neoforged.fml.loading.FMLPaths.GAMEDIR.get().toAbsolutePath().normalize()); } catch(java.io.IOException error){throw new IllegalStateException("Rivet: cannot read config/rivet-server.toml; startup stopped");} get(); });
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST,
            (net.neoforged.neoforge.event.server.ServerStoppedEvent event) -> reset());
    }

    static synchronized boolean reset() {
        // A shutdown timeout is not termination. Do not close a pool under a still-running
        // mutation, or allow that worker to discover a replacement database on next start.
        boolean dataStopped = ServerDataRuntime.finishStop();
        boolean tradesStopped = ServerTrades.finishStop();
        boolean modulesStopped = ModuleWorkers.finishStop();
        if (!dataStopped || !tradesStopped || !modulesStopped) {
            com.mojang.logging.LogUtils.getLogger().error("Rivet PostgreSQL retained for unfinished workers; another server cannot start in this process yet");
            return false;
        }
        if (database != null) database.close();
        database = null;
        attempted = false;
        settings = null;
        return true;
    }

    static synchronized PgDatabase get() {
        if (!attempted) {
            attempted = true;
            try {
                database = new PgDatabase(settings().database());
            } catch (Exception failure) {
                // Do not print raw driver exceptions or configuration values: they may contain secrets.
                com.mojang.logging.LogUtils.getLogger().error(
                    dev.abros.rivet.core.Messages.text("rivet.core.rivet_postgresql_is_not_configured_or_a4ee2fbe") +
                    dev.abros.rivet.core.Messages.text("rivet.core.check_config_rivet_server_toml_database_dfbc48fa") +
                    dev.abros.rivet.core.Messages.text("rivet.core.host_and_port_availability_tls_and_f6c677b7"));
            }
        }
        if(database==null)throw new IllegalStateException(dev.abros.rivet.core.Messages.text("rivet.core.rivet_server_startup_stopped_postgresql_is_0a9fd3a1"));
        return database;
    }
}
