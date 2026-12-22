package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradePreparationTest {
    @TempDir Path root;
    @Test void missingPreparationFileIsNeverRecreatedByOpenEvenForAnEmptyWal() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            assertThrows(IOException.class, () -> TradePreparation.open(root, wal));
            TradePreparation.create(root, wal); assertThrows(IOException.class, () -> TradePreparation.create(root, wal));
            Files.delete(root.resolve("PREPARED")); assertThrows(IOException.class, () -> TradePreparation.open(root, wal));
        }
    }
    @Test void preparationCannotClearUntilTerminalWalAndAcknowledgedHeadAreDurable() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            var acknowledgments = TradeAcknowledgments.create(root, wal); var preparation = TradePreparation.create(root, wal);
            var transaction = UUID.randomUUID(); wal.append(TradeWal.Kind.PREPARE, transaction, new JsonObject()); preparation.record(wal, transaction);
            assertThrows(IOException.class, () -> preparation.clear(wal, acknowledgments));
            wal.append(TradeWal.Kind.COMMIT, transaction, new JsonObject());
            assertThrows(IOException.class, () -> preparation.clear(wal, acknowledgments));
            acknowledgments.acknowledge(wal); preparation.clear(wal, acknowledgments);
            assertNull(TradePreparation.open(root, wal).anchor());
        }
    }
    @Test void malformedAnchorCannotFallBackToAnEmptyPreparation() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            TradePreparation.create(root, wal); Files.writeString(root.resolve("PREPARED"), "{}");
            assertThrows(IOException.class, () -> TradePreparation.open(root, wal));
        }
    }
    @Test void unrelatedWriterCannotOverwriteAnotherStoresPreparation() throws Exception {
        try (var first = new TradeWal(root.resolve("first")); var other = new TradeWal(root.resolve("other"))) {
            var preparation = TradePreparation.create(root, first);
            other.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), new JsonObject());
            assertThrows(IOException.class, () -> preparation.record(other, UUID.randomUUID())); assertNull(preparation.anchor());
        }
    }
}
