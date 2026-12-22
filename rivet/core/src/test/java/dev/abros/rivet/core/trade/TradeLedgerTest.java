package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.TradeJournal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeLedgerTest {
    @TempDir Path root;
    final UUID store = UUID.randomUUID();
    final String player = UUID.randomUUID().toString();
    final Map<String, String> physical = new HashMap<>(Map.of(player, ""));
    static final class State implements TradeLedger.Reducer {
        int count, commits;
        boolean rejectCommit;
        final Map<String, TradeJournal.Drop> drops = new HashMap<>();
        @Override public void commit(UUID transaction, JsonObject mutation, TradeWal.Location preparation) throws IOException {
            if (rejectCommit) throw new IOException("injected reducer failure");
            count += mutation.get("count").getAsInt(); commits++;
        }
        @Override public void rejectDrop(TradeJournal.Drop drop) { drops.put(drop.entity(), drop); }
    }
    record Opened(TradeWal wal, TradeLedger ledger, State state, TradePreparation preparation) implements AutoCloseable {
        @Override public void close() throws IOException { wal.close(); }
    }
    private Opened open() throws IOException { return open(new TradeWal.Head(0, "0".repeat(64)), Map.of(), Map.of(), new State()); }
    private Opened open(TradeWal.Head base, Map<String, TradeReceipt> receipts, Map<String, TradeJournal.Drop> drops, State state) throws IOException {
        var wal = new TradeWal(root.resolve("wal"), 1024 * 1024, base);
        try {
            boolean fresh = !Files.exists(root.resolve("HEAD"));
            var head = fresh ? TradeAcknowledgments.create(root, wal) : TradeAcknowledgments.open(root, wal);
            var preparation = fresh ? TradePreparation.create(root, wal) : TradePreparation.open(root, wal);
            return new Opened(wal, TradeLedger.open(store, wal, head, preparation, receipts, drops, physical, state), state, preparation);
        } catch (IOException | RuntimeException error) { wal.close(); throw error; }
    }
    private TradeLedger.Ticket prepare(Opened opened, TradeJournal.Drop drop) throws IOException {
        return opened.ledger().prepare(UUID.randomUUID(), player, mutation(64), drop, physical::get);
    }
    private static JsonObject mutation(int count) { var value = new JsonObject(); value.addProperty("count", count); return value; }
    private TradeJournal.Drop drop() { return new TradeJournal.Drop(UUID.randomUUID().toString(), "minecraft:overworld", 256, -256); }
    private String read(String who) { return physical.getOrDefault(who, ""); }
    private Path segment() throws IOException { try (var files = Files.list(root.resolve("wal"))) { return files.filter(p -> p.toString().endsWith(".wal")).findFirst().orElseThrow(); } }

    @Test void receiptBindsStoreTransactionSequenceAndHashWithStrictParsing() throws Exception {
        var receipt = new TradeReceipt(store, UUID.randomUUID(), new TradeWal.Head(1, "a".repeat(64)));
        assertEquals(receipt, TradeReceipt.parse(receipt.encode()));
        assertThrows(IOException.class, () -> TradeReceipt.parse(receipt.encode().replace(":1:", ":01:")));
        assertThrows(IOException.class, () -> TradeReceipt.parse(receipt.encode().replace("2:", "3:")));
        assertThrows(IOException.class, () -> TradeReceipt.parse(UUID.randomUUID().toString()));
        assertThrows(IOException.class, () -> TradeReceipt.parse(receipt.encode().toUpperCase(java.util.Locale.ROOT)));
    }

    @Test void preparationCannotCheckpointOrCommitBeforeDurablePlayerReceipt() throws Exception {
        try (var opened = open()) {
            var ticket = prepare(opened, null);
            assertThrows(IOException.class, opened.ledger()::stableCut);
            assertThrows(IOException.class, () -> opened.ledger().commit(ticket, this::read));
            assertEquals(0, opened.state().count);
            physical.put(player, ticket.receipt()); opened.ledger().commit(ticket, this::read);
            assertEquals(64, opened.state().count); assertEquals(2, opened.ledger().stableCut().head().sequence());
            assertThrows(IOException.class, () -> opened.ledger().commit(ticket, this::read));
        }
    }

    @Test void preparedMutationDoesNotBorrowTheCallersMutableTree() throws Exception {
        try (var opened = open()) {
            var payload = mutation(64);
            var ticket = opened.ledger().prepare(UUID.randomUUID(), player, payload, null, physical::get);
            payload.addProperty("count", 9000); physical.put(player, ticket.receipt()); opened.ledger().commit(ticket, this::read);
            assertEquals(64, opened.state().count);
        }
        try (var reopened = open()) { assertEquals(64, reopened.state().count); }
    }

    @Test void abortPersistsDropRejectionBeforeItsTerminalDecision() throws Exception {
        try (var opened = open()) {
            var drop = drop(); var ticket = prepare(opened, drop); opened.ledger().abort(ticket, false, this::read);
            var kinds = new ArrayList<TradeWal.Kind>(); opened.wal().replay(entry -> kinds.add(entry.kind()));
            assertEquals(List.of(TradeWal.Kind.PREPARE, TradeWal.Kind.REJECT_DROP, TradeWal.Kind.ABORT), kinds);
            assertEquals(Map.of(drop.entity(), drop), opened.ledger().rejectedDrops()); assertEquals(0, opened.state().count);
            assertEquals(3, opened.ledger().stableCut().head().sequence());
        }
    }

    @Test void explicitUnmaterializedAbortDoesNotCreateATombstone() throws Exception {
        try (var opened = open()) {
            var ticket = prepare(opened, drop()); opened.ledger().abort(ticket, true, this::read);
            assertTrue(opened.ledger().rejectedDrops().isEmpty()); assertEquals(2, opened.ledger().stableCut().head().sequence());
        }
        try (var reopened = open()) { assertTrue(reopened.ledger().rejectedDrops().isEmpty()); }
    }

    @Test void receiptAlreadySavedCannotBeAbortedOrReplacedWithAnUnknownReceipt() throws Exception {
        try (var opened = open()) {
            var ticket = prepare(opened, null); physical.put(player, ticket.receipt());
            assertThrows(IOException.class, () -> opened.ledger().abort(ticket, false, this::read));
            String valid = ticket.receipt(); physical.put(player, new TradeReceipt(UUID.randomUUID(), UUID.randomUUID(), ticket.prepared()).encode());
            assertThrows(IOException.class, () -> opened.ledger().abort(ticket, false, this::read));
            physical.put(player, valid); opened.ledger().commit(ticket, this::read); assertEquals(64, opened.state().count);
        }
    }

    @Test void unsavedPreparationRecoversToAbortAndRetainsDropAcrossRepeatedRecovery() throws Exception {
        var drop = drop();
        try (var opened = open()) { prepare(opened, drop); }
        TradeWal.Head after;
        try (var reopened = open()) {
            assertEquals(0, reopened.state().count); assertEquals(Map.of(drop.entity(), drop), reopened.ledger().rejectedDrops());
            after = reopened.ledger().stableCut().head();
        }
        try (var reopened = open()) { assertEquals(after, reopened.ledger().stableCut().head()); assertEquals(0, reopened.state().count); }
    }

    @Test void savedPreparationRecoversToOneCommitAndReplaysExactlyOncePerFreshProjection() throws Exception {
        try (var opened = open()) { var ticket = prepare(opened, null); physical.put(player, ticket.receipt()); }
        for (int i = 0; i < 2; i++) try (var reopened = open()) {
            assertEquals(64, reopened.state().count); assertEquals(1, reopened.state().commits);
            assertEquals(2, reopened.ledger().stableCut().head().sequence());
        }
    }

    @Test void metadataPreparationRecoversWithoutInventingAPlayerReceipt() throws Exception {
        try (var opened = open()) { opened.ledger().prepare(UUID.randomUUID(), "", mutation(1), null, physical::get); }
        try (var reopened = open()) { assertEquals(1, reopened.state().count); assertTrue(reopened.ledger().playerReceipts().isEmpty()); }
    }

    @Test void partialTailIsDiscardedOnlyAfterEveryPhysicalReceiptIsAccountedFor() throws Exception {
        try (var opened = open()) { var ticket = prepare(opened, null); physical.put(player, ticket.receipt()); }
        Files.write(segment(), new byte[]{1, 2, 3}, StandardOpenOption.APPEND);
        try (var reopened = open()) { assertEquals(64, reopened.state().count); assertTrue(reopened.wal().incompleteTail().isEmpty()); }
    }

    @Test void completePreparationSuffixLossIsDetectedDespiteAnOldAcknowledgedHead() throws Exception {
        try (var opened = open()) { var ticket = prepare(opened, null); physical.put(player, ticket.receipt()); }
        Path segment = segment(); Files.write(segment, new byte[0], StandardOpenOption.TRUNCATE_EXISTING);
        byte[] oldHead = Files.readAllBytes(root.resolve("HEAD"));
        assertThrows(IOException.class, this::open);
        assertEquals(0, Files.size(segment)); assertArrayEquals(oldHead, Files.readAllBytes(root.resolve("HEAD")));
    }

    @Test void completeCommitBeforeHeadAckIsRecoveredWithoutDuplicateOwnership() throws Exception {
        try (var opened = open()) {
            var ticket = prepare(opened, null); physical.put(player, ticket.receipt());
            opened.wal().append(TradeWal.Kind.COMMIT, ticket.transaction(), new JsonObject());
        }
        try (var reopened = open()) { assertEquals(64, reopened.state().count); assertEquals(2, reopened.ledger().stableCut().head().sequence()); }
    }

    @Test void acknowledgedCommitCannotDisappearAtAWholeRecordBoundary() throws Exception {
        try (var opened = open()) { var ticket = prepare(opened, null); physical.put(player, ticket.receipt()); opened.ledger().commit(ticket, this::read); }
        Files.write(segment(), new byte[0], StandardOpenOption.TRUNCATE_EXISTING);
        assertThrows(IOException.class, this::open);
    }

    @Test void committedOwnershipCannotUseMissingOrOlderPlayerData() throws Exception {
        try (var opened = open()) { var ticket = prepare(opened, null); physical.put(player, ticket.receipt()); opened.ledger().commit(ticket, this::read); }
        physical.clear(); assertThrows(IOException.class, this::open);
        physical.put(player, UUID.randomUUID().toString()); assertThrows(IOException.class, this::open);
    }

    @Test void durableDropRejectionConflictingWithAPlayerSaveStopsRecovery() throws Exception {
        try (var opened = open()) {
            var ticket = prepare(opened, drop());
            opened.wal().append(TradeWal.Kind.REJECT_DROP, ticket.transaction(), new JsonObject()); physical.put(player, ticket.receipt());
        }
        byte[] before = Files.readAllBytes(segment()); assertThrows(IOException.class, this::open); assertArrayEquals(before, Files.readAllBytes(segment()));
    }

    @Test void overlappingPreparationsAndDecisionsWithoutMatchingPrepareAreRejected() throws Exception {
        try (var opened = open()) { prepare(opened, null); opened.wal().append(TradeWal.Kind.COMMIT, UUID.randomUUID(), new JsonObject()); }
        assertThrows(IOException.class, this::open);
    }

    @Test void stableCutCannotSurviveALaterMutationEvenIfThatMutationAborts() throws Exception {
        try (var opened = open()) {
            var cut = opened.ledger().stableCut(); var ticket = prepare(opened, null); opened.ledger().abort(ticket, false, this::read);
            assertThrows(IOException.class, () -> opened.ledger().checkpoint(root, cut, List.of()));
            assertFalse(Files.exists(root.resolve("CURRENT")));
        }
    }

    @Test void checkpointSourceCannotMutateTheReentrantWriter() throws Exception {
        try (var opened = open()) {
            var cut = opened.ledger().stableCut();
            var checkpoint = opened.ledger().checkpointFrom(root, cut, sink -> {
                assertThrows(IOException.class, () -> prepare(opened, null));
                assertThrows(IOException.class, opened.ledger()::stableCut);
                sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.META, "fixture", mutation(0)));
            });
            assertEquals(cut.head(), checkpoint.descriptor().anchor());
            assertEquals(cut.head(), opened.ledger().stableCut().head());
            assertNull(opened.preparation().anchor());
        }
    }

    @Test void checkpointSourceFailureReleasesItsGuardWithoutChangingOwnership() throws Exception {
        try (var opened = open()) {
            var previous = opened.ledger().checkpoint(root, opened.ledger().stableCut(), List.of());
            assertThrows(IOException.class, () -> opened.ledger().checkpointFrom(root, opened.ledger().stableCut(), sink -> {
                sink.accept(new TradeCheckpoint.Entry(TradeCheckpoint.Table.META, "fixture", mutation(64)));
                throw new IOException("injected source failure");
            }));
            assertEquals(previous.descriptor(), TradeCheckpoint.open(root).descriptor());
            var ticket = prepare(opened, null); physical.put(player, ticket.receipt()); opened.ledger().commit(ticket, this::read);
            assertEquals(64, opened.state().count);
        }
    }

    @Test void checkpointRetainsLatestPlayerReceiptsAfterOldSegmentsAreRemoved() throws Exception {
        TradeWal.Head base; Map<String, TradeReceipt> receipts;
        try (var opened = open()) {
            var ticket = prepare(opened, null); physical.put(player, ticket.receipt()); opened.ledger().commit(ticket, this::read);
            var checkpoint = opened.ledger().checkpoint(root, opened.ledger().stableCut(), List.of());
            base = checkpoint.descriptor().anchor(); receipts = opened.ledger().playerReceipts();
            var entries = new ArrayList<TradeCheckpoint.Entry>(); checkpoint.replay(entries::add);
            assertEquals(1, entries.size()); assertEquals(TradeCheckpoint.Table.PLAYER_RECEIPT, entries.getFirst().table());
            assertEquals(ticket.receipt(), entries.getFirst().value().get("receipt").getAsString());
        }
        try (var files = Files.list(root.resolve("wal"))) {
            for (var file : files.filter(path -> path.getFileName().toString().matches("[0-9]+\\.wal")).toList())
                if (Long.parseLong(file.getFileName().toString().substring(0, 20)) <= base.sequence()) Files.delete(file);
        }
        var state = new State(); state.count = 64;
        try (var reopened = open(base, receipts, Map.of(), state)) { assertEquals(64, reopened.state().count); assertEquals(0, reopened.state().commits); }
        physical.clear(); assertThrows(IOException.class, () -> open(base, receipts, Map.of(), new State()));
    }

    @Test void unknownOrMalformedPhysicalReceiptsNeverBecomeAnEmptyLegacyReceipt() throws Exception {
        physical.put(player, "3:future-format"); assertThrows(IOException.class, this::open);
        physical.put(player, "2:broken"); assertThrows(IOException.class, this::open);
    }

    @Test void reducerFailureAfterDurableCommitQuarantinesWriterAndReplaysOnFreshState() throws Exception {
        try (var opened = open()) {
            var ticket = prepare(opened, null); physical.put(player, ticket.receipt()); opened.state().rejectCommit = true;
            assertThrows(IOException.class, () -> opened.ledger().commit(ticket, this::read));
            assertThrows(IOException.class, opened.ledger()::stableCut);
            assertThrows(IOException.class, () -> prepare(opened, null));
        }
        try (var reopened = open()) { assertEquals(64, reopened.state().count); assertEquals(1, reopened.state().commits); }
    }

    @Test void missingBaselinePlayerFileRefusesPreparationBeforeAnyWalMutation() throws Exception {
        try (var opened = open()) {
            physical.clear(); var before = opened.wal().head();
            assertThrows(IOException.class, () -> prepare(opened, null));
            assertEquals(before, opened.wal().head()); assertEquals(before, opened.ledger().stableCut().head());
        }
    }

    @Test void missingPendingPlayerFileIsNotAnEmptyReceiptAndDoesNotAbort() throws Exception {
        try (var opened = open()) { prepare(opened, drop()); }
        physical.clear(); byte[] before = Files.readAllBytes(segment());
        assertThrows(IOException.class, this::open); assertArrayEquals(before, Files.readAllBytes(segment()));
    }

    @Test void savedWorldDropSuffixLossIsDetectedBeforeAnyPlayerSave() throws Exception {
        try (var opened = open()) { prepare(opened, drop()); }
        // The durable world could now own an item while its player's original receipt is unchanged.
        assertEquals("", physical.get(player)); Files.write(segment(), new byte[0], StandardOpenOption.TRUNCATE_EXISTING);
        assertThrows(IOException.class, this::open);
    }

    @Test void failedIndependentAnchorDoesNotReturnATicketOrPermitWorldEffects() throws Exception {
        try (var opened = open()) {
            failPreparationWrite(opened.preparation());
            assertThrows(IOException.class, () -> prepare(opened, drop()));
            assertEquals(0, opened.state().count); assertThrows(IOException.class, opened.ledger()::stableCut);
            assertEquals("", physical.get(player));
        }
        try (var reopened = open()) { assertEquals(0, reopened.state().count); assertEquals(1, reopened.ledger().rejectedDrops().size()); }
    }

    @Test void failedAnchorClearAfterHeadAckQuarantinesUntilIdempotentRecovery() throws Exception {
        try (var opened = open()) {
            var ticket = prepare(opened, null); physical.put(player, ticket.receipt()); failPreparationWrite(opened.preparation());
            assertThrows(IOException.class, () -> opened.ledger().commit(ticket, this::read));
            assertEquals(64, opened.state().count); assertThrows(IOException.class, opened.ledger()::stableCut);
        }
        try (var reopened = open()) { assertEquals(64, reopened.state().count); assertNull(reopened.preparation().anchor()); }
    }

    @Test void overlappingPreparationsCannotBeMadeStableByALaterCommit() throws Exception {
        try (var opened = open()) {
            prepare(opened, null); var records = new ArrayList<TradeWal.Entry>(); opened.wal().replay(records::add);
            opened.wal().append(TradeWal.Kind.PREPARE, UUID.randomUUID(), records.getFirst().payload());
        }
        assertThrows(IOException.class, this::open);
    }

    private void failPreparationWrite(TradePreparation preparation) throws Exception {
        // Fail only the next metadata destination. The original durable anchor remains intact.
        Path invalid = root.resolve("invalid-metadata-target"); Files.createDirectory(invalid);
        var field = TradePreparation.class.getDeclaredField("file"); field.setAccessible(true); field.set(preparation, invalid);
    }
}
