package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;

/** Independent anchor forced before a prepared transfer may touch player/world storage.
 * In particular a saved world drop can precede its player receipt, even in an unloaded chunk. */
public final class TradePreparation {
    public record Anchor(UUID transaction, TradeWal.Head head) {}
    private final Path file;
    private final TradeWal owner;
    private Anchor anchor;
    private boolean failed;
    private TradePreparation(Path file, TradeWal owner, Anchor anchor) { this.file = file; this.owner = owner; this.anchor = anchor; }
    public Anchor anchor() { return anchor; }
    public static TradePreparation create(Path root, TradeWal wal) throws IOException {
        TradeFiles.requireDirectory(root); Path file = root.resolve("PREPARED");
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) || wal.durableHead().sequence() != 0) throw new IOException("Trade preparation initialization requires a new journal");
        var result = new TradePreparation(file, wal, null); result.persist(null); return result;
    }
    public static TradePreparation open(Path root, TradeWal wal) throws IOException {
        try {
            TradeFiles.requireDirectory(root); Path file = root.resolve("PREPARED");
            var value = Json.parse(new String(TradeFiles.read(file, 4096), StandardCharsets.UTF_8), 4096);
            Json.keys(value, "format", "transaction", "sequence", "hash");
            if (value.get("format").getAsBigDecimal().longValueExact() != 2) throw new IOException("Unsupported Trade preparation format");
            var head = TradeFiles.head(value.get("sequence").getAsBigDecimal().longValueExact(), Json.str(value, "hash"));
            String transaction = Json.str(value, "transaction"); Anchor anchor = null;
            if (head.sequence() == 0) {
                if (!transaction.isEmpty()) throw new IOException("Invalid empty Trade preparation");
            } else {
                var id = UUID.fromString(transaction);
                if (!id.toString().equals(transaction) || head.sequence() <= wal.base().sequence()) throw new IOException("Invalid Trade preparation anchor");
                wal.requirePrefix(head); anchor = new Anchor(id, head);
            }
            return new TradePreparation(file, wal, anchor);
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade preparation metadata", invalid); }
    }
    public void record(TradeWal wal, UUID transaction) throws IOException {
        owned(wal); if (anchor != null || transaction == null) throw new IOException("Trade preparation is unresolved");
        var head = wal.durableHead(); if (head.sequence() == 0) throw new IOException("Trade preparation requires a durable PREPARE");
        var next = new Anchor(transaction, head); persist(next); anchor = next;
    }
    /** HEAD must already acknowledge the terminal decision. A failure leaves the anchor in doubt
     * and requires reopening; never let another PREPARE overwrite unresolved recovery evidence. */
    public void clear(TradeWal wal, TradeAcknowledgments acknowledgments) throws IOException {
        owned(wal);
        if (!wal.durableHead().equals(acknowledgments.head())) throw new IOException("Trade preparation cannot clear before the durable HEAD");
        if (anchor == null) return;
        if (wal.head().sequence() <= anchor.head().sequence()) throw new IOException("Trade preparation has no terminal decision");
        persist(null); anchor = null;
    }
    private void owned(TradeWal wal) throws IOException {
        if (failed || wal != owner) throw new IOException("Trade preparation requires recovery by its owner");
    }
    private void persist(Anchor next) throws IOException {
        var value = new JsonObject(); value.addProperty("format", 2);
        value.addProperty("transaction", next == null ? "" : next.transaction().toString());
        value.addProperty("sequence", next == null ? 0 : next.head().sequence());
        value.addProperty("hash", next == null ? "0".repeat(64) : next.head().hash());
        try { TradeFiles.write(file, TradeWal.encodePayload(value, 4096)); }
        catch (IOException error) { failed = true; throw error; }
    }
}
