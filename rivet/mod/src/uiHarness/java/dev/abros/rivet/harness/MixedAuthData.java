package dev.abros.rivet.harness;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Credentials exist only inside a fresh loopback test database. */
public final class MixedAuthData {
    public static final String NAME = "RivetMixedAuth";
    public static final String PASSWORD = "Synthetic mixed Auth fixture password";
    public static UUID id(String name) { return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8)); }
    public static String apiName(int index) { return "MixedApi" + index; }
    private MixedAuthData() {}
}
