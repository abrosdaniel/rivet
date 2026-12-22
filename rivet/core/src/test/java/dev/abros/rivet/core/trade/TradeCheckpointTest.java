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

class TradeCheckpointTest {
    @TempDir Path root;
    private static JsonObject value(int count) { var result = new JsonObject(); result.addProperty("count", count); return result; }
    private static TradeCheckpoint.Entry entry(int count) { return new TradeCheckpoint.Entry(TradeCheckpoint.Table.DEAL, "preserved-id", value(count)); }
    private Path data(TradeCheckpoint checkpoint) { return root.resolve("checkpoints").resolve(checkpoint.descriptor().id()).resolve("state.bin"); }

    @Test void preparedCheckpointCannotReplaceCurrentBeforeActivation() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(64));
            var first = TradeCheckpoint.publish(root, wal, wal.head(), List.of(entry(64)));
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(32));
            var second = TradeCheckpoint.prepare(root, wal, wal.head(), List.of(entry(32)));
            assertEquals(first.descriptor(), TradeCheckpoint.open(root).descriptor());
            second.activate(root, wal);
            var reopened = TradeCheckpoint.open(root); reopened.requireJournal(wal);
            assertEquals(second.descriptor(), reopened.descriptor());
            var entries = new ArrayList<TradeCheckpoint.Entry>(); reopened.replay(entries::add);
            assertEquals(32, entries.getFirst().value().get("count").getAsInt());
            assertTrue(Files.exists(data(first)), "Previous recovery input is retained");
            assertThrows(IOException.class, () -> first.activate(root, wal));
            assertEquals(second.descriptor(), TradeCheckpoint.open(root).descriptor());
        }
    }

    @Test void corruptionNeverFallsBackToAnOlderGeneration() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(64));
            TradeCheckpoint.publish(root, wal, wal.head(), List.of(entry(64)));
            var second = TradeCheckpoint.publish(root, wal, wal.head(), List.of(entry(64)));
            byte[] original = Files.readAllBytes(data(second));
            byte[] corrupted = original.clone(); corrupted[corrupted.length - 2] ^= 1; Files.write(data(second), corrupted);
            assertThrows(IOException.class, () -> TradeCheckpoint.open(root));
            Files.write(data(second), original);
            Path manifest = data(second).resolveSibling("manifest.json"); Files.writeString(manifest, "{}");
            assertThrows(IOException.class, () -> TradeCheckpoint.open(root));
            Files.writeString(root.resolve("CURRENT"), "{}");
            assertThrows(IOException.class, () -> TradeCheckpoint.open(root));
        }
    }

    @Test void invalidPreparationPreservesTheSelectedGeneration() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            var valid = TradeCheckpoint.publish(root, wal, wal.head(), List.of());
            assertThrows(IOException.class, () -> TradeCheckpoint.prepare(root, wal, wal.head(), List.of(entry(64), entry(32))));
            assertEquals(valid.descriptor(), TradeCheckpoint.open(root).descriptor());
            var prepared = TradeCheckpoint.prepare(root, wal, wal.head(), List.of(entry(64)));
            Files.writeString(data(prepared), "partial write");
            assertThrows(IOException.class, () -> prepared.activate(root, wal));
            assertEquals(valid.descriptor(), TradeCheckpoint.open(root).descriptor());
        }
    }

    @Test void recoveryStagesBoundedEntriesInsteadOfBuildingOneBookSnapshot() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            Iterable<TradeCheckpoint.Entry> source = () -> java.util.stream.IntStream.range(0, 1000)
                    .mapToObj(i -> new TradeCheckpoint.Entry(TradeCheckpoint.Table.DEAL, "deal-" + i, value(i))).iterator();
            TradeCheckpoint.publish(root, wal, wal.head(), source);
            var checkpoint = TradeCheckpoint.open(root); long[] count = {0}, sum = {0};
            checkpoint.replay(entry -> { count[0]++; sum[0] += entry.value().get("count").getAsInt(); });
            assertEquals(1000, count[0]); assertEquals(999L * 1000 / 2, sum[0]);
        }
    }

    @Test void failingPushSourceKeepsThePreviouslySelectedCheckpoint() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            var previous = TradeCheckpoint.publish(root, wal, wal.head(), List.of(entry(64)));
            assertThrows(IOException.class, () -> TradeCheckpoint.publishFrom(root, wal, wal.head(), sink -> {
                sink.accept(entry(32)); throw new IOException("injected source read failure");
            }));
            assertEquals(previous.descriptor(), TradeCheckpoint.open(root).descriptor());
            var records = new ArrayList<TradeCheckpoint.Entry>(); TradeCheckpoint.open(root).replay(records::add);
            assertEquals(64, records.getFirst().value().get("count").getAsInt());
        }
    }

    @Test void indexedBodyReadChecksItsGenerationAndRecordChecksum() throws Exception {
        try (var wal = new TradeWal(root.resolve("wal"))) {
            var checkpoint = TradeCheckpoint.publish(root, wal, wal.head(), List.of(entry(64)));
            var addresses = new ArrayList<TradeCheckpoint.Location>(); checkpoint.replayIndexed((entry, location) -> addresses.add(location));
            var location = addresses.getFirst();
            assertEquals(64, checkpoint.read(location).value().get("count").getAsInt());
            assertThrows(IOException.class, () -> checkpoint.read(new TradeCheckpoint.Location(UUID.randomUUID().toString(), location.offset(), location.length(), location.digest())));
            byte[] bytes = Files.readAllBytes(data(checkpoint)); bytes[bytes.length - 2] ^= 1; Files.write(data(checkpoint), bytes);
            assertThrows(IOException.class, () -> checkpoint.read(location));
        }
    }

    @Test void verifiedCheckpointReplacesTheWalPrefixWithoutReplayingOldOwnership() throws Exception {
        TradeCheckpoint checkpoint;
        try (var wal = new TradeWal(root.resolve("wal"))) {
            var acknowledgments = TradeAcknowledgments.create(root, wal);
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(64)); acknowledgments.acknowledge(wal);
            checkpoint = TradeCheckpoint.publish(root, wal, wal.head(), List.of(entry(64)));
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(32)); acknowledgments.acknowledge(wal);
        }
        try (var wal = new TradeWal(root.resolve("wal"), 1024, checkpoint.descriptor().anchor())) {
            checkpoint.requireJournal(wal); assertEquals(2, TradeAcknowledgments.open(root, wal).head().sequence());
            var entries = new ArrayList<TradeWal.Entry>(); wal.replay(entries::add);
            assertEquals(List.of(2L), entries.stream().map(TradeWal.Entry::sequence).toList());
        }
        Files.delete(root.resolve("wal/00000000000000000001.wal")); // Only after verified checkpoint/HEAD; no production compactor yet.
        try (var wal = new TradeWal(root.resolve("wal"), 1024, checkpoint.descriptor().anchor())) {
            checkpoint.requireJournal(wal); assertEquals(2, TradeAcknowledgments.open(root, wal).head().sequence());
        }
        assertThrows(IOException.class, () -> new TradeWal(root.resolve("wal")), "A writer without the selected checkpoint must fail closed");
    }
}
