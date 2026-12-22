package dev.abros.rivet.core.trade;

import java.io.IOException;
import java.util.UUID;

/** Player-file proof binds an inventory save to this store and a complete PREPARE record.
 * A random transaction UUID alone cannot detect a journal truncated at a record boundary. */
public record TradeReceipt(UUID store, UUID transaction, TradeWal.Head prepared) {
    public TradeReceipt {
        if (store == null || transaction == null || prepared == null || prepared.sequence() < 1
                || prepared.hash() == null || !prepared.hash().matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid Trade player receipt");
    }
    public String encode() { return "2:" + store + ":" + transaction + ":" + prepared.sequence() + ":" + prepared.hash(); }
    public static TradeReceipt parse(String value) throws IOException {
        try {
            if (value == null || value.length() > 200) throw new IllegalArgumentException("Invalid receipt bounds");
            String[] fields = value.split(":", -1);
            if (fields.length != 5 || !fields[0].equals("2")) throw new IllegalArgumentException("Unsupported receipt format");
            var result = new TradeReceipt(UUID.fromString(fields[1]), UUID.fromString(fields[2]),
                    TradeFiles.head(Long.parseLong(fields[3]), fields[4]));
            if (!result.encode().equals(value)) throw new IllegalArgumentException("Non-canonical receipt");
            return result;
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade player receipt", invalid); }
    }
}
