package dev.abros.rivet.core.trade;

import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeBook;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeRepositoryTest {
    @TempDir Path root;
    final UUID store = UUID.randomUUID();
    final String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString();
    final Map<String, String> physical = new HashMap<>(Map.of(a, "", b, ""));
    private TradeBook fixture() {
        var book = new TradeBook(); var deal = book.create(a, "Alice", b, "Bob", false, 10, 1000, 10);
        book.edit(deal.id, a, deal.revision, List.of(new TradeBook.Item("diamond{opaque components}", 3000)), 256);
        book.action(deal.id, a, deal.revision, "send", 11);
        book.edit(deal.id, b, deal.revision, List.of(new TradeBook.Item("emerald", 64)), 256);
        book.action(deal.id, b, deal.revision, "publish", 12); return book;
    }
    private void initialize(TradeBook book) throws Exception {
        initialize(book, Map.of());
    }
    private void initialize(TradeBook book, Map<String, Long> delivered) throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            TradeAcknowledgments.create(root, wal); TradePreparation.create(root, wal);
            TradeCheckpoint.publish(root, wal, wal.head(), TradeSnapshotCodec.entries(book, Map.of(), delivered));
        }
    }
    private TradeRepository open() throws Exception { return TradeRepository.open(root, store, physical); }
    private static String id(TradeBook book) { return book.deals.keySet().iterator().next(); }
    private static Object json(Object value) { return Json.GSON.toJsonTree(value); }
    private Map<String, Object> checkpointRecords() throws IOException {
        var result = new HashMap<String, Object>();
        TradeCheckpoint.open(root).replay(entry -> result.put(entry.table() + ":" + entry.key(), entry.value()));
        return result;
    }
    private void removeCheckpointedPrefix(long through) throws IOException {
        try (var files = Files.list(root.resolve("wal"))) {
            for (var file : files.filter(path -> path.getFileName().toString().matches("[0-9]+\\.wal")).toList())
                if (Long.parseLong(file.getFileName().toString().substring(0, 20)) <= through) Files.delete(file);
        }
    }

    @Test void checkpointPreservesCommittedBodiesHistoryAndPhysicalReceiptsAfterWalPrefixRemoval() throws Exception {
        var book = fixture(); String id = id(book); initialize(book); long through;
        Object expected; List<TradeBook.Audit> history; TradeBook.Snapshot snapshot;
        try (var repository = open()) {
            var view = repository.view(id); var accept = new TradeMutation(view, id);
            accept.action(a, view.deals.get(id).revision, "accept", 13);
            var first = repository.prepare(accept.seal(), "", null, physical::get); repository.commit(first, physical::get);
            view = repository.view(id); var collect = new TradeMutation(view, id);
            collect.edit(a, view.deals.get(id).revision, List.of(new TradeBook.Item("emerald", 32)), 256);
            collect.cursor(a, new TradeBook.Item("emerald", 32));
            var second = repository.prepare(collect.seal(), a, null, physical::get); physical.put(a, second.receipt()); repository.commit(second, physical::get);
            expected = json(repository.view(id)); history = repository.history(id, 0, 100); snapshot = repository.snapshot(history.getLast().snapshot());
            through = repository.checkpoint().anchor().sequence();
            assertEquals(expected, json(repository.view(id))); assertEquals(history, repository.history(id, 0, 100));
        }
        removeCheckpointedPrefix(through);
        try (var repository = open()) {
            assertEquals(expected, json(repository.view(id))); assertEquals(history, repository.history(id, 0, 100));
            assertEquals(snapshot, repository.snapshot(history.getLast().snapshot()));
            assertEquals(2, repository.pendingNotices(32).size());
        }
        physical.put(a, ""); assertThrows(IOException.class, this::open, "A checkpoint cannot hide a missing committed player receipt");
    }

    @Test void repeatedCheckpointsRebindOldAndChangedRecordsToTheSelectedGeneration() throws Exception {
        var book = fixture(); String id = id(book); initialize(book); long through;
        try (var repository = open()) {
            var view = repository.view(id); var freeze = new TradeMutation(view, id);
            freeze.moderate(view.deals.get(id).revision, "staff", "freeze", "review", 20);
            var first = repository.prepare(freeze.seal(), "", null, physical::get); repository.commit(first, physical::get);
            var checkpoint = repository.checkpoint();
            assertEquals(3, repository.historySize(id)); assertEquals("admin.freeze", repository.history(id, 2, 1).getFirst().action());
            view = repository.view(id); var unfreeze = new TradeMutation(view, id);
            unfreeze.moderate(view.deals.get(id).revision, "staff", "unfreeze", "resolved", 30);
            var second = repository.prepare(unfreeze.seal(), "", null, physical::get); repository.commit(second, physical::get);
            var next = repository.checkpoint(); assertNotEquals(checkpoint.id(), next.id()); through = next.anchor().sequence();
            assertEquals(4, repository.historySize(id)); assertEquals("admin.unfreeze", repository.history(id, 3, 1).getFirst().action());
            for (var audit : repository.history(id, 0, 100)) assertNotNull(repository.snapshot(audit.snapshot()));
            repository.checkpoint(); // No WAL-backed bodies remain; sequential copy must preserve them.
        }
        removeCheckpointedPrefix(through);
        try (var repository = open()) {
            assertEquals(4, repository.historySize(id)); assertEquals(0, repository.deal(id).frozenAt);
            assertEquals(List.of("send", "publish", "admin.freeze", "admin.unfreeze"), repository.history(id, 0, 100).stream().map(TradeBook.Audit::action).toList());
        }
    }

    @Test void unchangedCheckpointKeepsControlsUnlinkedCursorEmptyHistoryAndDeliveryReceipts() throws Exception {
        var book = fixture(); String id = id(book);
        var extra = book.create(a, "Alice", UUID.randomUUID().toString(), "Offline", false, 1, 1000, 10);
        book.history.put(extra.id, new ArrayList<>()); book.closedInbox.add(b); book.blocked.put(b, java.util.Set.of(a));
        book.cursors.put(a, new TradeBook.Item("legacy cursor", 7));
        var delivered = Map.of(b + ":" + id, book.notices.get(b + ":" + id).sequence()); initialize(book, delivered);
        var records = checkpointRecords();
        try (var repository = open()) { repository.checkpoint(); assertEquals(1, repository.pendingNotices(32).size()); }
        assertEquals(records, checkpointRecords());
        try (var repository = open()) {
            assertFalse(repository.inboxOpen(b)); assertTrue(repository.blocked(b, a));
            assertEquals(new TradeBook.Item("legacy cursor", 7), repository.view(id).cursors.get(a));
            assertEquals(0, repository.historySize(extra.id)); repository.checkpoint();
        }
        assertEquals(records, checkpointRecords());
    }

    @Test void checkpointCannotPublishAnUnresolvedOwnershipTransfer() throws Exception {
        var book = fixture(); String id = id(book); initialize(book); var previous = TradeCheckpoint.open(root).descriptor();
        try (var repository = open()) {
            var view = repository.view(id); var change = new TradeMutation(view, id);
            change.edit(a, view.deals.get(id).revision, List.of(new TradeBook.Item("diamond{opaque components}", 2936)), 256);
            repository.prepare(change.seal(), a, null, physical::get);
            assertThrows(IOException.class, repository::checkpoint);
            assertEquals(previous, TradeCheckpoint.open(root).descriptor());
            assertThrows(IllegalStateException.class, () -> repository.deal(id));
        }
        try (var repository = open()) { assertEquals(json(book.deals.get(id)), json(repository.deal(id))); }
    }

    @Test void creationUsesDurableOrderAndIndexedActiveLimitsAcrossReopenAndCheckpoint() throws Exception {
        initialize(new TradeBook()); String first, second, third;
        try (var repository = open()) {
            first = repository.create(a, "Alice", b, "Bob", 100, 1000, 2, physical::get);
            second = repository.create(a, "Alice", b, "Renamed Bob", 10, 1000, 2, physical::get);
            assertEquals(List.of(second, first), repository.administration(null, 10).rows().stream().map(TradeIndex.Metadata::id).toList());
            assertThrows(IllegalArgumentException.class, () -> repository.create(a, "Alice", b, "Bob", 11, 1000, 2, physical::get));
            assertEquals(2, repository.activeOutgoing(a)); assertTrue(repository.deal(first).left.isEmpty());
        }
        try (var repository = open()) {
            assertEquals("Renamed Bob", repository.deal(second).nameB); assertTrue(repository.deal(second).right.isEmpty());
            var view = repository.view(first); var cancel = new TradeMutation(view, first);
            cancel.action(a, view.deals.get(first).revision, "cancel", 101);
            var ticket = repository.prepare(cancel.seal(), "", null, physical::get); repository.commit(ticket, physical::get);
            third = repository.create(a, "Alice", b, "Bob", 12, 1000, 2, physical::get);
            assertEquals(2, repository.activeOutgoing(a)); repository.checkpoint();
        }
        try (var repository = open()) {
            assertEquals(List.of(third, second, first), repository.administration(null, 10).rows().stream().map(TradeIndex.Metadata::id).toList());
            assertEquals("cancelled", repository.deal(first).status); assertEquals("draft", repository.deal(third).status);
        }
    }

    @Test void inboxAndBlockControlsPersistWithoutChangingExistingEscrow() throws Exception {
        var book = fixture(); String id = id(book); initialize(book);
        try (var repository = open()) {
            repository.inbox(b, false, physical::get);
            assertThrows(IllegalArgumentException.class, () -> repository.create(a, "Alice", b, "Bob", 20, 1000, 10, physical::get));
            repository.inbox(b, true, physical::get); repository.block(b, a, true, physical::get);
            assertThrows(IllegalArgumentException.class, () -> repository.create(a, "Alice", b, "Bob", 20, 1000, 10, physical::get));
            assertEquals(json(book.deals.get(id)), json(repository.deal(id)));
        }
        try (var repository = open()) {
            assertTrue(repository.inboxOpen(b)); assertTrue(repository.blocked(b, a));
            repository.block(b, a, false, physical::get); repository.inbox(b, false, physical::get); repository.checkpoint();
        }
        try (var repository = open()) {
            assertFalse(repository.inboxOpen(b)); assertFalse(repository.blocked(b, a));
            assertEquals(json(book.deals.get(id)), json(repository.deal(id)));
        }
    }

    @Test void deliveryReceiptForOlderInFlightNoticeKeepsTheNewerNoticeQueued() throws Exception {
        var book = fixture(); String id = id(book); initialize(book);
        try (var repository = open()) {
            var old = repository.pendingNotices(32);
            var view = repository.view(id); var freeze = new TradeMutation(view, id);
            freeze.moderate(view.deals.get(id).revision, "staff", "freeze", "review", 20);
            var ticket = repository.prepare(freeze.seal(), "", null, physical::get); repository.commit(ticket, physical::get);
            var latest = repository.pendingNotices(32); assertEquals(List.of(3L, 4L), latest.stream().map(TradeBook.Notice::sequence).toList());
            repository.delivered(old, physical::get); assertEquals(latest, repository.pendingNotices(32));
            repository.delivered(latest, physical::get); assertTrue(repository.pendingNotices(32).isEmpty());
            var head = Files.readString(root.resolve("HEAD"));
            repository.delivered(latest, physical::get); repository.delivered(old, physical::get);
            assertEquals(head, Files.readString(root.resolve("HEAD")), "Repeated delivery completion does not append another transaction");
            repository.checkpoint();
        }
        try (var repository = open()) { assertTrue(repository.pendingNotices(32).isEmpty()); assertEquals(3, repository.historySize(id)); }
    }

    @Test void impossibleDeliveryAcknowledgmentDoesNotSkipOrRemoveARealNotice() throws Exception {
        var book = fixture(); String id = id(book); initialize(book);
        try (var repository = open()) {
            var pending = repository.pendingNotices(32); var notice = pending.getFirst();
            var forged = new TradeBook.Notice(notice.recipient(), id, notice.other(), notice.event(), 1_000_000);
            assertThrows(IOException.class, () -> repository.delivered(List.of(forged), physical::get));
            assertEquals(pending, repository.pendingNotices(32));
            repository.delivered(pending, physical::get); assertTrue(repository.pendingNotices(32).isEmpty());
        }
    }

    @Test void metadataCannotInterleaveAnUnresolvedInventoryPreparation() throws Exception {
        var book = fixture(); String id = id(book); initialize(book);
        try (var repository = open()) {
            var view = repository.view(id); var change = new TradeMutation(view, id);
            change.edit(a, view.deals.get(id).revision, List.of(new TradeBook.Item("diamond{opaque components}", 2936)), 256);
            var pending = repository.prepare(change.seal(), a, null, physical::get);
            assertThrows(IOException.class, () -> repository.inbox(b, false, physical::get));
            assertThrows(IOException.class, () -> repository.create(a, "Alice", b, "Bob", 20, 1000, 10, physical::get));
            assertThrows(IOException.class, () -> repository.delivered(repository.pendingNotices(32), physical::get));
            assertTrue(repository.inboxOpen(b)); assertEquals(1, repository.activeOutgoing(a)); assertEquals(2, repository.pendingNotices(32).size());
            repository.abort(pending, true, physical::get); repository.inbox(b, false, physical::get);
        }
        try (var repository = open()) { assertFalse(repository.inboxOpen(b)); assertEquals(json(book.deals.get(id)), json(repository.deal(id))); }
    }

    @Test void IndexedExpiryAndCollectionAuditUseOnlyTheirSelectedDeal() throws Exception {
        var book = fixture(); String id = id(book);
        var extra = book.create(b, "Bob", a, "Alice", false, 500, 10000, 10); initialize(book);
        try (var repository = open()) {
            assertEquals(List.of(id), repository.expiring(1010, 10).stream().map(TradeIndex.Metadata::id).toList());
            var expiry = new TradeMutation(repository.view(id), id); assertTrue(expiry.expire(1010));
            var ticket = repository.prepare(expiry.seal(), "", null, physical::get); repository.commit(ticket, physical::get);
            assertEquals("expired", repository.deal(id).status); assertEquals("draft", repository.deal(extra.id).status);
            var view = repository.view(id); var collection = new TradeMutation(view, id);
            collection.edit(a, view.deals.get(id).revision, List.of(), 256); collection.record(a, "collect", "", 1011);
            ticket = repository.prepare(collection.seal(), a, null, physical::get); physical.put(a, ticket.receipt()); repository.commit(ticket, physical::get);
            assertEquals("collect", repository.history(id, 3, 1).getFirst().action()); repository.checkpoint();
        }
        try (var repository = open()) { assertTrue(repository.deal(id).left.isEmpty()); assertEquals("draft", repository.deal(extra.id).status); }
    }

    @Test void checkpointProjectionPreservesNamesCreationOrderAndIsolatesMutableViews() throws Exception {
        var book = fixture(); String first = id(book);
        var second = book.create(a, "Alice", UUID.randomUUID().toString(), "Earlier clock", false, 1, 1000, 10);
        initialize(book);
        try (var repository = open()) {
            var page = repository.page(a, TradeIndex.Tab.OUTGOING, null, 10);
            assertEquals(List.of(second.id, first), page.rows().stream().map(TradeIndex.Metadata::id).toList());
            assertEquals("Earlier clock", repository.deal(second.id).nameB);
            assertEquals(json(book.deals.get(first)), json(repository.deal(first)));
            repository.deal(first).left.clear(); repository.view(first).deals.get(first).right.clear();
            assertEquals(3000, repository.deal(first).left.getFirst().count()); assertEquals(64, repository.deal(first).right.getFirst().count());
        }
    }

    @Test void committedMutationLoadsItsLatestBodyAndHistoryFromWalAfterReopen() throws Exception {
        var book = fixture(); String id = id(book); initialize(book);
        try (var repository = open()) {
            var view = repository.view(id); var mutation = new TradeMutation(view, id);
            mutation.action(a, view.deals.get(id).revision, "accept", 13);
            var ticket = repository.prepare(mutation.seal(), "", null, physical::get); repository.commit(ticket, physical::get);
            assertEquals("completed", repository.deal(id).status);
            assertEquals(64, repository.deal(id).left.getFirst().count());
            assertEquals(3, repository.historySize(id));
            var audit = repository.history(id, 2, 12).getFirst(); assertEquals("accept", audit.action());
            var snapshot = repository.snapshot(audit.snapshot()); assertEquals(3000, snapshot.left().getFirst().count());
            assertEquals(List.of(3L, 4L), repository.pendingNotices(32).stream().map(TradeBook.Notice::sequence).toList());
        }
        try (var repository = open()) {
            assertEquals("completed", repository.deal(id).status); assertEquals(3, repository.historySize(id));
            assertEquals("accept", repository.history(id, 2, 1).getFirst().action());
            assertEquals(List.of(id), repository.page(a, TradeIndex.Tab.UNCLAIMED, null, 10).rows().stream().map(TradeIndex.Metadata::id).toList());
        }
    }

    @Test void physicalReceiptCommitsOnlyTheOwnersCursorAndPreservesExactComponents() throws Exception {
        var book = fixture(); String id = id(book); initialize(book);
        try (var repository = open()) {
            var view = repository.view(id); var change = new TradeMutation(view, id);
            change.edit(a, view.deals.get(id).revision, List.of(new TradeBook.Item("diamond{opaque components}", 2968)), 256);
            change.cursor(a, new TradeBook.Item("diamond{opaque components}", 32));
            var ticket = repository.prepare(change.seal(), a, null, physical::get); physical.put(a, ticket.receipt()); repository.commit(ticket, physical::get);
        }
        try (var repository = open()) {
            var view = repository.view(id); assertEquals(2968, view.deals.get(id).left.getFirst().count());
            assertEquals(new TradeBook.Item("diamond{opaque components}", 32), view.cursors.get(a));
            assertFalse(view.cursors.containsKey(b)); assertEquals(id, view.cursorDeals.get(a));
        }
    }

    @Test void unsavedPreparationIsNotPublishedAndRecoveryKeepsPreviousBody() throws Exception {
        var book = fixture(); String id = id(book); initialize(book);
        try (var repository = open()) {
            var view = repository.view(id); var change = new TradeMutation(view, id);
            change.edit(a, view.deals.get(id).revision, List.of(new TradeBook.Item("diamond{opaque components}", 2936)), 256);
            repository.prepare(change.seal(), a, null, physical::get);
            assertEquals(3000, repository.deal(id).left.getFirst().count());
        }
        try (var repository = open()) { assertEquals(json(book.deals.get(id)), json(repository.deal(id))); }
    }

    @Test void legacyUnlinkedCursorRemainsOwnedAndReadableWithoutInventingATradeLink() throws Exception {
        var book = fixture(); String id = id(book); book.cursors.put(a, new TradeBook.Item("legacy cursor", 7)); initialize(book);
        try (var repository = open()) {
            var view = repository.view(id); assertEquals(new TradeBook.Item("legacy cursor", 7), view.cursors.get(a)); assertFalse(view.cursorDeals.containsKey(a));
        }
    }

    @Test void gameThreadCannotTriggerHiddenDiskReadsAndCloseIsIdempotent() throws Exception {
        var book = fixture(); String id = id(book); initialize(book);
        var repository = open(); var failure = new AtomicReference<Throwable>();
        var other = new Thread(() -> {
            try { repository.deal(id); } catch (Throwable error) { failure.set(error); }
        }); other.start(); other.join(5000); assertFalse(other.isAlive());
        assertInstanceOf(IllegalStateException.class, failure.get()); repository.close(); assertDoesNotThrow(repository::close);
    }

    @Test void boundedCacheEvictionDoesNotRemoveArchivedItemBodies() throws Exception {
        var book = new TradeBook(); String first = null;
        for (int i = 0; i < 80; i++) {
            var deal = book.create(a, "Alice", UUID.randomUUID().toString(), "Archive " + i, false, i, 1000, 100);
            deal.status = "cancelled"; deal.left.add(new TradeBook.Item("opaque component " + i + "x".repeat(1024), 64)); if (first == null) first = deal.id;
        }
        initialize(book);
        try (var repository = open()) {
            for (String id : book.deals.keySet()) assertEquals(json(book.deals.get(id)), json(repository.deal(id)));
            assertEquals(json(book.deals.get(first)), json(repository.deal(first)), "The oldest evicted body still comes from its verified checkpoint record");
            var field = TradeRepository.class.getDeclaredField("cache"); field.setAccessible(true);
            assertTrue(((Map<?, ?>) field.get(repository)).size() <= 64);
        }
    }
}
