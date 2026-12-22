package dev.abros.rivet.fixture;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Public synthetic test data, never used by production or packaged in the release. */
public final class BackupRestoreData {
    public static final String NAME = "RivetBackup";
    public static final UUID ID = UUID.nameUUIDFromBytes(("OfflinePlayer:" + NAME).getBytes(StandardCharsets.UTF_8));
    public static final String PASSWORD = "isolated backup fixture password";
    public static final String TOTP = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    private BackupRestoreData() {}
}
