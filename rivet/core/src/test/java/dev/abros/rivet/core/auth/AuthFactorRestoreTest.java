package dev.abros.rivet.core.auth;

import dev.abros.rivet.core.PgDatabase;
import dev.abros.rivet.core.TestDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class AuthFactorRestoreTest {
    @TempDir Path root;
    private static final String ID = "00000000-0000-0000-0000-000000000001";

    @Test void newDatabaseCreatesKeyAndReopenPreservesIt() throws Exception {
        var database = TestDatabase.database(root);
        var directory = root.resolve("rivet");
        var vault = AuthFactorVault.open(directory, database);
        byte[] key = Files.readAllBytes(directory.resolve("auth-factors.key"));
        assertEquals(32, key.length);
        String sealed = vault.seal(ID, "totp", Totp.secret());
        var reopened = AuthFactorVault.open(directory, database);
        assertEquals(vault.open(ID, "totp", sealed), reopened.open(ID, "totp", sealed));
        assertArrayEquals(key, Files.readAllBytes(directory.resolve("auth-factors.key")));
    }

    @Test void missingActiveKeyNeverCreatesReplacementOrChangesDatabase() throws Exception {
        checkMissingKey(false);
    }

    @Test void missingPendingKeyAlsoRequiresOriginalEvenAfterEnrollmentExpires() throws Exception {
        // Expired pending rows are still encrypted data. Startup must not silently erase them.
        checkMissingKey(true);
    }

    private void checkMissingKey(boolean pending) throws Exception {
        var database = TestDatabase.database(root);
        var vault = AuthFactorVault.open(root, database);
        seed(database, vault, ID, "Alice", pending);
        Path key = root.resolve("auth-factors.key");
        byte[] original = Files.readAllBytes(key);
        String before = snapshot(database);
        Files.delete(key);
        for (int attempt = 0; attempt < 2; attempt++) {
            var failure = assertThrows(AuthFactorVault.KeyException.class,
                    () -> AuthFactorVault.open(root, database));
            assertEquals(AuthFactorVault.KeyProblem.MISSING, failure.problem());
            assertTrue(failure.getMessage().contains("Restore the original key"));
            assertFalse(Files.exists(key));
            assertEquals(before, snapshot(database));
        }
        Files.write(key, original);
        AuthFactorVault.open(root, database);
        assertEquals(before, snapshot(database));
    }

    @Test void wrongKeyFailsWithoutRewritingKeyFactorsIdentityOrBackupCodes() throws Exception {
        var database = TestDatabase.database(root);
        var vault = AuthFactorVault.open(root, database);
        seed(database, vault, ID, "Alice", false);
        seed(database, vault, UUID.randomUUID().toString(), "Bob", true);
        Path key = root.resolve("auth-factors.key");
        byte[] original = Files.readAllBytes(key), wrong = AuthSecrets.random(32);
        String before = snapshot(database);
        Files.write(key, wrong);
        var failure = assertThrows(AuthFactorVault.KeyException.class,
                () -> AuthFactorVault.open(root, database));
        assertEquals(AuthFactorVault.KeyProblem.MISMATCH, failure.problem());
        assertNull(failure.getCause());
        assertFalse(failure.getMessage().contains(ID));
        assertFalse(failure.getMessage().contains("Alice"));
        assertArrayEquals(wrong, Files.readAllBytes(key));
        assertEquals(before, snapshot(database));
        Files.write(key, original);
        AuthFactorVault.open(root, database);
        assertEquals(before, snapshot(database));
    }

    @Test void everyCiphertextIsVerifiedBeyondFirstCursorBatch() throws Exception {
        var database = TestDatabase.database(root);
        var vault = AuthFactorVault.open(root, database);
        for (int i = 0; i < 130; i++) {
            seed(database, vault, new UUID(0, i + 1).toString(), "Player" + i, i % 2 == 0);
        }
        AuthFactorVault.open(root, database);
        database.transaction(() -> {
            try (var query = database.connection().prepareStatement("UPDATE auth_factors SET secret=? WHERE account=?")) {
                // A valid key with one mismatched/corrupt record must not pass a sample-only check.
                query.setString(1, "invalid-ciphertext");
                query.setString(2, new UUID(0, 130).toString());
                assertEquals(1, query.executeUpdate());
            }
            return null;
        });
        String before = snapshot(database);
        var failure = assertThrows(AuthFactorVault.KeyException.class,
                () -> AuthFactorVault.open(root, database));
        assertEquals(AuthFactorVault.KeyProblem.MISMATCH, failure.problem());
        assertFalse(failure.getMessage().contains("invalid-ciphertext"));
        assertNull(failure.getCause());
        assertEquals(before, snapshot(database));
    }

    @Test void malformedKeyIsNotRegenerated() throws Exception {
        var database = TestDatabase.database(root);
        var vault = AuthFactorVault.open(root, database);
        seed(database, vault, ID, "Alice", false);
        Path key = root.resolve("auth-factors.key");
        byte[] invalid = new byte[31];
        Files.write(key, invalid);
        String before = snapshot(database);
        var failure = assertThrows(AuthFactorVault.KeyException.class,
                () -> AuthFactorVault.open(root, database));
        assertEquals(AuthFactorVault.KeyProblem.INVALID, failure.problem());
        assertArrayEquals(invalid, Files.readAllBytes(key));
        assertEquals(before, snapshot(database));
    }

    private static void seed(PgDatabase database, AuthFactorVault vault, String id, String name,
                             boolean pending) throws Exception {
        database.transaction(() -> {
            try (var account = database.connection().prepareStatement(
                    "INSERT INTO auth_accounts(name,uuid,type) VALUES(?,?,'reserved')")) {
                account.setString(1, name);
                account.setString(2, id);
                account.executeUpdate();
            }
            try (var query = database.connection().prepareStatement(
                    "INSERT INTO auth_factors(account,secret,pending,pending_until,last_step) VALUES(?,?,?,?,?)")) {
                String ciphertext = vault.seal(id, pending ? "pending" : "totp", Totp.secret());
                query.setString(1, id);
                query.setString(2, pending ? null : ciphertext);
                query.setString(3, pending ? ciphertext : null);
                query.setLong(4, pending ? 1 : 0);
                query.setLong(5, pending ? -1 : 2);
                query.executeUpdate();
            }
            if (!pending) {
                try (var query = database.connection().prepareStatement(
                        "INSERT INTO auth_backup_codes(account,digest) VALUES(?,?)")) {
                    query.setString(1, id);
                    query.setString(2, AuthSecrets.digest("synthetic-backup:" + id));
                    query.executeUpdate();
                }
            }
            return null;
        });
    }

    private static String snapshot(PgDatabase database) throws Exception {
        return database.transaction(() -> {
            StringBuilder snapshot = new StringBuilder();
            for (String table : new String[]{"auth_accounts", "auth_factors", "auth_backup_codes"}) {
                try (var query = database.connection().createStatement();
                     var rows = query.executeQuery("SELECT row_to_json(t)::text FROM " + table + " t ORDER BY 1")) {
                    while (rows.next()) snapshot.append(rows.getString(1)).append('\n');
                }
            }
            return AuthSecrets.digest(snapshot.toString());
        });
    }
}
