package dev.abros.rivet.core.auth;

import dev.abros.rivet.core.PgDatabase;
import dev.abros.rivet.core.TestDatabase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class AuthIdentityVaultTest {
    @TempDir Path root;
    private static final String UUID = "00000000-0000-0000-0000-000000000001";

    @Test void freshIdentityIsPinnedAndRepeatedStartupPreservesBytes() throws Exception {
        var db=TestDatabase.database(root);var directory=root.resolve("rivet");
        var first=AuthIdentityVault.open(directory,db);byte[] bytes=Files.readAllBytes(directory.resolve("auth-identity.p12"));
        assertEquals(first.fingerprint(),AuthIdentityVault.open(directory,db).fingerprint());
        assertArrayEquals(bytes,Files.readAllBytes(directory.resolve("auth-identity.p12")));
        assertEquals(first.fingerprint(),fingerprint(db));assertEquals(0,accounts(db));
    }

    @Test void upgradePinsExistingCertificateWithoutReplacingItOrRenamingAccounts() throws Exception {
        var db=TestDatabase.database(root);seed(db);
        var original=AuthTls.identity(root);byte[] bytes=Files.readAllBytes(root.resolve("auth-identity.p12"));
        assertEquals(original.fingerprint(),AuthIdentityVault.open(root,db).fingerprint());
        assertArrayEquals(bytes,Files.readAllBytes(root.resolve("auth-identity.p12")));
        assertEquals(original.fingerprint(),fingerprint(db));assertIdentity(db);
    }

    @Test void legacyAccountsWithMissingIdentityRequireRestoreBeforeGeneratingAnything() throws Exception {
        var db=TestDatabase.database(root);seed(db);
        for(int attempt=0;attempt<2;attempt++) {
            var failure=assertThrows(IOException.class,()->AuthIdentityVault.open(root,db));
            assertTrue(failure.getMessage().contains("Restore"));assertNull(fingerprint(db));
            assertFalse(Files.exists(root.resolve("auth-identity.p12")));assertIdentity(db);
        }
    }

    @Test void pinnedEmptyDatabaseAlsoRejectsMissingIdentityAndAcceptsOriginalRestore() throws Exception {
        var db=TestDatabase.database(root);var original=AuthIdentityVault.open(root,db);
        Path file=root.resolve("auth-identity.p12");byte[] bytes=Files.readAllBytes(file);Files.delete(file);
        assertThrows(IOException.class,()->AuthIdentityVault.open(root,db));assertFalse(Files.exists(file));
        assertEquals(original.fingerprint(),fingerprint(db));Files.write(file,bytes);
        assertEquals(original.fingerprint(),AuthIdentityVault.open(root,db).fingerprint());
    }

    @Test void replacementCertificateFailsWithoutChangingDatabaseAndOriginalStillWorks() throws Exception {
        var db=TestDatabase.database(root);var original=AuthIdentityVault.open(root,db);seed(db);
        Path file=root.resolve("auth-identity.p12");byte[] bytes=Files.readAllBytes(file);
        AuthTls.identity(root.resolve("replacement"));byte[] wrong=Files.readAllBytes(root.resolve("replacement/auth-identity.p12"));
        Files.write(file,wrong);var failure=assertThrows(IOException.class,()->AuthIdentityVault.open(root,db));
        assertTrue(failure.getMessage().contains("does not match"));assertNull(failure.getCause());
        assertArrayEquals(wrong,Files.readAllBytes(file));assertEquals(original.fingerprint(),fingerprint(db));assertIdentity(db);
        Files.write(file,bytes);assertEquals(original.fingerprint(),AuthIdentityVault.open(root,db).fingerprint());assertIdentity(db);
    }

    @Test void corruptKeyOrPinNeverSilentlyReinitializesIdentity() throws Exception {
        var db=TestDatabase.database(root);var original=AuthIdentityVault.open(root,db);
        Path file=root.resolve("auth-identity.p12");byte[] bytes=Files.readAllBytes(file);
        Files.writeString(file,"broken key");assertThrows(IOException.class,()->AuthIdentityVault.open(root,db));
        assertEquals("broken key",Files.readString(file));assertEquals(original.fingerprint(),fingerprint(db));
        Files.write(file,bytes);
        db.transaction(()->{try(var q=db.connection().createStatement()){q.executeUpdate("UPDATE records SET body='{\"format\":1,\"fingerprint\":\"invalid\"}'::jsonb WHERE namespace='auth-identity'");}return null;});
        assertThrows(IOException.class,()->AuthIdentityVault.open(root,db));assertEquals("invalid",fingerprint(db));assertArrayEquals(bytes,Files.readAllBytes(file));
    }

    private static void seed(PgDatabase db)throws Exception {
        db.transaction(()->{try(var q=db.connection().prepareStatement("INSERT INTO auth_accounts(name,uuid,type) VALUES('Alice',?,'reserved')")){q.setString(1,UUID);q.executeUpdate();}return null;});
    }
    private static long accounts(PgDatabase db)throws Exception {
        return db.transaction(()->{try(var q=db.connection().createStatement();var rows=q.executeQuery("SELECT count(*) FROM auth_accounts")){rows.next();return rows.getLong(1);}});
    }
    private static void assertIdentity(PgDatabase db)throws Exception {
        db.transaction(()->{try(var q=db.connection().createStatement();var rows=q.executeQuery("SELECT uuid,name FROM auth_accounts")){assertTrue(rows.next());assertEquals(UUID,rows.getString(1));assertEquals("Alice",rows.getString(2));assertFalse(rows.next());}return null;});
    }
    private static String fingerprint(PgDatabase db)throws Exception {
        return db.transaction(()->{try(var q=db.connection().createStatement();var rows=q.executeQuery("SELECT body->>'fingerprint' FROM records WHERE namespace='auth-identity' AND id='server'")){return rows.next()?rows.getString(1):null;}});
    }
}
