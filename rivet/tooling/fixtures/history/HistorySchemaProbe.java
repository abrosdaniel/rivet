package dev.abros.rivet.history;

import dev.abros.rivet.core.PgDatabase;
import dev.abros.rivet.core.ServerSettings;
import java.nio.file.Path;

/** Exact old production database constructor must refuse the upgraded schema. */
public final class HistorySchemaProbe {
    public static void main(String[] args) throws Exception {
        var settings = ServerSettings.load(Path.of(args[0]));
        try (var ignored = new PgDatabase(settings.database())) {
            System.out.println("RIVET_HISTORY_SCHEMA_FAILED accepted newer schema");
            System.exit(1);
        } catch (Exception failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                String reason = "Database was created by a newer Rivet version";
                // Published 2.12.3 sanitizes and flattens migration exceptions.
                String wrapped = "Cannot initialize Rivet PostgreSQL schema. Check database ownership and PostgreSQL version. SQL state: unavailable. " + reason;
                if (reason.equals(cause.getMessage()) || wrapped.equals(cause.getMessage())) {
                    System.out.println("RIVET_HISTORY_SCHEMA_REJECTED");
                    return;
                }
            }
            System.out.println("RIVET_HISTORY_SCHEMA_FAILED unexpected failure type=" + failure.getClass().getSimpleName());
            System.exit(1);
        }
    }
}
