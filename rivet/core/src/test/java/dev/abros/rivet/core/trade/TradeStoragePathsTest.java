package dev.abros.rivet.core.trade;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeStoragePathsTest {
    @TempDir Path temporary;
    private static void link(Path alias, Path target) throws IOException {
        try { Files.createSymbolicLink(alias, target.toAbsolutePath()); }
        catch (UnsupportedOperationException | java.nio.file.FileSystemException unsupported) {
            if (!System.getProperty("os.name", "").startsWith("Windows")) throw unsupported;
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Windows runner does not grant symbolic-link creation");
        }
    }

    @Test void aLinkedStorageRootIsRejectedBeforeCreatingFiles() throws Exception {
        Path real = Files.createDirectory(temporary.resolve("real")), alias = temporary.resolve("alias"); link(alias, real);
        assertThrows(IOException.class, () -> new TradeWal(alias));
        assertThrows(IOException.class, () -> TradeMigration.open(alias, (player, receipt) -> false));
        assertThrows(IOException.class, () -> TradeCheckpoint.open(alias));
        try (var files = Files.list(real)) { assertEquals(0, files.count()); }
    }

    @Test void linkedBackupParentCannotRedirectMigrationCopies() throws Exception {
        Path root = temporary.resolve("trades"), outside = Files.createDirectory(temporary.resolve("outside")); TradeMigrationTest.seed(root);
        byte[] book = Files.readAllBytes(root.resolve("book.json")); link(root.resolve("legacy-backups"), outside);
        assertThrows(IOException.class, () -> TradeMigration.open(root, (player, receipt) -> false));
        assertArrayEquals(book, Files.readAllBytes(root.resolve("book.json")));
        try (var files = Files.list(outside)) { assertEquals(0, files.count()); }
    }

    @Test void linkedCheckpointParentCannotRedirectSnapshotData() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("trades")), outside = Files.createDirectory(temporary.resolve("outside"));
        try (var wal = new TradeWal(root.resolve("wal"))) {
            link(root.resolve("checkpoints"), outside);
            assertThrows(IOException.class, () -> TradeCheckpoint.publish(root, wal, wal.head(), List.of()));
        }
        try (var files = Files.list(outside)) { assertEquals(0, files.count()); }
    }

    @Test void linkedConvertedTargetCannotBeSelectedByTheLegacyFence() throws Exception {
        Path root = temporary.resolve("trades"); TradeMigrationTest.seed(root); Path target;
        try (var migration = TradeMigration.open(root, (player, receipt) -> false)) { migration.convert(); target = migration.target(); }
        Path moved = temporary.resolve("moved-target"); Files.move(target, moved); link(target, moved);
        try (var migration = TradeMigration.open(root, (player, receipt) -> false)) { assertThrows(IOException.class, migration::fence); }
        assertFalse(Files.exists(root.resolve("pending.json"))); assertFalse(Files.exists(root.resolve("CURRENT")));
    }

    @Test void linkedCheckpointGenerationCannotBypassLeafNoFollowProtection() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("trades")); TradeCheckpoint checkpoint;
        try (var wal = new TradeWal(root.resolve("wal"))) { checkpoint = TradeCheckpoint.publish(root, wal, wal.head(), List.of()); }
        Path generation = root.resolve("checkpoints").resolve(checkpoint.descriptor().id());
        Path moved = temporary.resolve("moved-generation"); Files.move(generation, moved); link(generation, moved);
        assertThrows(IOException.class, () -> TradeCheckpoint.open(root));
    }
}
