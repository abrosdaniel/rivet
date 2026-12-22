package dev.abros.rivet.core.trade;

import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeBook;
import dev.abros.rivet.core.TradeJournal;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeMigrationTest {
    @TempDir Path root;
    static TradeBook seed(Path root) throws Exception {
        var book = new TradeBook(); var deal = book.create("a", "Alice", "b", "Bob", false, 1, 1000, 10);
        book.edit(deal.id, "a", deal.revision, List.of(new TradeBook.Item("shulker{opaque_components}", 64)), 100);
        book.action(deal.id, "a", deal.revision, "send", 2);
        var journal = new TradeJournal(root); journal.prepare(Json.GSON.toJsonTree(book).getAsJsonObject(), "", "seed"); journal.commit();
        Json.write(root.resolve("notice-receipts.json"), Map.of("b:" + deal.id, book.noticeSequence));
        return book;
    }
    @Test void conversionPreservesBackupAndFencesLegacyBeforePublishingNewFormat() throws Exception {
        var expected = seed(root); byte[] original = Files.readAllBytes(root.resolve("book.json")); Path target;
        try (var migration = TradeMigration.open(root, (player, receipt) -> false)) {
            assertEquals(TradeMigration.Phase.BACKED_UP, migration.phase());
            assertArrayEquals(original, Files.readAllBytes(migration.backup().resolve("book.json")));
            assertThrows(IOException.class, migration::activate); assertThrows(IOException.class, migration::fence);
            migration.convert(); target = migration.target(); assertFalse(Files.exists(root.resolve("CURRENT")));
            migration.fence(); assertTrue(Files.exists(root.resolve("pending.json"))); assertFalse(Files.exists(root.resolve("CURRENT")));
            assertThrows(RuntimeException.class, () -> new TradeJournal(root).recover((player, receipt) -> false));
            assertEquals(target, migration.activate()); assertEquals(TradeMigration.Phase.ACTIVE, migration.phase());
        }
        try (var migration = TradeMigration.open(root, (player, receipt) -> { throw new AssertionError("Legacy receipt recovery must not rerun after the fence"); })) {
            migration.convert(); migration.fence(); assertEquals(target, migration.activate());
        }
        var reader = new TradeSnapshotCodec.Reader(); TradeCheckpoint.open(target).replay(reader::accept); var restored = reader.finish();
        assertEquals(Json.GSON.toJsonTree(expected), Json.GSON.toJsonTree(restored.book()));
        assertEquals(Map.of("b:" + expected.deals.keySet().iterator().next(), expected.noticeSequence), restored.delivered());
        assertArrayEquals(original, Files.readAllBytes(root.resolve("book.json")));
    }

    @Test void legacyReceiptRecoveryPrecedesBackupAndRetainsDropTombstones() throws Exception {
        var book = seed(root); var changed = Json.GSON.fromJson(Json.GSON.toJson(book), TradeBook.class);
        var deal = changed.deals.values().iterator().next(); deal.left = List.of(new TradeBook.Item("shulker{opaque_components}", 32)); deal.revision++;
        String drop = UUID.randomUUID().toString(); var journal = new TradeJournal(root);
        journal.prepare(Json.GSON.toJsonTree(changed).getAsJsonObject(), "a", "uncommitted", new TradeJournal.Drop(drop, "minecraft:overworld", 256, 256));
        try (var migration = TradeMigration.open(root, (player, receipt) -> false)) {
            assertFalse(Files.exists(root.resolve("pending.json")));
            assertEquals(Json.GSON.toJsonTree(book), Json.read(migration.backup().resolve("book.json")));
            migration.convert(); migration.fence(); var target = migration.activate();
            var reader = new TradeSnapshotCodec.Reader(); TradeCheckpoint.open(target).replay(reader::accept);
            assertTrue(reader.finish().drops().containsKey(drop));
        }
    }

    @Test void changedSourceOrBackupCannotBeUsedToInstallAFormatFence() throws Exception {
        seed(root); Path backup;
        try (var migration = TradeMigration.open(root, (player, receipt) -> false)) {
            backup = migration.backup(); Files.writeString(root.resolve("book.json"), "{}");
            assertThrows(IOException.class, migration::convert); assertFalse(Files.exists(root.resolve("pending.json")));
        }
        Files.writeString(backup.resolve("book.json"), "{}");
        assertThrows(IOException.class, () -> TradeMigration.open(root, (player, receipt) -> false));
    }

    @Test void corruptConvertedTargetDoesNotBlockLegacyUntilTheTargetIsVerified() throws Exception {
        seed(root);
        try (var migration = TradeMigration.open(root, (player, receipt) -> false)) {
            migration.convert(); Files.writeString(migration.target().resolve("CURRENT"), "{}");
            assertThrows(IOException.class, migration::fence);
            assertFalse(Files.exists(root.resolve("pending.json"))); assertFalse(Files.exists(root.resolve("CURRENT")));
            assertFalse(new TradeJournal(root).recover((player, receipt) -> false).entrySet().isEmpty());
        }
    }

    @Test void missingMigrationStateNeverReopensLegacyOwnershipBehindAFence() throws Exception {
        seed(root);
        try (var migration = TradeMigration.open(root, (player, receipt) -> false)) { migration.convert(); migration.fence(); }
        Files.delete(root.resolve("migration-v2.json"));
        assertThrows(IOException.class, () -> TradeMigration.open(root, (player, receipt) -> false));
        assertTrue(Files.exists(root.resolve("pending.json")));
    }
}
