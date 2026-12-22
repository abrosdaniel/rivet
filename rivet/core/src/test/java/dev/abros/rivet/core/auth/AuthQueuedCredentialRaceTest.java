package dev.abros.rivet.core.auth;

import dev.abros.rivet.core.TestDatabase;
import dev.abros.rivet.core.api.ApiKeys;
import dev.abros.rivet.core.api.PlayerSessions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** An actual production-budget wait, distinct from pausing a completed PasswordCodec. */
@Tag("postgres")
class AuthQueuedCredentialRaceTest {
    @TempDir Path root;
    private static final String ID = new UUID(0, 901).toString();
    private static char[] password() { return "Synthetic queued credential fixture".toCharArray(); }

    @ParameterizedTest @ValueSource(strings={"revoke", "rename"})
    void queuedLoginRechecksIdentityWithoutConsumingBackup(String change) throws Exception {
        var db = TestDatabase.database(root);
        var vault = AuthFactorVault.open(root, db);
        var clock = Clock.fixed(Instant.ofEpochMilli(120000), ZoneOffset.UTC);
        try (var auth = new AuthStore(db, 6, vault);
             var keys = new ApiKeys(db, new ApiKeys.Limits(30, 5, 1000, 30, 1, 100), clock);
             var sessions = new PlayerSessions(keys, auth, true, clock, 1, 100)) {
            auth.register("Alice", ID, password(), 0);
            String factor = auth.beginFactor("Alice", ID, password(), 1000);
            var backup = auth.confirmFactor("Alice", ID, password(), Totp.code(factor, 2, 6), 60000);
            var device = auth.remember("Alice", "Synthetic device", 61000);
            var issued = keys.create(root, "queued_test", Set.of("sessions.password"), 1, 1000);
            var grant = keys.authorize(Files.readString(issued.deliveryFile()).strip(), "sessions.password");
            var previous = sessions.login(grant, "Alice", password(), backup.get(1));
            assertEquals(ID, sessions.validate(grant, previous.token()).uuid());
            int capacity = AuthPasswordBudget.snapshot().capacity();
            assertEquals(0, AuthPasswordBudget.snapshot().active());
            assertEquals(0, AuthPasswordBudget.snapshot().waiting());
            var entered = new CountDownLatch(capacity); var release = new CountDownLatch(1);
            String currentName = change.equals("rename") ? "Renamed" : "Alice";
            try (var workers = Executors.newFixedThreadPool(capacity + 1)) {
                var occupants = new ArrayList<Future<Integer>>();
                for (int n = 0; n < capacity; n++) occupants.add(workers.submit(() -> AuthPasswordBudget.compute(() -> {
                    entered.countDown();
                    try { assertTrue(release.await(5, TimeUnit.SECONDS), "Queue barrier was not released"); }
                    catch (InterruptedException failure) { throw new AssertionError(failure); }
                    return 1;
                })));
                Future<AuthStore.Account> pending = null;
                try {
                    assertTrue(entered.await(3, TimeUnit.SECONDS));
                    pending = workers.submit(() -> auth.login("Alice", ID, password(), backup.get(0), 180000));
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    while (AuthPasswordBudget.snapshot().waiting() != 1 && System.nanoTime() < end) Thread.sleep(1);
                    assertEquals(capacity, AuthPasswordBudget.snapshot().active());
                    assertEquals(1, AuthPasswordBudget.snapshot().waiting(), "Login must still be queued before account mutation");
                    assertEquals(0, db.activeConnections(), "Queued KDF must not retain SQL connection or account lock");
                    if (change.equals("rename")) auth.rename("fixture", "Alice", currentName, ID, 180001);
                    else auth.revoke("Alice", "all", 180001);
                    assertFalse(auth.hasDevice(currentName, device.id(), 180002));
                    assertThrows(Exception.class, () -> sessions.validate(grant, previous.token()));
                } finally { release.countDown(); }
                var attempt = pending;
                assertNotNull(attempt);
                var failure = assertThrows(ExecutionException.class, () -> attempt.get(5, TimeUnit.SECONDS)).getCause();
                assertInstanceOf(IllegalArgumentException.class, failure);
                assertFalse(failure instanceof AuthPasswordBudget.Busy, "Rejection must be credential revalidation, not queue timeout");
                for (var occupant : occupants) assertEquals(1, occupant.get(3, TimeUnit.SECONDS));
            } finally { release.countDown(); }
            assertEquals(0, AuthPasswordBudget.snapshot().active());
            assertEquals(0, AuthPasswordBudget.snapshot().waiting());
            assertEquals(ID, auth.login(currentName, ID, password(), backup.get(0), 360000).uuid(), "Rejected queued login consumed its backup code");
            assertThrows(IllegalArgumentException.class, () -> auth.login(currentName, ID, password(), backup.get(0), 420000));
        }
    }
}
