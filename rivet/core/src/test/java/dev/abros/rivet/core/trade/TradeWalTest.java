package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeWalTest {
    @TempDir Path directory;
    private static JsonObject value(int count) { var result = new JsonObject(); result.addProperty("count", count); return result; }
    private List<Path> segments() throws IOException { try (var files = Files.list(directory)) { return files.filter(p -> p.toString().endsWith(".wal")).sorted().toList(); } }

    @Test void orderedTransactionsSurviveRotationAndReopen() throws Exception {
        UUID transaction = UUID.randomUUID(); TradeWal.Head head;
        try (var log = new TradeWal(directory, 160)) {
            assertEquals(1, log.append(TradeWal.Kind.PREPARE, transaction, value(64)));
            assertEquals(2, log.append(TradeWal.Kind.COMMIT, transaction, value(0)));
            head = log.head();
        }
        assertEquals(2, segments().size());
        try (var log = new TradeWal(directory, 160)) {
            var records = new ArrayList<TradeWal.Entry>(); log.replay(records::add);
            assertEquals(List.of(1L, 2L), records.stream().map(TradeWal.Entry::sequence).toList());
            assertEquals(transaction, records.getFirst().transaction());
            assertEquals(64, records.getFirst().payload().get("count").getAsInt());
            assertEquals(head, log.head()); assertTrue(log.incompleteTail().isEmpty());
            assertEquals(3, log.append(TradeWal.Kind.ABORT, UUID.randomUUID(), value(0)));
        }
    }

    @Test void secondWriterCannotOpenTheSameJournal() throws Exception {
        try (var first = new TradeWal(directory)) {
            assertThrows(IOException.class, () -> new TradeWal(directory));
            assertEquals(1, first.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(1)));
        }
        try (var replacement = new TradeWal(directory)) { assertEquals(1, replacement.head().sequence()); }
    }

    @Test void incompleteFinalHeaderNeedsExplicitReceiptReconciliation() throws Exception {
        try (var log = new TradeWal(directory)) { log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64)); }
        var file = segments().getFirst(); long valid = Files.size(file);
        Files.write(file, new byte[]{0x52, 0x56, 0x57}, StandardOpenOption.APPEND);
        try (var log = new TradeWal(directory)) {
            assertEquals(valid, log.incompleteTail().orElseThrow().offset());
            var prefix = new ArrayList<TradeWal.Entry>(); log.replay(prefix::add); assertEquals(1, prefix.size());
            assertThrows(IOException.class, () -> log.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(0)));
            assertThrows(IOException.class, () -> log.discardIncompleteTail(0));
            assertEquals(valid + 3, Files.size(file));
            log.discardIncompleteTail(1); assertEquals(valid, Files.size(file));
            assertEquals(2, log.append(TradeWal.Kind.COMMIT, prefix.getFirst().transaction(), value(0)));
        }
    }

    @Test void incompleteFinalPayloadPreservesThePreviousDurableRecord() throws Exception {
        try (var log = new TradeWal(directory)) {
            log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64));
            log.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(0));
        }
        var file = segments().getFirst();
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.truncate(channel.size() - 1); }
        try (var log = new TradeWal(directory)) {
            assertEquals(1, log.head().sequence()); assertTrue(log.incompleteTail().isPresent());
            log.discardIncompleteTail(1);
        }
        try (var log = new TradeWal(directory)) { assertEquals(1, log.head().sequence()); assertTrue(log.incompleteTail().isEmpty()); }
    }

    @Test void fullChecksumFailureIsNeverTreatedAsAnIncompleteTail() throws Exception {
        try (var log = new TradeWal(directory)) { log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64)); }
        var file = segments().getFirst(); byte[] original = Files.readAllBytes(file);
        byte[] changed = original.clone(); changed[changed.length - 2] ^= 1; Files.write(file, changed);
        var failure = assertThrows(IOException.class, () -> new TradeWal(directory));
        assertTrue(failure.getMessage().contains("payload checksum")); assertArrayEquals(changed, Files.readAllBytes(file));
        Files.write(file, original); changed = original.clone(); changed[19] ^= 1; Files.write(file, changed);
        assertTrue(assertThrows(IOException.class, () -> new TradeWal(directory)).getMessage().contains("header checksum"));
        assertArrayEquals(changed, Files.readAllBytes(file));
    }

    @Test void missingOrReorderedSegmentFailsClosed() throws Exception {
        try (var log = new TradeWal(directory, 160)) {
            log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64));
            log.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(0));
        }
        var first = segments().getFirst(); Files.delete(first);
        assertTrue(assertThrows(IOException.class, () -> new TradeWal(directory)).getMessage().contains("segment"));
    }

    @Test void incompleteNonFinalSegmentCannotBeDiscarded() throws Exception {
        try (var log = new TradeWal(directory, 160)) {
            log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64));
            log.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(0));
        }
        Files.write(segments().getFirst(), new byte[]{0, 1}, StandardOpenOption.APPEND);
        var failure = assertThrows(IOException.class, () -> new TradeWal(directory));
        assertTrue(failure.getMessage().contains("before the final"));
    }

    @Test void replayCannotAppendOrSilentlyRepeatDurableRecords() throws Exception {
        try (var log = new TradeWal(directory)) {
            log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64));
            log.replay(entry -> assertThrows(IOException.class, () -> log.append(TradeWal.Kind.COMMIT, entry.transaction(), value(0))));
            assertEquals(1, log.head().sequence());
            log.close(); log.close();
            assertThrows(IOException.class, () -> log.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(0)));
        }
    }

    @Test void ambiguousIoFailureQuarantinesWriterUntilReopen() throws Exception {
        try (var log = new TradeWal(directory)) {
            log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64));
            var field = TradeWal.class.getDeclaredField("writer"); field.setAccessible(true);
            ((FileChannel) field.get(log)).close();
            assertThrows(IOException.class, () -> log.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(0)));
            assertTrue(assertThrows(IOException.class, () -> log.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(0))).getMessage().contains("unresolved"));
        }
        try (var reopened = new TradeWal(directory)) { assertEquals(1, reopened.head().sequence()); }
    }
    @Test void forceFailureMayHaveCommittedBytesButNeverPermitsBlindRetry() throws Exception {
        UUID transaction = UUID.randomUUID();
        try (var log = new TradeWal(directory)) {
            log.append(TradeWal.Kind.PREPARE, transaction, value(64));
            TradeWalFaultChannel.install(log, -1, () -> {}, true);
            assertThrows(IOException.class, () -> log.append(TradeWal.Kind.COMMIT, transaction, value(0)));
            assertEquals(1, log.head().sequence()); // Caller did not receive a successful acknowledgment.
            assertTrue(assertThrows(IOException.class, () -> log.append(TradeWal.Kind.COMMIT, transaction, value(0))).getMessage().contains("unresolved"));
        }
        try (var log = new TradeWal(directory)) {
            var entries = new ArrayList<TradeWal.Entry>(); log.replay(entries::add);
            assertEquals(2, entries.size()); assertEquals(TradeWal.Kind.COMMIT, entries.getLast().kind());
            assertEquals(transaction, entries.getLast().transaction());
        }
    }

    @Test void independentlySavedAnchorDetectsADeletedFinalSegment() throws Exception {
        TradeWal.Head receipt;
        try (var log = new TradeWal(directory, 160)) {
            log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64));
            log.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(0)); receipt = log.head();
        }
        Files.delete(segments().getLast());
        try (var log = new TradeWal(directory)) {
            assertEquals(1, log.head().sequence()); // A chain alone cannot distinguish a removed complete suffix.
            assertThrows(IOException.class, () -> log.requirePrefix(receipt));
            assertThrows(IOException.class, () -> log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64)));
        }
    }

    @Test void independentlySavedAnchorDetectsTruncationExactlyAtARecordBoundary() throws Exception {
        TradeWal.Head receipt; long firstLength;
        try (var log = new TradeWal(directory)) {
            log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64)); firstLength = Files.size(segments().getFirst());
            log.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(0)); receipt = log.head();
        }
        try (var channel = FileChannel.open(segments().getFirst(), StandardOpenOption.WRITE)) { channel.truncate(firstLength); }
        try (var log = new TradeWal(directory)) { assertThrows(IOException.class, () -> log.requirePrefix(receipt)); }
    }

    @Test void checkpointAnchorMayPrecedeTheLatestRecordButCannotReferToAnotherChain() throws Exception {
        try (var log = new TradeWal(directory)) {
            log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), value(64)); var checkpoint = log.head();
            log.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(0));
            log.requirePrefix(checkpoint); log.requirePrefix(log.head());
            assertThrows(IOException.class, () -> log.requirePrefix(new TradeWal.Head(checkpoint.sequence(), "0".repeat(64))));
        }
    }

    @Test void payloadLimitCountsEncodedUtf8AndEscapesWithoutBuildingAnUnboundedString() throws Exception {
        var payload = new JsonObject(); payload.addProperty("text", "Алмаз\n<&> \uD83D\uDC8E");
        byte[] expected = dev.abros.rivet.core.Json.GSON.toJson(payload).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertArrayEquals(expected, TradeWal.encodePayload(payload, expected.length));
        assertThrows(IOException.class, () -> TradeWal.encodePayload(payload, expected.length - 1));
        payload.addProperty("text", "x".repeat(100_000));
        assertThrows(IOException.class, () -> TradeWal.encodePayload(payload, 1024));
        assertEquals(0, segments().size());
    }

    @Test void writerRejectsTreesThatTheRecoveryReaderCannotAccept() throws Exception {
        var root = new JsonObject(); var nested = root;
        for (int i = 0; i < 35; i++) { var next = new JsonObject(); nested.add("nested", next); nested = next; }
        try (var log = new TradeWal(directory)) {
            assertThrows(IOException.class, () -> log.append(TradeWal.Kind.PREPARE, UUID.randomUUID(), root));
            assertEquals(0, log.head().sequence()); assertTrue(segments().isEmpty());
        }
    }

}
