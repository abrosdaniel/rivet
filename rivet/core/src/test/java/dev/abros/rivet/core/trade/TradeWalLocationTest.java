package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeWalLocationTest {
    @TempDir Path root;
    private static JsonObject item(int count) { var value = new JsonObject(); value.addProperty("count", count); return value; }
    @Test void durableAppendAndReplayExposeTheSameImmutableRecordLocation() throws Exception {
        TradeWal.Location first;
        try (var wal = new TradeWal(root.resolve("wal"), 300)) {
            var transaction = UUID.randomUUID(); wal.append(TradeWal.Kind.PREPARE, transaction, item(64)); first = wal.lastLocation();
            wal.append(TradeWal.Kind.COMMIT, transaction, new JsonObject());
            var entries = new ArrayList<TradeWal.Entry>(); wal.replay(entries::add);
            assertEquals(first, entries.getFirst().location()); assertEquals(entries.getFirst(), wal.read(first));
            wal.read(first).payload().addProperty("count", 9000); assertEquals(64, wal.read(first).payload().get("count").getAsInt());
        }
        try (var reopened = new TradeWal(root.resolve("wal"), 300)) { assertEquals(64, reopened.read(first).payload().get("count").getAsInt()); }
    }
    @Test void cachedAddressCannotSubstituteAnotherSequenceHeaderOrEscapeItsDirectory() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            wal.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), item(64)); var at = wal.lastLocation();
            for (var invalid : List.of(
                    new TradeWal.Location("../outside.wal", at.offset(), at.length(), at.sequence(), at.hash()),
                    new TradeWal.Location(at.segment(), -1, at.length(), at.sequence(), at.hash()),
                    new TradeWal.Location(at.segment(), Long.MAX_VALUE, at.length(), at.sequence(), at.hash()),
                    new TradeWal.Location(at.segment(), at.offset(), at.length() + 1, at.sequence(), at.hash()),
                    new TradeWal.Location(at.segment(), at.offset(), at.length(), at.sequence() + 1, at.hash()),
                    new TradeWal.Location(at.segment(), at.offset(), at.length(), at.sequence(), "a".repeat(64))))
                assertThrows(IOException.class, () -> wal.read(invalid));
        }
    }
    @Test void corruptedBodyIsRejectedEvenWhenTheCachedHeaderStillMatches() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            wal.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), item(64)); var at = wal.lastLocation();
            Path file = root.resolve("wal").resolve(at.segment()); byte[] bytes = Files.readAllBytes(file); bytes[bytes.length - 2] ^= 1; Files.write(file, bytes);
            assertThrows(IOException.class, () -> wal.read(at));
        }
    }
    @Test void lazyBodyReadDoesNotScanTheArchiveWhileFullRecoveryStillDetectsCorruption() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"), 200)) {
            wal.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), item(64)); var first = wal.lastLocation();
            wal.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), item(32)); var last = wal.lastLocation();
            assertNotEquals(first.segment(), last.segment());
            Files.write(root.resolve("wal").resolve(first.segment()), new byte[]{0});
            assertEquals(32, wal.read(last).payload().get("count").getAsInt(), "One indexed read validates only its already selected record");
            assertThrows(IOException.class, () -> wal.replay(entry -> {}), "Opening/rebuilding still validates the complete selected chain");
        }
    }
    @Test void addressFromBeforeSelectedCheckpointCannotMasqueradeAsCurrentWalState() throws Exception {
        TradeWal.Location old; TradeWal.Head base;
        try (var wal = new TradeWal(root.resolve("wal"))) {
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), item(64)); old = wal.lastLocation(); base = wal.checkpointBoundary();
        }
        try (var reopened = new TradeWal(root.resolve("wal"), 1024, base)) { assertThrows(IOException.class, () -> reopened.read(old)); }
    }
}
