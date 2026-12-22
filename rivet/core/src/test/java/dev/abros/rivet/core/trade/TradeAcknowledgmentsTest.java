package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeAcknowledgmentsTest {
    @TempDir Path root;
    private static JsonObject value() { var result = new JsonObject(); result.addProperty("count", 64); return result; }

    @Test void independentHeadDetectsRemovalOfAnAcknowledgedCompleteSuffix() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"), 160)) {
            var acknowledgments = TradeAcknowledgments.create(root, wal);
            wal.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value());
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value()); acknowledgments.acknowledge(wal);
            assertEquals(wal.head(), acknowledgments.head());
        }
        try (var segments = Files.list(root.resolve("wal"))) { Files.delete(segments.filter(p -> p.toString().endsWith(".wal")).sorted().toList().getLast()); }
        try (var wal = new TradeWal(root.resolve("wal"))) {
            assertThrows(IOException.class, () -> TradeAcknowledgments.open(root, wal));
            assertThrows(IOException.class, () -> wal.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value()));
        }
    }

    @Test void committedButUnacknowledgedTailRemainsAvailableForRecovery() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            var acknowledgments = TradeAcknowledgments.create(root, wal);
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value()); acknowledgments.acknowledge(wal);
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value()); // Crash before the next acknowledgment file.
        }
        try (var wal = new TradeWal(root.resolve("wal"))) {
            var acknowledgments = TradeAcknowledgments.open(root, wal);
            assertEquals(1, acknowledgments.head().sequence()); assertEquals(2, wal.head().sequence());
            acknowledgments.acknowledge(wal); assertEquals(wal.head(), acknowledgments.head());
        }
    }

    @Test void missingHeadIsNotReinitializedFromPotentiallyTruncatedLog() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            TradeAcknowledgments.create(root, wal); wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value());
            Files.delete(root.resolve("HEAD"));
            assertThrows(IOException.class, () -> TradeAcknowledgments.open(root, wal));
            assertThrows(IOException.class, () -> TradeAcknowledgments.create(root, wal));
        }
    }

    @Test void ambiguousWalForceCannotBeAcknowledgedFromAnOldInMemoryHead() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            var acknowledgments = TradeAcknowledgments.create(root, wal);
            wal.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value());
            TradeWalFaultChannel.install(wal, -1, () -> {}, true);
            assertThrows(IOException.class, () -> wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value()));
            assertThrows(IOException.class, () -> acknowledgments.acknowledge(wal));
            assertEquals(0, acknowledgments.head().sequence());
        }
    }

    @Test void malformedHeadAlwaysFailsAsStorageError() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            TradeAcknowledgments.create(root, wal);
            for (String malformed : new String[]{"{}", "[]", "{\"format\":2,\"sequence\":0.5,\"hash\":\"bad\"}", "{broken"}) {
                Files.writeString(root.resolve("HEAD"), malformed);
                assertThrows(IOException.class, () -> TradeAcknowledgments.open(root, wal));
            }
        }
    }
}
