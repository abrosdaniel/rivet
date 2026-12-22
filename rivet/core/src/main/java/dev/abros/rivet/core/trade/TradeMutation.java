package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeBook;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** One existing deal's isolated working state, committed through the repository WAL.
 * Archive/history reads are deliberately absent. */
public final class TradeMutation {
    private record Cursor(TradeBook.Item item, String deal) {}
    private final TradeBook working = new TradeBook();
    private final String id, a, b;
    private final long revision, noticeSequence;
    private final Map<String, Cursor> cursors;
    private boolean sealed, failed;

    public TradeMutation(TradeBook source, String id) {
        var original = source.deals.get(id);
        if (original == null) throw new IllegalArgumentException("trade.denied");
        this.id = original.id; a = original.a; b = original.b;
        revision = original.revision; noticeSequence = source.noticeSequence;
        working.deals.put(id, copy(original)); working.noticeSequence = noticeSequence;
        var captured = new HashMap<String, Cursor>();
        for (String who : Set.of(a, b)) {
            var item = source.cursors.get(who); var deal = source.cursorDeals.get(who);
            captured.put(who, new Cursor(item, deal));
            if (item != null) working.cursors.put(who, item);
            if (deal != null) working.cursorDeals.put(who, deal);
        }
        cursors = Map.copyOf(captured);
    }

    private void writable() { if (sealed || failed) throw new IllegalStateException("Trade mutation is no longer writable"); }
    private void perform(Runnable operation) {
        writable();
        try { operation.run(); } catch (RuntimeException error) { failed = true; throw error; }
    }
    public void edit(String who, long expectedRevision, List<TradeBook.Item> items, int maxEntries) {
        perform(() -> working.edit(id, who, expectedRevision, items, maxEntries));
    }
    public void action(String who, long expectedRevision, String action, long now) {
        perform(() -> working.action(id, who, expectedRevision, action, now));
    }
    public void moderate(long expectedRevision, String actor, String action, String reason, long now) {
        perform(() -> working.moderate(id, expectedRevision, actor, action, reason, now));
    }
    public void restoreCursor(String who) { perform(() -> working.restoreCursor(id, who)); }
    public void record(String who, String action, String reason, long now) {
        perform(() -> working.record(working.require(id, who), who, action, reason, now));
    }
    public void notice(String who, String event) { perform(() -> working.noticeFor(working.require(id, who), who, event)); }
    /** Only this mutation's one deal is considered; the repository selects due IDs by its index. */
    public boolean expire(long now) {
        writable();
        try { return working.expire(now); } catch (RuntimeException error) { failed = true; throw error; }
    }
    public void cursor(String who, TradeBook.Item item) {
        writable();
        if (!a.equals(who) && !b.equals(who)) throw new IllegalArgumentException("trade.denied");
        if (item == null) { working.cursors.remove(who); working.cursorDeals.remove(who); }
        else { working.cursors.put(who, item); working.cursorDeals.put(who, id); }
    }
    public TradeBook.Deal deal() { return copy(working.deals.get(id)); }

    /** The immutable delta contains new audit records, never the preceding history. */
    public Delta seal() {
        writable(); sealed = true;
        return new Delta(id, a, b, revision, noticeSequence, cursors, working);
    }

    public static final class Delta {
        private final String id, a, b;
        private final long revision, noticeBefore, noticeAfter;
        private final TradeBook.Deal deal;
        private final Map<String, Cursor> cursorsBefore, cursorsAfter;
        private final List<TradeBook.Audit> history;
        private final Map<String, TradeBook.Snapshot> snapshots;
        private final Map<String, TradeBook.Notice> notices;

        private Delta(String id, String a, String b, long revision, long noticeBefore,
                      Map<String, Cursor> cursorsBefore, TradeBook working) {
            this.id = id; this.a = a; this.b = b; this.revision = revision;
            this.noticeBefore = noticeBefore; noticeAfter = working.noticeSequence;
            this.cursorsBefore = cursorsBefore; deal = copy(working.deals.get(id));
            var after = new HashMap<String, Cursor>();
            for (String who : Set.of(a, b)) after.put(who, new Cursor(working.cursors.get(who), working.cursorDeals.get(who)));
            cursorsAfter = Map.copyOf(after);
            history = List.copyOf(working.history.getOrDefault(id, List.of()));
            snapshots = Map.copyOf(working.snapshots); notices = Map.copyOf(working.notices);
        }

        public String id() { return id; }
        public TradeBook.Deal deal() { return copy(deal); }
        public JsonObject payload() { return Json.GSON.toJsonTree(this).getAsJsonObject(); }

        /** Strict private-format decoder. Recovered mutations are staged before any ownership is
         * published; silently ignoring a future field would be an unsafe storage downgrade. */
        public static Delta decode(JsonObject value) throws IOException {
            try {
                Json.keys(value, "id", "a", "b", "revision", "noticeBefore", "noticeAfter", "deal", "cursorsBefore", "cursorsAfter", "history", "snapshots", "notices");
                String id = Json.str(value, "id"), a = Json.str(value, "a"), b = Json.str(value, "b");
                if (id.isBlank() || a.isBlank() || b.isBlank() || a.equals(b)) throw new IllegalArgumentException("Invalid Trade mutation identity");
                long revision = exact(value, "revision"), before = exact(value, "noticeBefore"), after = exact(value, "noticeAfter");
                if (revision < 1 || before < 0 || after < before) throw new IllegalArgumentException("Invalid Trade mutation version");
                var state = new JsonObject(); var deals = new JsonObject(); deals.add(id, value.get("deal")); state.add("deals", deals);
                state.add("snapshots", value.get("snapshots")); state.add("notices", value.get("notices")); state.addProperty("noticeSequence", after);
                var history = new JsonObject(); history.add(id, value.get("history")); state.add("history", history);
                // Validate both cursor images, including opaque item components and exact counts.
                var cursors = new JsonObject();
                for (String field : List.of("cursorsBefore", "cursorsAfter")) {
                    var entries = value.getAsJsonObject(field);
                    if (!entries.keySet().equals(Set.of(a, b))) throw new IllegalArgumentException("Invalid Trade mutation cursor owners");
                    for (var entry : entries.entrySet()) {
                        var cursor = entry.getValue().getAsJsonObject(); Json.keys(cursor, "item", "deal");
                        if (cursor.has("item")) cursors.add(field + ":" + entry.getKey(), cursor.get("item"));
                        if (cursor.has("deal")) Json.str(cursor, "deal");
                    }
                }
                state.add("cursors", cursors);
                var validated = TradeSnapshotCodec.legacy(state); var deal = validated.deals.get(id);
                if (!a.equals(deal.a) || !b.equals(deal.b) || deal.revision < revision) throw new IllegalArgumentException("Trade mutation changed participants or reversed its revision");
                if (after != before && validated.notices.isEmpty()) throw new IllegalArgumentException("Trade mutation lost its notices");
                for (var notice : validated.notices.values()) if (notice.sequence() <= before) throw new IllegalArgumentException("Trade mutation repeats an older notice");
                for (var snapshot : validated.snapshots.entrySet())
                    if (!snapshot.getKey().equals(TradeFiles.hash(Json.GSON.toJson(snapshot.getValue()).getBytes(java.nio.charset.StandardCharsets.UTF_8))))
                        throw new IllegalArgumentException("Trade mutation snapshot content differs from its identity");
                var result = Json.GSON.fromJson(value, Delta.class);
                // Also rejects missing/null non-optional fields which Gson otherwise defaults.
                if (!result.payload().equals(value)) throw new IllegalArgumentException("Trade mutation is not canonical");
                return result;
            } catch (RuntimeException invalid) { throw new IOException("Invalid Trade mutation", invalid); }
        }
        private static long exact(JsonObject value, String field) {
            if (!value.getAsJsonPrimitive(field).isNumber()) throw new IllegalArgumentException("Invalid Trade mutation integer type");
            return value.get(field).getAsBigDecimal().longValueExact();
        }

        /** Call only after durable commit. A replay reducer also needs its global WAL sequence;
         * these preconditions reject a stale working copy, not replace receipt reconciliation. */
        public void apply(TradeBook target) {
            var present = target.deals.get(id);
            if (present == null || present.revision != revision || !a.equals(present.a) || !b.equals(present.b)
                    || target.noticeSequence != noticeBefore) throw new IllegalArgumentException("trade.changed");
            for (var entry : cursorsBefore.entrySet()) {
                String who = entry.getKey(); var previous = entry.getValue();
                if (!Objects.equals(previous.item(), target.cursors.get(who))
                        || !Objects.equals(previous.deal(), target.cursorDeals.get(who))) throw new IllegalArgumentException("trade.changed");
            }
            for (var entry : snapshots.entrySet()) {
                var existing = target.snapshots.get(entry.getKey());
                if (existing != null && !existing.equals(entry.getValue())) throw new IllegalArgumentException("Trade snapshot identity collision");
            }
            target.deals.put(id, copy(deal));
            for (var entry : cursorsAfter.entrySet()) {
                String who = entry.getKey(); var after = entry.getValue();
                if (after.item() == null) target.cursors.remove(who); else target.cursors.put(who, after.item());
                if (after.deal() == null) target.cursorDeals.remove(who); else target.cursorDeals.put(who, after.deal());
            }
            if (!history.isEmpty()) target.history.computeIfAbsent(id, key -> new ArrayList<>()).addAll(history);
            snapshots.forEach((key, snapshot) -> target.snapshots.putIfAbsent(key,
                    new TradeBook.Snapshot(List.copyOf(snapshot.left()), List.copyOf(snapshot.right()))));
            target.notices.putAll(notices);
            target.noticeSequence = noticeAfter;
        }
    }

    private static List<TradeBook.Item> copy(List<TradeBook.Item> items) { return items == null ? null : new ArrayList<>(items); }
    private static TradeBook.Deal copy(TradeBook.Deal from) {
        var result = new TradeBook.Deal();
        result.id = from.id; result.a = from.a; result.b = from.b; result.nameA = from.nameA; result.nameB = from.nameB;
        result.status = from.status; result.createdAt = from.createdAt; result.expires = from.expires;
        result.revision = from.revision; result.frozenAt = from.frozenAt;
        result.gift = from.gift; result.acceptedA = from.acceptedA; result.acceptedB = from.acceptedB;
        result.left = copy(from.left); result.right = copy(from.right);
        result.publishedLeft = copy(from.publishedLeft); result.publishedRight = copy(from.publishedRight);
        result.previousLeft = copy(from.previousLeft); result.previousRight = copy(from.previousRight);
        return result;
    }
}
