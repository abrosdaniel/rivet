package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeJournal;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Single-writer transaction/receipt protocol. The reducer is private staged state until open
 * succeeds; it must not publish item ownership or perform world/SQL effects while replaying.
 * Not used by ServerTrades until the repository and native recovery matrix are verified. */
public final class TradeLedger {
    public interface Reducer {
        void commit(UUID transaction, JsonObject mutation, TradeWal.Location preparation) throws IOException;
        void rejectDrop(TradeJournal.Drop drop) throws IOException;
    }
    @FunctionalInterface public interface ReceiptReader { String read(String player) throws IOException; }
    public record Ticket(UUID transaction, String player, String receipt, TradeWal.Head prepared) {}
    /** Only this ledger can issue a cut, after acknowledged COMMIT/ABORT and no pending owner. */
    public static final class StableCut {
        private final TradeLedger owner;
        private final TradeWal.Head head;
        private StableCut(TradeLedger owner, TradeWal.Head head) { this.owner = owner; this.head = head; }
        public TradeWal.Head head() { return head; }
    }
    private record Pending(Ticket ticket, JsonObject mutation, TradeJournal.Drop drop, TradeWal.Location location) {}
    private final UUID store;
    private final TradeWal wal;
    private final TradeAcknowledgments acknowledgments;
    private final TradePreparation preparation;
    private final Reducer reducer;
    private final Map<String, TradeReceipt> receipts;
    private final Map<String, TradeJournal.Drop> rejected;
    private TradeWal.Head expectedHead;
    private Pending pending;
    private Ticket lastPreparation;
    private boolean dropRejected, failed, checkpointing;

    private TradeLedger(UUID store, TradeWal wal, TradeAcknowledgments acknowledgments, TradePreparation preparation, Reducer reducer,
                        Map<String, TradeReceipt> checkpointReceipts, Map<String, TradeJournal.Drop> checkpointDrops) {
        this.store = Objects.requireNonNull(store); this.wal = Objects.requireNonNull(wal);
        this.acknowledgments = Objects.requireNonNull(acknowledgments); this.reducer = Objects.requireNonNull(reducer);
        this.preparation = Objects.requireNonNull(preparation);
        receipts = new HashMap<>(checkpointReceipts); rejected = new HashMap<>(checkpointDrops); expectedHead = wal.head();
    }

    /** The adapter must enumerate all player files, including players absent from the retained WAL.
     * Otherwise removal of an entire unacknowledged PREPARE suffix could go undetected. Missing
     * or unreadable player data is not an empty receipt; the adapter must throw before this call. */
    public static TradeLedger open(UUID store, TradeWal wal, TradeAcknowledgments acknowledgments, TradePreparation preparation,
                                   Map<String, TradeReceipt> checkpointReceipts,
                                   Map<String, TradeJournal.Drop> checkpointDrops,
                                   Map<String, String> physicalReceipts, Reducer reducer) throws IOException {
        var result = new TradeLedger(store, wal, acknowledgments, preparation, reducer, checkpointReceipts, checkpointDrops);
        try {
            result.validateCheckpoint();
            wal.replay(entry -> {
                try { result.replay(entry); }
                catch (IOException error) { throw new UncheckedIOException(error); }
            });
            var anchor = preparation.anchor();
            if (anchor != null && (result.lastPreparation == null || !anchor.transaction().equals(result.lastPreparation.transaction())
                    || !anchor.head().equals(result.lastPreparation.prepared()))) throw new IOException("Trade preparation anchor has no matching intent");
            result.verifyPhysicalReceipts(physicalReceipts);
            // No persisted anchor was lost. Only now may a partial append be removed and the
            // durable pending decision completed. Every failure above leaves the disk untouched.
            if (wal.incompleteTail().isPresent()) wal.discardIncompleteTail(wal.head().sequence());
            if (result.pending != null) {
                var ticket = result.pending.ticket();
                boolean saved = ticket.player().isEmpty() || ticket.receipt().equals(physicalReceipts.get(ticket.player()));
                if (saved) result.finishCommit();
                else result.finishAbort(false);
            }
            result.acknowledge(); result.expectedHead = wal.head();
            return result;
        } catch (UncheckedIOException error) { throw error.getCause(); }
        catch (RuntimeException invalid) { throw new IOException("Invalid Trade ledger state", invalid); }
    }

    private void validateCheckpoint() throws IOException {
        if (acknowledgments.head().sequence() < wal.base().sequence()) throw new IOException("Checkpoint exceeds the acknowledged Trade head");
        for (var entry : receipts.entrySet()) {
            player(entry.getKey()); var receipt = entry.getValue();
            if (!store.equals(receipt.store()) || receipt.prepared().sequence() > wal.base().sequence())
                throw new IOException("Invalid Trade checkpoint player receipt");
        }
        for (var entry : rejected.entrySet()) {
            validateDrop(entry.getValue());
            if (!entry.getKey().equals(entry.getValue().entity())) throw new IOException("Invalid Trade checkpoint drop");
        }
    }

    private void replay(TradeWal.Entry entry) throws IOException {
        if ((entry.kind() == TradeWal.Kind.PREPARE || entry.kind() == TradeWal.Kind.REJECT_DROP)
                && entry.sequence() == acknowledgments.head().sequence())
            throw new IOException("Trade acknowledgment contains unresolved ownership");
        switch (entry.kind()) {
            case PREPARE -> {
                if (pending != null) throw new IOException("Overlapping Trade preparations");
                var value = entry.payload(); Json.keys(value, "player", "mutation", "drop");
                String player = Json.str(value, "player"); if (!player.isEmpty()) player(player);
                var mutation = value.getAsJsonObject("mutation");
                if (mutation == null) throw new IOException("Missing Trade mutation");
                var drop = value.has("drop") ? Json.GSON.fromJson(value.get("drop"), TradeJournal.Drop.class) : null;
                validateDrop(drop);
                if (drop != null && (player.isEmpty() || rejected.containsKey(drop.entity()))) throw new IOException("Invalid Trade drop preparation");
                String receipt = player.isEmpty() ? "" : new TradeReceipt(store, entry.transaction(), entry.head()).encode();
                pending = new Pending(new Ticket(entry.transaction(), player, receipt, entry.head()), mutation.deepCopy(), drop, entry.location()); dropRejected = false;
                lastPreparation = pending.ticket();
            }
            case COMMIT -> {
                requirePending(entry.transaction()); Json.keys(entry.payload());
                if (dropRejected) throw new IOException("Rejected Trade drop cannot commit");
                applyCommit();
            }
            case REJECT_DROP -> {
                requirePending(entry.transaction()); Json.keys(entry.payload());
                if (pending.drop() == null || dropRejected) throw new IOException("Invalid Trade drop rejection");
                applyRejection();
            }
            case ABORT -> {
                requirePending(entry.transaction()); Json.keys(entry.payload(), "unmaterialized");
                var field = entry.payload().get("unmaterialized");
                if (field == null || !field.isJsonPrimitive() || !field.getAsJsonPrimitive().isBoolean()) throw new IOException("Invalid Trade abort decision");
                boolean unmaterialized = field.getAsBoolean();
                if (pending.drop() != null && !dropRejected && !unmaterialized) throw new IOException("Trade abort is missing its durable drop rejection");
                if (unmaterialized && dropRejected) throw new IOException("Trade abort has conflicting drop decisions");
                pending = null; dropRejected = false;
            }
        }
    }

    private void verifyPhysicalReceipts(Map<String, String> physical) throws IOException {
        if (pending != null && !pending.ticket().player().isEmpty() && !physical.containsKey(pending.ticket().player()))
            throw new IOException("Trade pending player file is missing; restore consistent player data before recovery");
        for (var entry : physical.entrySet()) {
            player(entry.getKey()); String raw = entry.getValue();
            if (raw == null) throw new IOException("Unreadable Trade player receipt");
            if (!raw.startsWith("2:")) { legacyReceipt(raw); continue; } // Never evidence for a v2 transfer.
            var found = TradeReceipt.parse(raw);
            boolean isPending = pending != null && entry.getKey().equals(pending.ticket().player()) && raw.equals(pending.ticket().receipt());
            if (!store.equals(found.store()) || !isPending && !found.equals(receipts.get(entry.getKey())))
                throw new IOException("Trade player receipt is absent from the durable journal or checkpoint");
            if (isPending && dropRejected) throw new IOException("Trade player receipt conflicts with a durable drop rejection");
        }
        for (var entry : receipts.entrySet()) {
            String raw = physical.get(entry.getKey());
            boolean isPending = pending != null && entry.getKey().equals(pending.ticket().player()) && pending.ticket().receipt().equals(raw);
            if (!isPending && !entry.getValue().encode().equals(raw)) throw new IOException("Trade player data differs from committed ownership");
        }
    }

    public synchronized Ticket prepare(UUID transaction, String player, JsonObject mutation, TradeJournal.Drop drop, ReceiptReader reader) throws IOException {
        writable();
        if (pending != null) throw new IOException("Unresolved Trade transfer");
        if (transaction == null || player == null || mutation == null) throw new IllegalArgumentException("Missing Trade preparation field");
        if (!player.isEmpty()) player(player); validateDrop(drop);
        if (!player.isEmpty()) verifyBaseline(player, reader.read(player));
        if (drop != null && (player.isEmpty() || rejected.containsKey(drop.entity()))) throw new IOException("Invalid Trade drop preparation");
        var payload = new JsonObject(); payload.addProperty("player", player); payload.add("mutation", mutation.deepCopy());
        if (drop != null) payload.add("drop", Json.GSON.toJsonTree(drop));
        append(TradeWal.Kind.PREPARE, transaction, payload);
        String receipt = player.isEmpty() ? "" : new TradeReceipt(store, transaction, expectedHead).encode();
        var ticket = new Ticket(transaction, player, receipt, expectedHead);
        pending = new Pending(ticket, mutation.deepCopy(), drop, wal.lastLocation()); dropRejected = false; lastPreparation = ticket;
        try { preparation.record(wal, transaction); }
        catch (IOException | RuntimeException error) { failed = true; throw error; }
        return ticket;
    }

    /** Reader reads the durable player file, after the adapter's native save+sync boundary.
     * A false/missing receipt or IO error cannot be converted to a successful client ACK. */
    public synchronized void commit(Ticket ticket, ReceiptReader reader) throws IOException {
        writable(); requireTicket(ticket);
        if (!ticket.player().isEmpty() && !ticket.receipt().equals(reader.read(ticket.player()))) throw new IOException("Trade inventory save is not durably acknowledged");
        try { finishCommit(); acknowledge(); }
        catch (IOException | RuntimeException error) { failed = true; throw error; }
    }

    /** Use unmaterialized only before any item entity insertion or native entity-storage write.
     * Recovery never assumes this; it persists a tombstone before aborting a possible world drop. */
    public synchronized void abort(Ticket ticket, boolean unmaterialized, ReceiptReader reader) throws IOException {
        writable(); requireTicket(ticket);
        if (!ticket.player().isEmpty()) {
            String physical = reader.read(ticket.player());
            if (ticket.receipt().equals(physical)) throw new IOException("Durably saved Trade transfer cannot abort");
            verifyBaseline(ticket.player(), physical);
        }
        try { finishAbort(unmaterialized); acknowledge(); }
        catch (IOException | RuntimeException error) { failed = true; throw error; }
    }

    private void finishCommit() throws IOException {
        if (dropRejected) throw new IOException("Rejected Trade drop cannot commit");
        append(TradeWal.Kind.COMMIT, pending.ticket().transaction(), new JsonObject()); applyCommit();
    }
    private void applyCommit() throws IOException {
        var ticket = pending.ticket(); reducer.commit(ticket.transaction(), pending.mutation().deepCopy(), pending.location());
        if (!ticket.player().isEmpty()) receipts.put(ticket.player(), TradeReceipt.parse(ticket.receipt()));
        pending = null; dropRejected = false;
    }
    private void finishAbort(boolean unmaterialized) throws IOException {
        if (unmaterialized && dropRejected) throw new IOException("Trade drop was already rejected durably");
        if (pending.drop() != null && !unmaterialized && !dropRejected) {
            append(TradeWal.Kind.REJECT_DROP, pending.ticket().transaction(), new JsonObject()); applyRejection();
        }
        var payload = new JsonObject(); payload.addProperty("unmaterialized", unmaterialized);
        append(TradeWal.Kind.ABORT, pending.ticket().transaction(), payload); pending = null; dropRejected = false;
    }
    private void applyRejection() throws IOException {
        var drop = pending.drop(); reducer.rejectDrop(drop); rejected.put(drop.entity(), drop); dropRejected = true;
    }
    private void acknowledge() throws IOException { acknowledgments.acknowledge(wal); preparation.clear(wal, acknowledgments); }
    private void append(TradeWal.Kind kind, UUID transaction, JsonObject payload) throws IOException {
        try { wal.append(kind, transaction, payload); expectedHead = wal.head(); }
        catch (IOException | RuntimeException error) { failed = true; throw error; }
    }
    private void requirePending(UUID transaction) throws IOException {
        if (pending == null || !pending.ticket().transaction().equals(transaction)) throw new IOException("Trade decision has no matching preparation");
    }
    private void requireTicket(Ticket ticket) throws IOException {
        if (pending == null || !pending.ticket().equals(ticket)) throw new IOException("Trade ticket is no longer pending");
    }
    private void writable() throws IOException {
        if (failed || checkpointing || !expectedHead.equals(wal.durableHead())) throw new IOException("Trade ledger requires recovery or completion of its checkpoint before another mutation");
    }
    private static void player(String player) throws IOException {
        try { if (!UUID.fromString(player).toString().equals(player)) throw new IllegalArgumentException(); }
        catch (RuntimeException invalid) { throw new IOException("Invalid Trade player identity", invalid); }
    }
    private static void legacyReceipt(String value) throws IOException {
        if (!value.isEmpty()) player(value); // Legacy receipt is a random UUID, never arbitrary future-format data.
    }
    private void verifyBaseline(String player, String physical) throws IOException {
        var previous = receipts.get(player);
        if (previous != null ? !previous.encode().equals(physical) : physical == null || physical.startsWith("2:"))
            throw new IOException("Trade player file is missing or differs from known ownership");
        if (previous == null) legacyReceipt(physical);
    }
    private static void validateDrop(TradeJournal.Drop drop) throws IOException {
        try {
            if (drop != null && (drop.dimension().isBlank() || drop.dimension().length() > 256 || !UUID.fromString(drop.entity()).toString().equals(drop.entity())))
                throw new IOException("Invalid Trade drop identity");
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade drop identity", invalid); }
    }

    public synchronized StableCut stableCut() throws IOException {
        writable();
        if (pending != null || preparation.anchor() != null || !expectedHead.equals(acknowledgments.head())) throw new IOException("Trade checkpoint requires stable acknowledged ownership");
        return new StableCut(this, expectedHead);
    }
    /** Application entries exclude DROP and PLAYER_RECEIPT; the protocol appends these itself.
     * The caller keeps its reducer snapshot immutable throughout this writer-locked operation. */
    public synchronized TradeCheckpoint checkpoint(Path root, StableCut cut, Iterable<TradeCheckpoint.Entry> application) throws IOException {
        return checkpointFrom(root, cut, sink -> { for (var entry : application) sink.accept(entry); });
    }
    public synchronized TradeCheckpoint checkpointFrom(Path root, StableCut cut, TradeCheckpoint.EntrySource application) throws IOException {
        writable();
        if (cut == null || cut.owner != this || !cut.head.equals(stableCut().head())) throw new IOException("Stale Trade checkpoint cut");
        checkpointing = true;
        try {
            return TradeCheckpoint.publishFrom(root, wal, cut.head, sink -> {
                application.forEach(entry -> {
                    if (entry.table() == TradeCheckpoint.Table.PLAYER_RECEIPT || entry.table() == TradeCheckpoint.Table.DROP)
                        throw new IllegalArgumentException("Trade protocol owns checkpoint receipts and drop tombstones");
                    sink.accept(entry);
                });
                receipts.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                    var value = new JsonObject(); value.addProperty("receipt", entry.getValue().encode());
                    sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.PLAYER_RECEIPT, entry.getKey(), value));
                });
                rejected.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                        sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.DROP, entry.getKey(), Json.GSON.toJsonTree(entry.getValue()).getAsJsonObject())));
            });
        } finally { checkpointing = false; }
    }
    public synchronized Map<String, TradeReceipt> playerReceipts() { return Map.copyOf(receipts); }
    public synchronized Map<String, TradeJournal.Drop> rejectedDrops() { return Map.copyOf(rejected); }
}
