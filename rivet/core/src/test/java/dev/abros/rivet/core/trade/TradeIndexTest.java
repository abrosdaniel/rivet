package dev.abros.rivet.core.trade;

import dev.abros.rivet.core.TradeBook;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TradeIndexTest {
    private static TradeBook.Deal deal(String id, String status, long expiry) {
        var result = new TradeBook.Deal(); result.id = id; result.a = "alice"; result.b = "bob";
        result.nameA = "Alice"; result.nameB = "Bob"; result.status = status; result.expires = expiry;
        return result;
    }

    @Test void pagesMatchLegacyVisibilityAndCreationOrderAcrossArchiveAndStatusChanges() {
        var source = new ArrayList<TradeBook.Deal>(); var index = new TradeIndex();
        for (int i = 1; i <= 1000; i++) {
            var deal = deal("deal-" + i, i % 7 == 0 ? "draft" : i % 11 == 0 ? "open" : "completed", 1000 - i);
            deal.createdAt = 1000 - i; source.add(deal); index.update(deal, i);
        }
        for (int i = 5; i < source.size(); i += 13) { source.get(i).status = "cancelled"; index.update(source.get(i), i + 1); }
        for (String who : List.of("alice", "bob", "outsider")) for (var tab : List.of(TradeIndex.Tab.INCOMING, TradeIndex.Tab.OUTGOING, TradeIndex.Tab.CLOSED)) {
            var reversed = new ArrayList<>(source); Collections.reverse(reversed);
            var expected = reversed.stream().filter(d -> d.visible(who) && switch (tab) {
                case INCOMING -> d.active() && d.b.equals(who);
                case OUTGOING -> d.active() && d.a.equals(who);
                case CLOSED -> !d.active();
                default -> false;
            }).map(d -> d.id).toList();
            var actual = new ArrayList<String>(); Long before = null;
            do { var page = index.page(who, tab, before, 17); actual.addAll(page.rows().stream().map(TradeIndex.Metadata::id).toList()); before = page.next(); } while (before != null);
            assertEquals(expected, actual);
        }
        assertEquals(source.stream().filter(TradeBook.Deal::active).count(), index.activeOutgoing("alice"));
        assertEquals("deal-1000", index.administration(null, 12).rows().getFirst().id());
    }

    @Test void closedCursorKeepsCollectionVisibleAfterTrayEmpties() {
        var index = new TradeIndex(); var deal = deal("one", "completed", 100);
        deal.left.add(new TradeBook.Item("diamond", 64)); index.update(deal, 1);
        assertEquals(1, index.page("alice", TradeIndex.Tab.UNCLAIMED, null, 10).rows().size());
        index.cursor("alice", "one"); deal.left.clear(); index.update(deal, 1);
        assertEquals(1, index.page("alice", TradeIndex.Tab.UNCLAIMED, null, 10).rows().size());
        index.cursor("alice", null);
        assertTrue(index.page("alice", TradeIndex.Tab.UNCLAIMED, null, 10).rows().isEmpty());
        assertEquals(1, index.page("alice", TradeIndex.Tab.CLOSED, null, 10).rows().size());
        assertThrows(IllegalArgumentException.class, () -> index.cursor("outsider", "one"));
    }

    @Test void expiryIsBoundedAndExcludesFrozenAndClosedDeals() {
        var index = new TradeIndex();
        for (int i = 1; i <= 50; i++) {
            var deal = deal("deal-" + i, i % 3 == 0 ? "completed" : "open", i);
            if (i % 2 == 0) deal.frozenAt = 1; index.update(deal, i);
        }
        assertEquals(List.of("deal-1", "deal-5", "deal-7"), index.expiring(50, 3).stream().map(TradeIndex.Metadata::id).toList());
        assertTrue(index.expiring(0, 10).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> index.expiring(50, 1000));
    }

    @Test void stableCursorDoesNotRepeatCardsWhenANewOfferAppears() {
        var index = new TradeIndex(); for (int i = 1; i <= 4; i++) index.update(deal("d" + i, "open", 100), i);
        var first = index.page("bob", TradeIndex.Tab.INCOMING, null, 2); assertEquals(3, first.next());
        index.update(deal("d5", "open", 100), 5);
        assertEquals(List.of("d2", "d1"), index.page("bob", TradeIndex.Tab.INCOMING, first.next(), 2).rows().stream().map(TradeIndex.Metadata::id).toList());
        assertThrows(IllegalArgumentException.class, () -> index.update(deal("d1", "open", 100), 6));
        assertThrows(IllegalArgumentException.class, () -> index.update(deal("unrelated", "open", 100), 1));
    }
}
