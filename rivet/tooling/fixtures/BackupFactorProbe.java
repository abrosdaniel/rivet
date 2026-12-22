import dev.abros.rivet.core.DatabaseSettings;
import dev.abros.rivet.core.PgDatabase;
import dev.abros.rivet.core.auth.AuthFactorVault;
import dev.abros.rivet.core.auth.AuthTls;
import java.nio.file.Files;
import java.nio.file.Path;

/** Isolated backup rehearsal: synthetic identity only, no credentials or ciphertext in output. */
class BackupFactorProbe {
    private static final String ID = "00000000-0000-0000-0000-000000000021";
    private static final String SECRET = "JBSWY3DPEHPK3PXP";
    public static void main(String[] args) throws Exception {
        var settings = new DatabaseSettings(System.getenv().getOrDefault("RIVET_TEST_DB_HOST", "127.0.0.1"),
            Integer.parseInt(System.getenv().getOrDefault("RIVET_TEST_DB_PORT", "5432")), args[1],
            System.getenv().getOrDefault("RIVET_TEST_DB_USER", "rivet_test"), System.getenv("PGPASSWORD"), "disable", "", 2);
        try (var database = new PgDatabase(settings)) {
            Path directory = Path.of(args[2]).resolve("rivet");
            if (args[0].equals("verify") && !Files.isRegularFile(directory.resolve("auth-identity.p12")))
                throw new IllegalStateException("Restored identity missing");
            AuthTls.identity(directory);
            var vault = AuthFactorVault.open(Path.of(args[2]).resolve("rivet"), database);
            if (args[0].equals("seed")) {
                database.transaction(() -> {
                    try (var account = database.connection().prepareStatement("INSERT INTO auth_accounts(name,uuid,type) VALUES('BackupFixture',?,'reserved')")) {
                        account.setString(1, ID); account.executeUpdate();
                    }
                    try (var factor = database.connection().prepareStatement("INSERT INTO auth_factors(account,secret,last_step) VALUES(?,?,-1)")) {
                        factor.setString(1, ID); factor.setString(2, vault.seal(ID, "totp", SECRET)); factor.executeUpdate();
                    }
                    return null;
                });
            } else if (args[0].equals("verify")) {
                database.transaction(() -> {
                    try (var query = database.connection().prepareStatement("SELECT secret FROM auth_factors WHERE account=?")) {
                        query.setString(1, ID);
                        try (var rows = query.executeQuery()) {
                            if (!rows.next() || !SECRET.equals(vault.open(ID, "totp", rows.getString(1))))
                                throw new IllegalStateException("Restored factor differs");
                        }
                    }
                    return null;
                });
            } else throw new IllegalArgumentException("seed or verify");
        }
        System.out.println("RIVET_BACKUP_FACTOR_OK");
    }
}
