package dev.abros.rivet.core.auth;

import dev.abros.rivet.core.PgDatabase;
import dev.abros.rivet.core.TestDatabase;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class AuthCredentialRaceTest {
    @TempDir Path root;
    private static final String ID = new UUID(0, 1).toString();
    private static char[] password() { return "Synthetic credential race fixture".toCharArray(); }

    @ParameterizedTest
    @ValueSource(strings={"block", "reset", "rename", "revoke", "totpPolicy", "replaceHash"})
    void changedCredentialCannotCompleteAnEarlierLogin(String change) throws Exception {
        var db = TestDatabase.database(root);
        var normal = new AuthStore(db);
        normal.register("Alice", ID, password(), 0);
        var codec = new PausedCodec(db, false);
        var requireFactor = new AtomicBoolean();
        var raced = new AuthStore(db, 6, null, codec).requireSecondFactor(a -> requireFactor.get());
        try (var worker = Executors.newSingleThreadExecutor()) {
            var attempt = worker.submit(() -> raced.login("Alice", ID, password(), 10));
            try {
                assertTrue(codec.entered.await(5, TimeUnit.SECONDS));
                assertEquals(0, db.activeConnections(), "KDF must not retain a connection or account lock");
                switch (change) {
                    case "block" -> { normal.block("fixture", "Alice", true, 11); normal.block("fixture", "Alice", false, 12); }
                    case "reset" -> normal.reset("Alice", ID, normal.invite("fixture", "Alice", 11), "Changed credential fixture".toCharArray(), 12);
                    case "rename" -> normal.rename("fixture", "Alice", "Renamed", ID, 11);
                    case "revoke" -> normal.revoke("Alice", "all", 11);
                    case "totpPolicy" -> requireFactor.set(true);
                    case "replaceHash" -> db.transaction(() -> {
                        try (var query = db.connection().prepareStatement("UPDATE auth_accounts SET password=? WHERE name='Alice'")) {
                            query.setString(1, "malformed fixture"); query.executeUpdate();
                        }
                        return null;
                    });
                    default -> fail(change);
                }
            } finally { codec.release.countDown(); }
            assertInstanceOf(IllegalArgumentException.class,
                    assertThrows(java.util.concurrent.ExecutionException.class, () -> attempt.get(5, TimeUnit.SECONDS)).getCause());
        } finally { codec.release.countDown(); }
    }

    @Test void replacedInvitationDoesNotGetConsumedByAnEarlierReset() throws Exception {
        var db = TestDatabase.database(root);
        var normal = new AuthStore(db); normal.register("Alice", ID, password(), 0);
        String previous = normal.invite("fixture", "Alice", 1);
        var codec = new PausedCodec(db, true);
        var raced = new AuthStore(db, 6, null, codec);
        String fresh;
        try (var worker = Executors.newSingleThreadExecutor()) {
            var attempt = worker.submit(() -> { raced.reset("Alice", ID, previous, password(), 2); return null; });
            try {
                assertTrue(codec.entered.await(5, TimeUnit.SECONDS));
                assertEquals(0, db.activeConnections());
                fresh = normal.invite("fixture", "Alice", 3);
            } finally { codec.release.countDown(); }
            assertInstanceOf(IllegalArgumentException.class,
                    assertThrows(java.util.concurrent.ExecutionException.class, () -> attempt.get(5, TimeUnit.SECONDS)).getCause());
        } finally { codec.release.countDown(); }
        assertEquals(0, normal.account("Alice").generation());
        normal.reset("Alice", ID, fresh, password(), 100_000);
        assertEquals(1, normal.account("Alice").generation());
    }

    @Test void registrationDoesNotOverwriteAnIdentityReservedDuringHashing() throws Exception {
        var db = TestDatabase.database(root);
        var codec = new PausedCodec(db, true);
        var raced = new AuthStore(db, 6, null, codec);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var attempt = worker.submit(() -> raced.register("Alice", ID, password(), 1));
            try {
                assertTrue(codec.entered.await(5, TimeUnit.SECONDS));
                assertEquals(0, db.activeConnections());
                new AuthStore(db).reserve("Alice", ID);
            } finally { codec.release.countDown(); }
            assertInstanceOf(IllegalArgumentException.class,
                    assertThrows(java.util.concurrent.ExecutionException.class, () -> attempt.get(5, TimeUnit.SECONDS)).getCause());
        } finally { codec.release.countDown(); }
        assertEquals("reserved", new AuthStore(db).account("Alice").type());
    }

    @Test void cancelledPasswordChangeCannotConsumeFactorOrChangeCredentials() throws Exception {
        var db = TestDatabase.database(root);
        var vault = AuthFactorVault.open(root, db);
        var normal = new AuthStore(db, 6, vault); normal.register("Alice", ID, password(), 0);
        String secret = normal.beginFactor("Alice", ID, password(), 1000);
        String backup = normal.confirmFactor("Alice", ID, password(), Totp.code(secret, 2, 6), 60000).getFirst();
        long generation = normal.account("Alice").generation();
        var codec = new PausedCodec(db, true);
        var raced = new AuthStore(db, 6, vault, codec);
        Thread worker = new Thread(() -> assertThrows(AuthPasswordBudget.Busy.class,
                () -> raced.change("Alice", ID, password(), "New synthetic password".toCharArray(), backup, 90000)));
        worker.setUncaughtExceptionHandler((thread, failure) -> codec.uncaught = failure);
        worker.start();
        try {
            assertTrue(codec.entered.await(5, TimeUnit.SECONDS));
            worker.interrupt();
        } finally { codec.release.countDown(); }
        worker.join(5000); assertFalse(worker.isAlive()); assertNull(codec.uncaught);
        assertEquals(generation, normal.account("Alice").generation());
        assertTrue(normal.secondFactor("Alice"));
        assertNotNull(normal.login("Alice", ID, password(), backup, 120000));
        assertThrows(IllegalArgumentException.class, () -> normal.login("Alice", ID, password(), backup, 180000));
    }

    @ParameterizedTest
    @ValueSource(strings={"resetFactor", "renewBackup"})
    void factorChangeDuringNewPasswordHashCannotCommitOldProof(String change) throws Exception {
        var db = TestDatabase.database(root);
        var vault = AuthFactorVault.open(root, db);
        var normal = new AuthStore(db, 6, vault); normal.register("Alice", ID, password(), 0);
        String secret = normal.beginFactor("Alice", ID, password(), 1000);
        var codes = normal.confirmFactor("Alice", ID, password(), Totp.code(secret, 2, 6), 60000);
        var codec = new PausedCodec(db, true);
        var raced = new AuthStore(db, 6, vault, codec);
        String freshCode;
        long generation;
        try (var worker = Executors.newSingleThreadExecutor()) {
            var attempt = worker.submit(() -> {
                raced.change("Alice", ID, password(), "New synthetic password".toCharArray(), codes.get(0), 90000);
                return null;
            });
            try {
                assertTrue(codec.entered.await(5, TimeUnit.SECONDS));
                assertEquals(0, db.activeConnections());
                if (change.equals("resetFactor")) {
                    normal.resetFactor("fixture", "Alice", 100000);
                    freshCode = "";
                } else {
                    freshCode = normal.renewBackupCodes("Alice", ID, password(), codes.get(1), 100000).getFirst();
                }
                generation = normal.account("Alice").generation();
            } finally { codec.release.countDown(); }
            assertInstanceOf(IllegalArgumentException.class,
                    assertThrows(java.util.concurrent.ExecutionException.class, () -> attempt.get(5, TimeUnit.SECONDS)).getCause());
        } finally { codec.release.countDown(); }
        assertEquals(generation, normal.account("Alice").generation());
        assertNotNull(normal.login("Alice", ID, password(), freshCode, 180000));
    }

    private static final class PausedCodec implements PasswordCodec {
        final PgDatabase db; final boolean pauseEncoding;
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile Throwable uncaught;
        PausedCodec(PgDatabase db, boolean pauseEncoding) { this.db = db; this.pauseEncoding = pauseEncoding; }
        @Override public String encode(char[] password, int minimumLength) {
            assertFalse(db.inTransaction());
            String result = AuthSecrets.password(password, minimumLength);
            if (pauseEncoding) pause();
            return result;
        }
        @Override public boolean verify(char[] password, String encoded) {
            assertFalse(db.inTransaction());
            boolean result = AuthSecrets.verify(password, encoded);
            if (!pauseEncoding) pause();
            return result;
        }
        private void pause() {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException expected) { Thread.currentThread().interrupt(); }
        }
    }
}
