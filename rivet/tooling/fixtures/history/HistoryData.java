package dev.abros.rivet.history;

import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Public synthetic values used only by the isolated historical test mod. */
public final class HistoryData {
    public static final String NAME = "RivetHistory";
    public static final UUID ID = UUID.nameUUIDFromBytes(("OfflinePlayer:" + NAME).getBytes(StandardCharsets.UTF_8));
    public static final String PASSWORD = "isolated historical fixture password";
    public static final String TOTP = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    /** Independent RFC 6238 fixture vector; does not invoke private production code. */
    public static String code(long milliseconds) throws Exception {
        var mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec("12345678901234567890".getBytes(StandardCharsets.US_ASCII), "HmacSHA1"));
        byte[] hash = mac.doFinal(ByteBuffer.allocate(8).putLong(milliseconds / 30000).array());
        int at = hash[hash.length - 1] & 15;
        int value = ByteBuffer.wrap(hash, at, 4).getInt() & 0x7fffffff;
        return String.format(java.util.Locale.ROOT, "%06d", value % 1000000);
    }

    public static void verifyArtifact() throws Exception {
        if (!"1".equals(System.getProperty("rivet.launchGate")))
            throw new IllegalStateException("Packaged bootstrap is not active");
        for (String name : new String[]{"Rivet", "core/PgDatabase", "core/auth/AuthStore",
                "core/TradeJournal", "server/ServerTrades", "server/TradeItems"}) {
            String expected = System.getenv("RIVET_HISTORY_CLASS_" + name.replace('/', '_').toUpperCase(java.util.Locale.ROOT));
            try (var input = dev.abros.rivet.Rivet.class.getResourceAsStream("/dev/abros/rivet/" + name + ".class")) {
                if (expected == null || input == null || !expected.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.readAllBytes()))))
                    throw new IllegalStateException("Running production classes differ from the selected artifact");
            }
        }
        System.out.println("RIVET_HISTORY_ARTIFACT_OK");
    }
    private HistoryData() {}
}
