package dev.abros.rivet.core.trade;

import dev.abros.rivet.core.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Independent durable head of acknowledged Trade operations, including metadata-only commits.
 * Calls belong to the same exclusive writer as the WAL. Missing metadata is not an empty journal. */
public final class TradeAcknowledgments {
    private final Path file;
    private final TradeWal owner;
    private TradeWal.Head acknowledged;
    private boolean failed;

    private TradeAcknowledgments(Path file, TradeWal owner, TradeWal.Head acknowledged) { this.file = file; this.owner = owner; this.acknowledged = acknowledged; }
    public static TradeAcknowledgments create(Path directory, TradeWal wal) throws IOException {
        TradeFiles.requireDirectory(directory);
        Path file = directory.resolve("HEAD");
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) || wal.durableHead().sequence() != 0) throw new IOException("Trade acknowledgment initialization requires a new journal");
        var result = new TradeAcknowledgments(file, wal, TradeFiles.head(0, "0".repeat(64)));
        result.persist(result.acknowledged); return result;
    }
    public static TradeAcknowledgments open(Path directory, TradeWal wal) throws IOException {
        try {
            TradeFiles.requireDirectory(directory); Path file = directory.resolve("HEAD");
            var value = Json.parse(new String(TradeFiles.read(file, 4096), StandardCharsets.UTF_8), 4096);
            Json.keys(value, "format", "sequence", "hash");
            if (value.get("format").getAsBigDecimal().longValueExact() != 2) throw new IOException("Unsupported Trade acknowledgment format");
            var anchor = TradeFiles.head(value.get("sequence").getAsBigDecimal().longValueExact(), Json.str(value, "hash"));
            wal.requirePrefix(anchor); return new TradeAcknowledgments(file, wal, anchor);
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade acknowledgment metadata", invalid); }
    }
    public TradeWal.Head head() { return acknowledged; }
    /** Called after COMMIT force and before client ACK. Failure requires reopening/reconciling both files. */
    public void acknowledge(TradeWal wal) throws IOException {
        if (failed) throw new IOException("Trade acknowledgment result is unresolved");
        if (wal != owner) throw new IOException("Trade acknowledgment belongs to another writer");
        var next = wal.durableHead();
        if (next.sequence() < acknowledged.sequence()) throw new IOException("Trade acknowledgment cannot move backwards");
        // The writer was chain-verified on open and advances only after force; no full-log scan per click.
        persist(next); acknowledged = next;
    }
    private void persist(TradeWal.Head head) throws IOException {
        var value = new com.google.gson.JsonObject(); value.addProperty("format", 2);
        value.addProperty("sequence", head.sequence()); value.addProperty("hash", head.hash());
        try { TradeFiles.write(file, TradeWal.encodePayload(value, 4096)); }
        catch (IOException error) { failed = true; throw error; }
    }
}
