package dev.abros.rivet.harness;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.Set;

/** Synthetic isolated credentials only; these are never valid at Microsoft/Mojang. */
public final class HybridAuthData {
    public static final String NAME = "RivetHybrid";
    public static final String OFFICIAL_NAME = "HybridOfficial";
    public static final UUID ID = UUID.nameUUIDFromBytes(("OfflinePlayer:" + NAME).getBytes(StandardCharsets.UTF_8));
    public static final UUID OFFICIAL_ID = new UUID(0, 517);
    public static final String PASSWORD = "Synthetic hybrid fixture password";
    public static final String TOTP = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP";
    public static final Set<String> CASES = Set.of("revoke", "block-unblock", "unlink", "reset",
            "provider-null", "provider-name", "provider-failure", "timeout-late", "totp", "reconnect");
    public static boolean passwordFallback(String scenario) {
        return Set.of("unlink", "reset", "provider-null", "provider-name", "provider-failure", "timeout-late").contains(scenario);
    }
    private HybridAuthData() {}
}
