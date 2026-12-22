package dev.abros.rivet.core.auth;

import dev.abros.rivet.core.TestDatabase;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class AuthOfficialProofTest {
    @TempDir Path root;
    private static final String ID = new UUID(0, 701).toString();
    private static final String OFFICIAL = new UUID(0, 702).toString();
    private static char[] password() { return "Synthetic official proof password".toCharArray(); }
    private AuthStore store() throws Exception {
        var db = TestDatabase.database(root);
        return new AuthStore(db, 6, AuthFactorVault.open(root, db));
    }

    @ParameterizedTest @ValueSource(strings={"revoke", "block-unblock", "unlink", "reset", "rename"})
    void externalProofCannotAuthorizeAcrossAccountChange(String change) throws Exception {
        var auth = store();
        auth.register("Alice", ID, password(), 0);
        auth.linkOfficial("Alice", ID, OFFICIAL, password(), 1);
        var captured = auth.captureOfficial("Alice", ID, 2);
        switch (change) {
            case "revoke" -> auth.revoke("Alice", "all", 3);
            case "block-unblock" -> { auth.block("fixture", "Alice", true, 3); auth.block("fixture", "Alice", false, 4); }
            case "unlink" -> auth.unlinkOfficial("Alice", ID, password(), 3);
            case "reset" -> auth.reset("Alice", ID, auth.invite("fixture", "Alice", 3), password(), 4);
            case "rename" -> auth.rename("fixture", "Alice", "Renamed", ID, 3);
            default -> fail(change);
        }
        assertThrows(IllegalArgumentException.class, () -> auth.officialAfterProof("Alice", ID, OFFICIAL, "", 5, captured));
        String name = change.equals("rename") ? "Renamed" : "Alice";
        assertEquals(ID, auth.login(name, ID, password(), 100000).uuid());
        if (change.equals("revoke") || change.equals("block-unblock") || change.equals("rename")) {
            var fresh = auth.captureOfficial(name, ID, 100001);
            assertEquals(ID, auth.officialAfterProof(name, ID, OFFICIAL, "", 100002, fresh).uuid());
        } else assertNull(auth.account(name).official());
    }

    @Test void rejectedOfficialProofDoesNotConsumeBackupCode() throws Exception {
        var auth = store(); auth.register("Alice", ID, password(), 0);
        auth.linkOfficial("Alice", ID, OFFICIAL, password(), 1);
        String secret = auth.beginFactor("Alice", ID, password(), 1000);
        String backup = auth.confirmFactor("Alice", ID, password(), Totp.code(secret, 2, 6), 60000).getFirst();
        var captured = auth.captureOfficial("Alice", ID, 60001);
        auth.revoke("Alice", "all", 60002);
        assertThrows(IllegalArgumentException.class, () -> auth.officialAfterProof("Alice", ID, OFFICIAL, backup, 90000, captured));
        var fresh = auth.captureOfficial("Alice", ID, 90001);
        assertEquals(ID, auth.officialAfterProof("Alice", ID, OFFICIAL, backup, 90002, fresh).uuid());
        assertThrows(IllegalArgumentException.class, () -> auth.officialAfterProof("Alice", ID, OFFICIAL, backup, 120000, fresh));
        assertTrue(auth.secondFactor("Alice"));
    }

    @Test void rejectedLinkProofDoesNotConsumeFactorOrCreateLink() throws Exception {
        var auth = store(); auth.register("Alice", ID, password(), 0);
        String secret = auth.beginFactor("Alice", ID, password(), 1000);
        String backup = auth.confirmFactor("Alice", ID, password(), Totp.code(secret, 2, 6), 60000).getFirst();
        var captured = auth.captureOfficial("Alice", ID, 60001);
        auth.revoke("Alice", "all", 60002);
        long generation = auth.account("Alice").generation();
        assertThrows(IllegalArgumentException.class,
                () -> auth.linkOfficialAfterProof("Alice", ID, OFFICIAL, password(), backup, 90000, captured));
        assertNull(auth.account("Alice").official());
        assertEquals(generation, auth.account("Alice").generation());
        var fresh = auth.captureOfficial("Alice", ID, 90001);
        assertEquals(OFFICIAL, auth.linkOfficialAfterProof("Alice", ID, OFFICIAL, password(), backup, 90002, fresh).official());
        assertThrows(IllegalArgumentException.class, () -> auth.login("Alice", ID, password(), backup, 120000));
    }

    @Test void captureRequiresAnExistingUnblockedCanonicalLocalAccount() throws Exception {
        var auth = store();
        assertThrows(IllegalArgumentException.class, () -> auth.captureOfficial("Alice", ID, 0));
        auth.register("Alice", ID, password(), 1);
        assertThrows(IllegalArgumentException.class, () -> auth.captureOfficial("Alice", OFFICIAL, 2));
        auth.block("fixture", "Alice", true, 3);
        assertThrows(IllegalArgumentException.class, () -> auth.captureOfficial("Alice", ID, 4));
        assertEquals(ID, auth.account("Alice").uuid());
    }
}
