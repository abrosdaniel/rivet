package dev.abros.rivet.core.trade;

import dev.abros.rivet.core.TradeBook;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeCompactionTest {
    @TempDir Path root;
    static final UUID STORE = new UUID(10, 20);
    static final String A = new UUID(0, 1).toString(), B = new UUID(0, 2).toString();
    final Map<String, String> physical = new HashMap<>(Map.of(A, ""));
    static String seed(Path root) throws Exception {
        var book = new TradeBook(); var deal = book.create(A, "A", B, "B", false, 10, 1000, 10);
        book.edit(deal.id, A, deal.revision, List.of(new TradeBook.Item("components", 64)), 100);
        book.action(deal.id, A, deal.revision, "send", 11);
        try (var wal = new TradeWal(root.resolve("wal"))) {
            TradeAcknowledgments.create(root, wal); TradePreparation.create(root, wal);
            TradeCheckpoint.publish(root, wal, wal.head(), TradeSnapshotCodec.entries(book, Map.of(), Map.of()));
        }
        return deal.id;
    }
    private TradeRepository open() throws Exception { return TradeRepository.open(root, STORE, physical); }
    static void edit(TradeRepository repository, String id, int count, Map<String, String> physical) throws Exception {
        var view = repository.view(id); var change = new TradeMutation(view, id);
        change.edit(A, change.deal().revision, List.of(new TradeBook.Item("components", count)), 100);
        var ticket = repository.prepare(change.seal(), A, null, physical::get);
        physical.put(A, ticket.receipt()); repository.commit(ticket, physical::get);
    }
    private long segments() throws IOException {
        try (var files = Files.list(root.resolve("wal"))) { return files.filter(path -> path.toString().endsWith(".wal")).count(); }
    }
    private long generations() throws IOException {
        try (var files = Files.list(root.resolve("checkpoints"))) { return files.count(); }
    }
    @Test void boundedCompactionPreservesHistoryReceiptsAndFutureWritesAcrossRestart() throws Exception {
        String id = seed(root);
        try (var repository = open()) {
            edit(repository, id, 63, physical); repository.checkpoint();
            edit(repository, id, 62, physical); repository.checkpoint();
            assertEquals(3, generations()); assertTrue(segments() >= 3);
            var first = repository.compact(1); assertEquals(1, first.operations()); assertTrue(first.more());
        }
        try (var repository = open()) {
            repository.compact(128); assertEquals(2, generations()); assertEquals(1, segments());
            assertEquals(62, repository.deal(id).left.getFirst().count()); assertEquals(1, repository.historySize(id));
            assertEquals(64, repository.snapshot(repository.history(id, 0, 1).getFirst().snapshot()).left().getFirst().count());
            edit(repository, id, 61, physical);
        }
        try (var repository = open()) { assertEquals(61, repository.deal(id).left.getFirst().count()); }
        physical.put(A, ""); assertThrows(IOException.class, this::open, "Compaction cannot erase receipt proof");
    }
    @Test void corruptCurrentNeverDeletesTheJournalPrefix() throws Exception {
        String id = seed(root);
        try (var repository = open()) {
            edit(repository, id, 63, physical); repository.checkpoint(); long before = segments();
            Files.writeString(root.resolve("CURRENT"), "{}");
            assertThrows(IOException.class, () -> repository.compact(128)); assertEquals(before, segments());
        }
    }
    @Test void corruptSelectedBodyNeverDeletesPrefix() throws Exception {
        String id = seed(root);
        try (var repository = open()) {
            edit(repository, id, 63, physical); var current = repository.checkpoint(); long before = segments();
            Files.writeString(root.resolve("checkpoints").resolve(current.id()).resolve("state.bin"), "damaged");
            assertThrows(IOException.class, () -> repository.compact(128)); assertEquals(before, segments());
        }
    }
    @Test void changedPointerFormatAfterPlanningCannotDeleteAnyPhysicalBackup() throws Exception {
        String id = seed(root);
        try (var repository = open()) {
            edit(repository, id, 63, physical); repository.checkpoint();
            edit(repository, id, 62, physical); repository.checkpoint();
        }
        var selected = TradeCheckpoint.open(root);
        try (var wal = new TradeWal(root.resolve("wal"), 32L * 1024 * 1024, selected.descriptor().anchor())) {
            var plan = TradeCompaction.prepare(root, wal, selected);
            long segments = segments(), generations = generations();
            String original = Files.readString(root.resolve("CURRENT"));
            for (String format : List.of("3", "2.5", "null", "\"unsupported\"")) {
                var pointer = dev.abros.rivet.core.Json.parse(original);
                pointer.add("format", com.google.gson.JsonParser.parseString(format));
                Files.writeString(root.resolve("CURRENT"), pointer.toString());
                assertThrows(IOException.class, () -> plan.remove(128), format);
                assertEquals(segments, segments()); assertEquals(generations, generations());
            }
            Files.writeString(root.resolve("CURRENT"), original);
            assertTrue(plan.remove(128).operations() > 0);
        }
        try (var repository = open()) { assertEquals(62, repository.deal(id).left.getFirst().count()); }
    }
    @Test void interruptedCleanupCanReopenAndRetryWithoutChangingOwnership() throws Exception {
        String id = seed(root);
        try (var repository = open()) {
            edit(repository, id, 63, physical); repository.checkpoint();
            Thread.currentThread().interrupt();
            try { assertThrows(java.io.InterruptedIOException.class, () -> repository.compact(128)); }
            finally { Thread.interrupted(); }
        }
        try (var repository = open()) { repository.compact(128); assertEquals(63, repository.deal(id).left.getFirst().count()); }
    }
    @Test void retryCleansPartiallyDeletedRetiredGenerationOnly() throws Exception {
        String id = seed(root); Path old = root.resolve("checkpoints").resolve(TradeCheckpoint.open(root).descriptor().id());
        try (var repository = open()) {
            edit(repository, id, 63, physical); repository.checkpoint(); edit(repository, id, 62, physical); repository.checkpoint();
        }
        Path garbage = old.resolveSibling("gc-" + old.getFileName()); Files.move(old, garbage); Files.delete(garbage.resolve("state.bin"));
        try (var repository = open()) { repository.compact(128); assertFalse(Files.exists(garbage)); assertEquals(62, repository.deal(id).left.getFirst().count()); }
    }
    @Test void pendingInventoryTransferCannotStartPhysicalDeletion() throws Exception {
        String id = seed(root);
        try (var repository = open()) {
            edit(repository, id, 63, physical); repository.checkpoint();
            var change = new TradeMutation(repository.view(id), id); change.edit(A, change.deal().revision, List.of(new TradeBook.Item("components", 62)), 100);
            var pending = repository.prepare(change.seal(), A, null, physical::get); long before = segments();
            assertThrows(IOException.class, () -> repository.compact(128)); assertEquals(before, segments());
            repository.abort(pending, true, physical::get);
        }
    }
}
