package dev.abros.rivet.core.trade;

import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeBook;
import java.util.AbstractMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class TradeMutationTest {
    private static TradeBook fixture() {
        var book = new TradeBook(); var deal = book.create("a", "Alice", "b", "Bob", false, 0, 1000, 10);
        book.edit(deal.id, "a", deal.revision, List.of(new TradeBook.Item("diamond{components}", 3000)), 256);
        book.action(deal.id, "a", deal.revision, "send", 1);
        book.edit(deal.id, "b", deal.revision, List.of(new TradeBook.Item("emerald", 64)), 256);
        book.action(deal.id, "b", deal.revision, "publish", 2);
        return book;
    }
    private static String id(TradeBook book) { return book.deals.keySet().iterator().next(); }
    private static TradeBook copy(TradeBook book) { return Json.GSON.fromJson(Json.GSON.toJson(book), TradeBook.class); }
    private static Object json(Object value) { return Json.GSON.toJsonTree(value); }

    @ParameterizedTest @ValueSource(strings = {"accept", "cancel", "edit", "publish", "freeze", "unfreeze", "restore"})
    void boundedMutationPreservesExistingDomainBehavior(String action) {
        var actual = fixture(); String id = id(actual);
        if (action.equals("publish")) actual.edit(id, "a", actual.deals.get(id).revision, List.of(new TradeBook.Item("diamond{components}", 2000)), 256);
        if (action.equals("unfreeze")) actual.moderate(id, actual.deals.get(id).revision, "staff", "freeze", "fixture reason", 3);
        if (action.equals("restore")) {
            actual.action(id, "a", actual.deals.get(id).revision, "cancel", 3);
            actual.cursors.put("a", new TradeBook.Item("shulker{contents}", 1)); actual.cursorDeals.put("a", id);
        }
        var expected = copy(actual); var before = json(actual); long revision = actual.deals.get(id).revision;
        var change = new TradeMutation(actual, id);
        switch (action) {
            case "edit" -> {
                var items = List.of(new TradeBook.Item("diamond{components}", 2936));
                expected.edit(id, "a", revision, items, 256); change.edit("a", revision, items, 256);
                var cursor = new TradeBook.Item("diamond{components}", 64);
                expected.cursors.put("a", cursor); expected.cursorDeals.put("a", id); change.cursor("a", cursor);
            }
            case "freeze", "unfreeze" -> {
                expected.moderate(id, revision, "staff", action, "fixture reason", 4);
                change.moderate(revision, "staff", action, "fixture reason", 4);
            }
            case "restore" -> { expected.restoreCursor(id, "a"); change.restoreCursor("a"); }
            default -> { expected.action(id, "a", revision, action, 4); change.action("a", revision, action, 4); }
        }
        assertEquals(before, json(actual), "Preparing a change must not alter live ownership");
        var delta = change.seal(); delta.apply(actual);
        assertEquals(json(expected), json(actual));
        assertThrows(IllegalStateException.class, change::seal);
        assertThrows(IllegalArgumentException.class, () -> delta.apply(actual), "A changed revision must reject repeated publication");
    }

    @Test void preparationDoesNotReadArchiveOrPreviousHistory() {
        var source = fixture(); String id = id(source); var deal = source.deals.get(id);
        source.deals = new AbstractMap<>() {
            @Override public TradeBook.Deal get(Object key) { return id.equals(key) ? deal : null; }
            @Override public Set<Entry<String, TradeBook.Deal>> entrySet() { throw new AssertionError("Archive was scanned"); }
        };
        source.history = new AbstractMap<>() {
            @Override public Set<Entry<String, List<TradeBook.Audit>>> entrySet() { throw new AssertionError("History was read"); }
        };
        var change = new TradeMutation(source, id);
        assertEquals(json(deal), json(change.deal()), "All persisted deal fields must survive the explicit copy");
        change.action("a", deal.revision, "accept", 4);
        var payload = change.seal().payload();
        assertEquals(1, payload.getAsJsonArray("history").size());
        assertEquals("completed", payload.getAsJsonObject("deal").get("status").getAsString());
    }

    @Test void cursorOrGlobalNoticeChangeRejectsStaleMutationBeforeAnyPublication() {
        for (boolean cursor : List.of(false, true)) {
            var source = fixture(); String id = id(source); var change = new TradeMutation(source, id);
            change.action("a", source.deals.get(id).revision, "accept", 4); var delta = change.seal();
            if (cursor) source.cursors.put("b", new TradeBook.Item("unrelated transfer", 1)); else source.noticeSequence++;
            var before = json(source);
            assertThrows(IllegalArgumentException.class, () -> delta.apply(source)); assertEquals(before, json(source));
        }
    }

    @Test void PublishedViewsCannotMutateSealedOwnership() {
        var source = fixture(); String id = id(source); var change = new TradeMutation(source, id);
        change.action("a", source.deals.get(id).revision, "accept", 4); var delta = change.seal();
        delta.deal().left.clear(); delta.payload().getAsJsonObject("deal").remove("right"); change.deal().right.clear();
        delta.apply(source);
        assertEquals(64, source.deals.get(id).left.getFirst().count()); assertEquals(3000, source.deals.get(id).right.getFirst().count());
    }

    @Test void encodedMutationRecoversTheExactChangeWithoutSharingMutableInput() throws Exception {
        var source = fixture(); var expected = copy(source); String id = id(source);
        var change = new TradeMutation(source, id); change.action("a", source.deals.get(id).revision, "accept", 4);
        var original = change.seal(); var payload = original.payload(); var decoded = TradeMutation.Delta.decode(payload);
        payload.getAsJsonObject("deal").getAsJsonArray("left").asList().clear();
        original.apply(expected); decoded.apply(source); assertEquals(json(expected), json(source));
        var snapshot = source.snapshots.values().iterator().next();
        assertThrows(UnsupportedOperationException.class, () -> snapshot.left().clear());
    }

    @Test void decoderRejectsUnknownFieldsParticipantChangesAndFractionalCounters() {
        var source = fixture(); String id = id(source); var change = new TradeMutation(source, id);
        change.action("a", source.deals.get(id).revision, "accept", 4); var delta = change.seal();
        var unknown = delta.payload(); unknown.addProperty("futureOwnership", 1);
        assertThrows(java.io.IOException.class, () -> TradeMutation.Delta.decode(unknown));
        var participant = delta.payload(); participant.addProperty("a", "someone-else");
        assertThrows(java.io.IOException.class, () -> TradeMutation.Delta.decode(participant));
        var number = delta.payload(); number.addProperty("noticeAfter", new java.math.BigDecimal("9007199254740992.1"));
        assertThrows(java.io.IOException.class, () -> TradeMutation.Delta.decode(number));
        var nested = delta.payload(); nested.getAsJsonObject("deal").addProperty("newEscrow", 64);
        assertThrows(java.io.IOException.class, () -> TradeMutation.Delta.decode(nested));
    }

    @Test void changedSnapshotCannotBePublishedUnderAnExistingIdentity() {
        var source = fixture(); String id = id(source); var change = new TradeMutation(source, id);
        change.action("a", source.deals.get(id).revision, "accept", 4); var delta = change.seal();
        String key = delta.payload().getAsJsonObject("snapshots").keySet().iterator().next();
        var malformed = delta.payload(); malformed.getAsJsonObject("snapshots").getAsJsonObject(key).getAsJsonArray("left").asList().clear();
        assertThrows(java.io.IOException.class, () -> TradeMutation.Delta.decode(malformed));
        source.snapshots.put(key, new TradeBook.Snapshot(List.of(new TradeBook.Item("different ownership description", 1)), List.of()));
        var before = json(source); assertThrows(IllegalArgumentException.class, () -> delta.apply(source)); assertEquals(before, json(source));
    }
}
