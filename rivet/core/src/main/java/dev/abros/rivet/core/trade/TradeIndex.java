package dev.abros.rivet.core.trade;

import dev.abros.rivet.core.TradeBook;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/** Rebuildable metadata projection, never an item owner. Queries touch one indexed page, not history.
 * Creation ordinal is durable journal order; wall-clock changes do not reorder existing cards. */
public final class TradeIndex {
    public enum Tab { INCOMING, OUTGOING, CLOSED, UNCLAIMED }
    public record Metadata(String id, String a, String b, String status, long ordinal, long expires,
                           boolean frozen, boolean itemsA, boolean itemsB) {
        public boolean active() { return status.equals("open") || status.equals("draft"); }
        public boolean visible(String who) { return (a.equals(who) || b.equals(who)) && (!status.equals("draft") || a.equals(who)); }
        public boolean items(String who) { return a.equals(who) ? itemsA : b.equals(who) && itemsB; }
    }
    public record Page(List<Metadata> rows, Long next) { public Page { rows = List.copyOf(rows); } }
    private record OwnerTab(String owner, Tab tab) {}
    private record Expiry(long at, long ordinal) implements Comparable<Expiry> {
        @Override public int compareTo(Expiry other) { int time = Long.compare(at, other.at); return time != 0 ? time : Long.compare(ordinal, other.ordinal); }
    }
    private final Map<String, Metadata> byId = new HashMap<>();
    private final NavigableMap<Long, Metadata> all = new TreeMap<>();
    private final Map<OwnerTab, NavigableMap<Long, Metadata>> owners = new HashMap<>();
    private final NavigableMap<Expiry, Metadata> expiry = new TreeMap<>();
    private final Map<String, String> cursorDeals = new HashMap<>();

    public Metadata get(String id) { return byId.get(id); }
    public int size() { return byId.size(); }
    public int activeOutgoing(String owner) { var values = owners.get(new OwnerTab(owner, Tab.OUTGOING)); return values == null ? 0 : values.size(); }

    public void update(TradeBook.Deal deal, long ordinal) {
        if (ordinal <= 0 || deal.id == null || deal.a == null || deal.b == null || deal.a.equals(deal.b) || deal.left == null || deal.right == null
                || !List.of("draft", "open", "completed", "cancelled", "expired").contains(deal.status)) throw new IllegalArgumentException("Invalid Trade index entry");
        var previous = byId.get(deal.id); var occupied = all.get(ordinal);
        if (occupied != null && !occupied.id().equals(deal.id) || previous != null && (previous.ordinal() != ordinal || !previous.a().equals(deal.a) || !previous.b().equals(deal.b)))
            throw new IllegalArgumentException("Trade creation order or participants changed");
        if (previous != null) unindex(previous);
        var next = new Metadata(deal.id, deal.a, deal.b, deal.status, ordinal, deal.expires, deal.frozenAt > 0, !deal.left.isEmpty(), !deal.right.isEmpty());
        byId.put(deal.id, next); all.put(ordinal, next);
        index(next, next.a()); index(next, next.b());
        if (next.active() && !next.frozen()) expiry.put(new Expiry(next.expires(), ordinal), next);
    }

    /** Cursor ownership is independent of tray emptiness; a closed deal stays collectable until both are empty. */
    public void cursor(String owner, String dealId) {
        String previous = cursorDeals.get(owner);
        if (dealId != null) {
            var deal = byId.get(dealId);
            if (deal == null || !deal.visible(owner)) throw new IllegalArgumentException("trade.denied");
            cursorDeals.put(owner, dealId);
        } else cursorDeals.remove(owner);
        if (previous != null) refreshUnclaimed(owner, byId.get(previous));
        if (dealId != null) refreshUnclaimed(owner, byId.get(dealId));
    }

    public Page page(String owner, Tab tab, Long before, int limit) { return page(owners.get(new OwnerTab(owner, tab)), before, limit); }
    public Page administration(Long before, int limit) { return page(all, before, limit); }
    public List<Metadata> expiring(long now, int limit) {
        limit(limit); var result = new ArrayList<Metadata>(limit);
        for (var value : expiry.headMap(new Expiry(now, Long.MAX_VALUE), true).values()) {
            if (result.size() == limit) break; result.add(value);
        }
        return List.copyOf(result);
    }
    private static Page page(NavigableMap<Long, Metadata> values, Long before, int limit) {
        limit(limit); if (before != null && before <= 0) throw new IllegalArgumentException("Invalid Trade cursor");
        if (values == null) return new Page(List.of(), null);
        var selected = before == null ? values : values.headMap(before, false);
        var rows = new ArrayList<Metadata>(limit); boolean more = false;
        for (var value : selected.descendingMap().values()) {
            if (rows.size() == limit) { more = true; break; } rows.add(value);
        }
        return new Page(rows, more ? rows.getLast().ordinal() : null);
    }
    private static void limit(int limit) { if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid Trade page size"); }
    private void index(Metadata deal, String who) {
        if (!deal.visible(who)) return;
        add(who, deal.active() ? deal.a().equals(who) ? Tab.OUTGOING : Tab.INCOMING : Tab.CLOSED, deal);
        refreshUnclaimed(who, deal);
    }
    private void refreshUnclaimed(String who, Metadata deal) {
        if (deal == null) return;
        if (!deal.active() && deal.visible(who) && (deal.items(who) || deal.id().equals(cursorDeals.get(who)))) add(who, Tab.UNCLAIMED, deal);
        else remove(who, Tab.UNCLAIMED, deal);
    }
    private void add(String who, Tab tab, Metadata value) { owners.computeIfAbsent(new OwnerTab(who, tab), key -> new TreeMap<>()).put(value.ordinal(), value); }
    private void remove(String who, Tab tab, Metadata value) {
        var key = new OwnerTab(who, tab); var values = owners.get(key);
        if (values != null) { values.remove(value.ordinal()); if (values.isEmpty()) owners.remove(key); }
    }
    private void unindex(Metadata deal) {
        for (String who : List.of(deal.a(), deal.b())) for (var tab : Tab.values()) remove(who, tab, deal);
        expiry.remove(new Expiry(deal.expires(), deal.ordinal()));
    }
}
