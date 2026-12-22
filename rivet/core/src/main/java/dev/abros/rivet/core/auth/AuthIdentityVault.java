package dev.abros.rivet.core.auth;

import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.PgDatabase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Server identity belongs to the database and its backup, not to a regenerable cache. */
public final class AuthIdentityVault {
    private record State(String fingerprint, boolean accounts) {}

    public static AuthTls.Identity open(Path directory, PgDatabase database) throws Exception {
        State state = database.transaction(() -> state(database));
        Path file = directory.resolve("auth-identity.p12");
        boolean exists = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
        if (!exists && (!state.fingerprint().isEmpty() || state.accounts()))
            throw new IOException("Rivet Auth identity is missing. Restore rivet/auth-identity.p12 from the same backup as PostgreSQL; no replacement was generated.");

        // Filesystem/keystore/RSA work does not hold a database transaction or account lock.
        AuthTls.Identity identity;
        try { identity = AuthTls.identity(directory, !exists); }
        catch (IOException | java.security.GeneralSecurityException failure) {
            throw new IOException("Cannot read Rivet Auth identity. Restore the original rivet/auth-identity.p12; the existing file was not replaced.");
        }
        database.transaction(() -> {
            database.lock("auth-identity");
            State latest = state(database);
            if (!latest.fingerprint().isEmpty()) {
                if (!latest.fingerprint().equals(identity.fingerprint()))
                    throw new IOException("Rivet Auth identity does not match PostgreSQL. Restore the original rivet/auth-identity.p12 from the matching backup; accounts and UUIDs were not changed.");
            } else {
                var value = new com.google.gson.JsonObject();
                value.addProperty("format", 1); value.addProperty("fingerprint", identity.fingerprint());
                try (var query = database.connection().prepareStatement("INSERT INTO records(namespace,id,body) VALUES('auth-identity','server',?::jsonb)")) {
                    query.setString(1, value.toString()); query.executeUpdate();
                }
            }
            return null;
        });
        return identity;
    }

    private static State state(PgDatabase database) throws Exception {
        String fingerprint = "";
        try (var query = database.connection().createStatement();
             var rows = query.executeQuery("SELECT body FROM records WHERE namespace='auth-identity' AND id='server'")) {
            if (rows.next()) {
                try {
                    var value = Json.parse(rows.getString(1)); Json.keys(value, "format", "fingerprint");
                    fingerprint = Json.str(value, "fingerprint");
                    if (value.get("format").getAsBigDecimal().intValueExact() != 1 || !fingerprint.matches("[0-9a-f]{64}"))
                        throw new IllegalArgumentException();
                } catch (RuntimeException invalid) {
                    throw new IOException("Invalid Rivet Auth identity record. Restore the matching PostgreSQL backup; no identity record was replaced.");
                }
            }
        }
        try (var query = database.connection().createStatement(); var rows = query.executeQuery("SELECT EXISTS(SELECT 1 FROM auth_accounts)")) {
            rows.next(); return new State(fingerprint, rows.getBoolean(1));
        }
    }

    private AuthIdentityVault() {}
}
