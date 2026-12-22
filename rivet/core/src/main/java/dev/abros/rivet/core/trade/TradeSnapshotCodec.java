package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeBook;
import dev.abros.rivet.core.TradeJournal;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Streaming conversion of legacy state into independently addressable checkpoint records.
 * Descriptions/history remain distinct from left/right escrow and player-owned cursors. */
public final class TradeSnapshotCodec {
    private TradeSnapshotCodec() {}
    public record Restored(TradeBook book, Map<String, TradeJournal.Drop> drops, Map<String, Long> delivered) {}
    public record Signature(long records, long bytes, String digest) {}

    /** Streaming byte-for-byte migration proof without materializing a second full legacy book. */
    public static Signature signature(Iterable<TradeCheckpoint.Entry> entries) throws IOException {
        var digest = TradeFiles.digest(); long records = 0, bytes = 0;
        for (var entry : entries) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Trade conversion interrupted");
            byte[] encoded = TradeCheckpoint.encode(entry);
            var header = java.nio.ByteBuffer.allocate(36).putInt(encoded.length).put(TradeFiles.digest().digest(encoded));
            digest.update(header.array()); digest.update(encoded); records++;
            bytes = Math.addExact(bytes, 36L + encoded.length);
        }
        return new Signature(records, bytes, java.util.HexFormat.of().formatHex(digest.digest()));
    }

    public static TradeBook legacy(JsonObject value) throws IOException {
        try {
            validateLegacyFields(value);
            var book = value.entrySet().isEmpty() ? new TradeBook() : Json.GSON.fromJson(value, TradeBook.class);
            validate(book); return book;
        } catch (RuntimeException invalid) { throw new IOException("Invalid legacy Trade state", invalid); }
    }

    /** Gson intentionally ignores unknown object fields; a migration must not silently erase them.
     * Item components remain an opaque string. Numeric ownership is checked before Gson can narrow it. */
    private static void validateLegacyFields(JsonObject value) {
        Json.keys(value, "snapshots", "history", "notices", "noticeSequence", "deals", "cursors", "cursorDeals", "blocked", "closedInbox");
        objects(value, "deals", deal -> {
            Json.keys(deal, "id", "a", "b", "nameA", "nameB", "status", "createdAt", "expires", "revision", "frozenAt", "gift",
                    "acceptedA", "acceptedB", "left", "right", "publishedLeft", "publishedRight", "previousLeft", "previousRight");
            for (String field : List.of("left", "right", "publishedLeft", "publishedRight", "previousLeft", "previousRight")) items(deal, field);
            for (String field : List.of("createdAt", "expires", "revision", "frozenAt")) exactLong(deal, field);
        });
        objects(value, "snapshots", snapshot -> { Json.keys(snapshot, "left", "right"); items(snapshot, "left"); items(snapshot, "right"); });
        if (value.has("history") && !value.get("history").isJsonNull()) for (var history : value.getAsJsonObject("history").entrySet()) {
            for (var raw : history.getValue().getAsJsonArray()) {
                var audit = raw.getAsJsonObject(); Json.keys(audit, "at", "actor", "action", "reason", "revision", "snapshot", "remainingA", "remainingB");
                for (String field : List.of("at", "revision", "remainingA", "remainingB")) exactLong(audit, field);
            }
        }
        objects(value, "cursors", TradeSnapshotCodec::item);
        objects(value, "notices", notice -> { Json.keys(notice, "recipient", "deal", "other", "event", "sequence"); exactLong(notice, "sequence"); });
        exactLong(value, "noticeSequence");
    }
    private static void objects(JsonObject value, String field, java.util.function.Consumer<JsonObject> consumer) {
        if (value.has(field) && !value.get(field).isJsonNull())
            for (var entry : value.getAsJsonObject(field).entrySet()) consumer.accept(entry.getValue().getAsJsonObject());
    }
    private static void items(JsonObject value, String field) {
        if (value.has(field) && !value.get(field).isJsonNull()) for (var entry : value.getAsJsonArray(field)) item(entry.getAsJsonObject());
    }
    private static void item(JsonObject item) {
        Json.keys(item, "data", "count"); Json.str(item, "data");
        if (!item.getAsJsonPrimitive("count").isNumber()) throw new IllegalArgumentException("Invalid Trade item count type");
        int count = item.get("count").getAsBigDecimal().intValueExact();
        if (count < 1 || count > 1_000_000_000) throw new IllegalArgumentException("Invalid Trade item count");
    }
    private static void exactLong(JsonObject value, String field) {
        if (!value.has(field)) return; // Historical missing optional fields retain their documented defaults.
        if (!value.getAsJsonPrimitive(field).isNumber()) throw new IllegalArgumentException("Invalid Trade integer type");
        value.get(field).getAsBigDecimal().longValueExact();
    }

    /** Source must belong to one stable committed cut for the duration of iteration. */
    public static Iterable<TradeCheckpoint.Entry> entries(TradeBook book, Map<String, TradeJournal.Drop> drops, Map<String, Long> delivered) {
        return () -> {
            var meta = new JsonObject(); meta.addProperty("noticeSequence", book.noticeSequence); meta.addProperty("lastOrdinal", book.deals.size());
            long[] ordinal = {0};
            var cursors = new HashSet<>(book.cursors.keySet()); cursors.addAll(book.cursorDeals.keySet());
            Stream<TradeCheckpoint.Entry> records = Stream.of(new TradeCheckpoint.Entry(TradeCheckpoint.Table.META, "book", meta));
            records = Stream.concat(records, book.deals.entrySet().stream().map(entry -> {
                var value = new JsonObject(); value.addProperty("ordinal", ++ordinal[0]); value.add("deal", Json.GSON.toJsonTree(entry.getValue()));
                return new TradeCheckpoint.Entry(TradeCheckpoint.Table.DEAL, entry.getKey(), value);
            }));
            records = Stream.concat(records, book.snapshots.entrySet().stream().map(entry -> record(TradeCheckpoint.Table.SNAPSHOT, entry.getKey(), entry.getValue())));
            records = Stream.concat(records, book.history.entrySet().stream().flatMap(entry -> java.util.stream.IntStream.range(entry.getValue().isEmpty() ? -1 : 0, entry.getValue().size()).mapToObj(index -> {
                var value = new JsonObject(); value.addProperty("deal", entry.getKey()); value.addProperty("ordinal", index);
                if (index >= 0) value.add("audit", Json.GSON.toJsonTree(entry.getValue().get(index)));
                return new TradeCheckpoint.Entry(TradeCheckpoint.Table.HISTORY, entry.getKey() + ":" + index, value);
            })));
            records = Stream.concat(records, cursors.stream().sorted().map(owner -> {
                var value = new JsonObject(); if (book.cursors.containsKey(owner)) value.add("item", Json.GSON.toJsonTree(book.cursors.get(owner)));
                if (book.cursorDeals.containsKey(owner)) value.addProperty("deal", book.cursorDeals.get(owner));
                return new TradeCheckpoint.Entry(TradeCheckpoint.Table.CURSOR, owner, value);
            }));
            records = Stream.concat(records, book.blocked.entrySet().stream().map(entry -> {
                var value = new JsonObject(); value.add("players", Json.GSON.toJsonTree(entry.getValue().stream().sorted().toList()));
                return new TradeCheckpoint.Entry(TradeCheckpoint.Table.BLOCKED, entry.getKey(), value);
            }));
            records = Stream.concat(records, book.closedInbox.stream().sorted().map(owner -> new TradeCheckpoint.Entry(TradeCheckpoint.Table.INBOX, owner, new JsonObject())));
            records = Stream.concat(records, book.notices.entrySet().stream().map(entry -> record(TradeCheckpoint.Table.NOTICE, entry.getKey(), entry.getValue())));
            records = Stream.concat(records, drops.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> record(TradeCheckpoint.Table.DROP, entry.getKey(), entry.getValue())));
            records = Stream.concat(records, delivered.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
                var value = new JsonObject(); value.addProperty("sequence", entry.getValue());
                return new TradeCheckpoint.Entry(TradeCheckpoint.Table.RECEIPT, entry.getKey(), value);
            }));
            return records.iterator();
        };
    }
    private static TradeCheckpoint.Entry record(TradeCheckpoint.Table table, String key, Object value) { return new TradeCheckpoint.Entry(table, key, Json.GSON.toJsonTree(value).getAsJsonObject()); }

    /** Migration verifier only; normal runtime rebuilds metadata and lazily loads bodies. */
    public static final class Reader {
        private final TradeBook book = new TradeBook();
        private final Map<String, TradeJournal.Drop> drops = new LinkedHashMap<>();
        private final Map<String, Long> delivered = new HashMap<>();
        private final Set<String> seen = new HashSet<>();
        private boolean meta;
        private long lastOrdinal, expectedOrdinal;
        public void accept(TradeCheckpoint.Entry entry) {
            if (!seen.add(entry.table() + ":" + entry.key())) throw new IllegalArgumentException("Duplicate Trade snapshot entry");
            var value = entry.value(); String key = entry.key();
            switch (entry.table()) {
                case META -> {
                    if (!key.equals("book") || meta) throw new IllegalArgumentException("Invalid Trade snapshot metadata");
                    Json.keys(value, "noticeSequence", "lastOrdinal"); book.noticeSequence = value.get("noticeSequence").getAsBigDecimal().longValueExact();
                    expectedOrdinal = value.get("lastOrdinal").getAsBigDecimal().longValueExact(); meta = true;
                }
                case DEAL -> {
                    Json.keys(value, "ordinal", "deal");
                    if (value.get("ordinal").getAsBigDecimal().longValueExact() != ++lastOrdinal) throw new IllegalArgumentException("Legacy Trade creation order changed");
                    book.deals.put(key, Json.GSON.fromJson(value.get("deal"), TradeBook.Deal.class));
                }
                case SNAPSHOT -> book.snapshots.put(key, Json.GSON.fromJson(value, TradeBook.Snapshot.class));
                case HISTORY -> {
                    Json.keys(value, "deal", "ordinal", "audit"); String deal = Json.str(value, "deal");
                    int ordinal = value.get("ordinal").getAsBigDecimal().intValueExact();
                    var history = book.history.computeIfAbsent(deal, ignored -> new ArrayList<>());
                    if (ordinal == -1 && key.equals(deal + ":-1") && history.isEmpty() && !value.has("audit")) break;
                    if (ordinal != history.size() || !key.equals(deal + ":" + ordinal)) throw new IllegalArgumentException("Invalid Trade history order");
                    history.add(Json.GSON.fromJson(value.get("audit"), TradeBook.Audit.class));
                }
                case CURSOR -> {
                    Json.keys(value, "item", "deal");
                    if (value.has("item")) book.cursors.put(key, Json.GSON.fromJson(value.get("item"), TradeBook.Item.class));
                    if (value.has("deal")) book.cursorDeals.put(key, Json.str(value, "deal"));
                }
                case BLOCKED -> {
                    Json.keys(value, "players"); var players = new HashSet<String>();
                    for (var player : value.getAsJsonArray("players")) if (!players.add(player.getAsString())) throw new IllegalArgumentException("Duplicate Trade block entry");
                    book.blocked.put(key, players);
                }
                case INBOX -> { Json.keys(value); book.closedInbox.add(key); }
                case NOTICE -> book.notices.put(key, Json.GSON.fromJson(value, TradeBook.Notice.class));
                case DROP -> {
                    var drop = Json.GSON.fromJson(value, TradeJournal.Drop.class);
                    if (!key.equals(drop.entity())) throw new IllegalArgumentException("Invalid Trade drop identity"); drops.put(key, drop);
                }
                case RECEIPT -> {
                    Json.keys(value, "sequence"); long sequence = value.get("sequence").getAsBigDecimal().longValueExact();
                    if (sequence < 0) throw new IllegalArgumentException("Invalid Trade delivery receipt"); delivered.put(key, sequence);
                }
                case PLAYER_RECEIPT -> throw new IllegalArgumentException("A legacy migration snapshot cannot contain v2 player receipts");
            }
        }
        public Restored finish() throws IOException {
            if (!meta || expectedOrdinal != lastOrdinal) throw new IOException("Trade snapshot metadata or creation order is incomplete");
            try { validate(book); } catch (RuntimeException invalid) { throw new IOException("Invalid Trade snapshot state", invalid); }
            return new Restored(book, Map.copyOf(drops), Map.copyOf(delivered));
        }
    }

    private static void validate(TradeBook book) {
        if (book == null || book.noticeSequence < 0 || book.deals == null || book.snapshots == null || book.history == null
                || book.notices == null || book.cursors == null || book.cursorDeals == null || book.blocked == null || book.closedInbox == null)
            throw new IllegalArgumentException("Incomplete Trade state");
        for (var entry : book.deals.entrySet()) {
            var deal = entry.getValue();
            if (deal == null || !entry.getKey().equals(deal.id) || deal.a == null || deal.b == null || deal.a.equals(deal.b)
                    || deal.revision < 1 || deal.left == null || deal.right == null || !List.of("draft", "open", "completed", "cancelled", "expired").contains(deal.status))
                throw new IllegalArgumentException("Invalid Trade deal identity or ownership");
            TradeBook.totals(deal.left); TradeBook.totals(deal.right);
        }
        for (var entry : book.history.entrySet()) {
            var deal = book.deals.get(entry.getKey());
            if (deal == null || entry.getValue() == null) throw new IllegalArgumentException("Orphan Trade history");
            for (var audit : entry.getValue()) if (audit == null || audit.revision() > deal.revision || !book.snapshots.containsKey(audit.snapshot()))
                throw new IllegalArgumentException("Invalid Trade audit reference");
        }
        for (var entry : book.cursorDeals.entrySet()) {
            var deal = book.deals.get(entry.getValue());
            if (deal == null || !deal.participant(entry.getKey())) throw new IllegalArgumentException("Invalid Trade cursor owner");
        }
        for (var cursor : book.cursors.values()) if (cursor == null) throw new IllegalArgumentException("Missing Trade cursor contents");
        for (var entry : book.notices.entrySet()) {
            var notice = entry.getValue(); var deal = book.deals.get(notice.deal());
            if (deal == null || !deal.participant(notice.recipient()) || !entry.getKey().equals(notice.recipient() + ":" + notice.deal())
                    || notice.sequence() < 1 || notice.sequence() > book.noticeSequence) throw new IllegalArgumentException("Invalid Trade notice reference");
        }
    }
}
