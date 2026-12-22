package dev.abros.rivet.core.trade;

import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeBook;
import dev.abros.rivet.core.TradeJournal;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeSnapshotCodecTest {
    @TempDir Path root;
    private static TradeBook fixture() {
        var book = new TradeBook(); var deal = book.create("a", "Alice", "b", "Bob", true, 1, 1000, 10);
        book.edit(deal.id, "a", deal.revision, List.of(new TradeBook.Item("shulker{contents,names,components}", 3000)), 256);
        book.action(deal.id, "a", deal.revision, "send", 2);
        book.edit(deal.id, "b", deal.revision, List.of(new TradeBook.Item("diamond{custom_data}", 64)), 256);
        book.action(deal.id, "b", deal.revision, "publish", 3);
        book.action(deal.id, "a", deal.revision, "accept", 4);
        book.edit(deal.id, "a", deal.revision, List.of(new TradeBook.Item("diamond{custom_data}", 32)), 256);
        book.cursors.put("a", new TradeBook.Item("diamond{custom_data}", 32)); book.cursorDeals.put("a", deal.id);
        var draft = book.create("c", "Carol", "d", "Dan", false, 5, 1000, 10);
        book.history.put(draft.id, new ArrayList<>()); book.closedInbox.add("c"); book.blocked.put("d", Set.of("a", "b"));
        return book;
    }

    @Test void checkpointConversionPreservesEveryLegacyFieldAndOpaqueItemComponent() throws Exception {
        var source = fixture(); String uuid = UUID.randomUUID().toString();
        var drops = Map.of(uuid, new TradeJournal.Drop(uuid, "minecraft:overworld", 256, 256));
        var receipts = Map.of(source.notices.keySet().iterator().next(), source.noticeSequence);
        var decoded = TradeSnapshotCodec.legacy(Json.GSON.toJsonTree(source).getAsJsonObject());
        try (var wal = new TradeWal(root.resolve("wal"))) {
            var signature = TradeSnapshotCodec.signature(TradeSnapshotCodec.entries(decoded, drops, receipts));
            var checkpoint = TradeCheckpoint.publish(root, wal, wal.head(), TradeSnapshotCodec.entries(decoded, drops, receipts));
            assertEquals(signature.digest(), checkpoint.descriptor().digest()); assertEquals(signature.bytes(), checkpoint.descriptor().bytes());
            assertEquals(signature.records(), checkpoint.descriptor().records());
            var reader = new TradeSnapshotCodec.Reader(); TradeCheckpoint.open(root).replay(reader::accept); var restored = reader.finish();
            // These fields are sets: immutable Set.of deliberately randomizes iteration order
            // across JVMs, while checkpoint serialization canonicalizes it for stable hashes.
            assertEquals(source.blocked, restored.book().blocked);
            assertEquals(source.closedInbox, restored.book().closedInbox);
            var expected = Json.GSON.toJsonTree(source).getAsJsonObject();
            var actual = Json.GSON.toJsonTree(restored.book()).getAsJsonObject();
            expected.remove("blocked"); actual.remove("blocked");
            expected.remove("closedInbox"); actual.remove("closedInbox");
            assertEquals(expected, actual);
            assertEquals(new ArrayList<>(source.deals.keySet()), new ArrayList<>(restored.book().deals.keySet()), "Creation order survives clocks and checkpoint conversion");
            assertEquals(drops, restored.drops()); assertEquals(receipts, restored.delivered());
            assertEquals(32, restored.book().cursors.get("a").count());
        }
    }

    @Test void unknownLegacyFieldsAndBrokenAuditReferencesStopConversion() throws Exception {
        var value = Json.GSON.toJsonTree(fixture()).getAsJsonObject(); value.addProperty("unknownOwnership", 64);
        assertThrows(IOException.class, () -> TradeSnapshotCodec.legacy(value));
        value.remove("unknownOwnership"); value.getAsJsonObject("snapshots").asMap().clear();
        assertThrows(IOException.class, () -> TradeSnapshotCodec.legacy(value));
    }

    @Test void missingMetadataOrDuplicateRecordCannotSilentlyRestoreAnEmptyBook() {
        var reader = new TradeSnapshotCodec.Reader(); assertThrows(IOException.class, reader::finish);
        var entries = TradeSnapshotCodec.entries(fixture(), Map.of(), Map.of()).iterator(); var first = entries.next();
        reader.accept(first); assertThrows(IllegalArgumentException.class, () -> reader.accept(first));
    }

    @Test void unknownNestedOwnershipAndHistoryFieldsStopBeforeConversion() {
        for (String where : List.of("deal", "item", "snapshot", "audit", "notice", "cursor")) {
            var value = Json.GSON.toJsonTree(fixture()).getAsJsonObject();
            var deals = value.getAsJsonObject("deals"); String id = deals.keySet().iterator().next();
            var target = switch (where) {
                case "deal" -> deals.getAsJsonObject(id);
                case "item" -> deals.getAsJsonObject(id).getAsJsonArray("left").get(0).getAsJsonObject();
                case "snapshot" -> value.getAsJsonObject("snapshots").entrySet().iterator().next().getValue().getAsJsonObject();
                case "audit" -> value.getAsJsonObject("history").getAsJsonArray(id).get(0).getAsJsonObject();
                case "notice" -> value.getAsJsonObject("notices").entrySet().iterator().next().getValue().getAsJsonObject();
                default -> value.getAsJsonObject("cursors").getAsJsonObject("a");
            };
            target.addProperty("futureOwnership", 64);
            assertThrows(IOException.class, () -> TradeSnapshotCodec.legacy(value), where);
        }
    }

    @Test void fractionalOrOverflowedCountsCannotBeNarrowedDuringMigration() {
        for (String count : List.of("1.5", "4294967297", "-1", "1000000001")) {
            var value = Json.GSON.toJsonTree(fixture()).getAsJsonObject();
            value.getAsJsonObject("cursors").getAsJsonObject("a").addProperty("count", new java.math.BigDecimal(count));
            assertThrows(IOException.class, () -> TradeSnapshotCodec.legacy(value), count);
        }
    }
}
