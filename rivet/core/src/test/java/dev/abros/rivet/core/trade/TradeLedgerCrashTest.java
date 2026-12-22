package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeJournal;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real process kills of the core protocol, using a durable synthetic player file.
 * This does not replace native playerdata/ItemEntity Q05 integration scenarios. */
class TradeLedgerCrashTest {
    @TempDir Path root;
    static final UUID STORE = UUID.fromString("b6663ecd-04dd-4c1f-b0f2-74a7b3233821");
    static final String PLAYER = "74fe58d5-50af-45e8-9f17-904174fb2a88";
    static final String DROP = "6b18e048-7879-4a43-acb0-d18057b2cb33";
    @Test void killedAfterPrepareRejectsPossibleDropWithoutCreatingInventory() throws Exception { crash("prepared", 0, true); }
    @Test void killedAfterPlayerSaveCompletesOwnershipExactlyOnce() throws Exception { crash("player", 64, false); }
    @Test void killedAfterCommitBeforeHeadAckKeepsOwnershipExactlyOnce() throws Exception { crash("commit", 64, false); }
    @Test void killedAfterHeadAckKeepsOwnershipExactlyOnce() throws Exception { crash("ack", 64, false); }
    @Test void killedAfterDropRejectionBeforeAbortKeepsTombstone() throws Exception { crash("reject", 0, true); }
    @Test void killedAfterAbortKeepsTombstone() throws Exception { crash("abort", 0, true); }
    @Test void killedDuringCommitHeaderUsesPlayerReceiptBeforeDiscardingTail() throws Exception { crash("header", 64, false); }
    @Test void killedAfterPrepareForceBeforeIndependentAnchorHasNoExternalTransfer() throws Exception { crash("beforeAnchor", 0, true); }
    @Test void killedAfterHeadBeforeAnchorClearReconcilesTheSameCommit() throws Exception { crash("beforeClear", 64, false); }

    private void crash(String point, int expected, boolean rejected) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        String classpath = location(Child.class) + File.pathSeparator + location(TradeWal.class) + File.pathSeparator + location(JsonObject.class);
        var log = root.resolve("child.log");
        var child = new ProcessBuilder(java, "-cp", classpath, Child.class.getName(), root.toString(), point).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
                while (!Files.exists(root.resolve("checkpoint"))) {
                    if (!child.isAlive()) fail("Ledger child exited before boundary: " + Files.readString(log));
                    Thread.sleep(10);
                }
            });
            child.destroyForcibly(); assertTrue(child.waitFor(10, TimeUnit.SECONDS)); assertNotEquals(0, child.exitValue());
            dev.abros.rivet.core.CrashProcess.awaitRelease(root);
            TradeWal.Head first = null;
            for (int attempt = 0; attempt < 2; attempt++) try (var wal = new TradeWal(root.resolve("wal"))) {
                var physical = playerFile(root); var state = new State(null, "");
                var ledger = TradeLedger.open(STORE, wal, TradeAcknowledgments.open(root, wal), TradePreparation.open(root, wal), Map.of(), Map.of(), physical, state);
                assertEquals(expected, state.count); assertEquals(expected == 0 ? 0 : 1, state.commits);
                assertEquals(rejected, ledger.rejectedDrops().containsKey(DROP));
                assertEquals(expected, readInventory(root), "Synthetic player inventory is never invented or rolled back by the ledger");
                if (first == null) first = ledger.stableCut().head(); else assertEquals(first, ledger.stableCut().head());
            }
        } finally { if (child.isAlive()) { child.destroyForcibly(); child.waitFor(10, TimeUnit.SECONDS); } }
    }
    private static String location(Class<?> type) throws Exception { return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(); }
    private static Map<String, String> playerFile(Path root) throws IOException {
        if (!Files.exists(root.resolve("player.json"))) return Map.of();
        var value = Json.parse(Files.readString(root.resolve("player.json")), 4096);
        return Map.of(PLAYER, value.get("receipt").getAsString());
    }
    private static int readInventory(Path root) throws IOException {
        return Files.exists(root.resolve("player.json")) ? Json.parse(Files.readString(root.resolve("player.json")), 4096).get("count").getAsInt() : 0;
    }
    static final class State implements TradeLedger.Reducer {
        int count, commits;
        final Runnable stop;
        final String point;
        State(Runnable stop, String point) { this.stop = stop; this.point = point; }
        public void commit(UUID transaction, JsonObject mutation, TradeWal.Location preparation) { if (point.equals("commit")) stop.run(); count += mutation.get("count").getAsInt(); commits++; }
        public void rejectDrop(TradeJournal.Drop drop) { if (point.equals("reject")) stop.run(); }
    }
    public static final class Child {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]); String point = args[1]; var wal = new TradeWal(root.resolve("wal"));
            Runnable stop = () -> {
                try { Files.writeString(root.resolve("checkpoint"), point); new CountDownLatch(1).await(); }
                catch (Exception error) { throw new IllegalStateException(error); }
            };
            var baseline = new JsonObject(); baseline.addProperty("count", 0); baseline.addProperty("receipt", "");
            TradeFiles.write(root.resolve("player.json"), Json.GSON.toJson(baseline).getBytes(StandardCharsets.UTF_8));
            var acknowledgments = TradeAcknowledgments.create(root, wal);
            var ledger = TradeLedger.open(STORE, wal, acknowledgments, TradePreparation.create(root, wal), Map.of(), Map.of(), playerFile(root), new State(stop, point));
            var mutation = new JsonObject(); mutation.addProperty("count", 64);
            if (point.equals("beforeAnchor")) { wal.checkpointBoundary(); TradeWalFaultChannel.pauseAfterForce(wal, stop); }
            var ticket = ledger.prepare(UUID.randomUUID(), PLAYER, mutation, new TradeJournal.Drop(DROP, "minecraft:overworld", 256, 256), who -> playerFile(root).get(who));
            if (point.equals("prepared")) stop.run();
            if (point.equals("reject") || point.equals("abort")) { ledger.abort(ticket, false, who -> ""); stop.run(); }
            var player = new JsonObject(); player.addProperty("count", 64); player.addProperty("receipt", ticket.receipt());
            TradeFiles.write(root.resolve("player.json"), Json.GSON.toJson(player).getBytes(StandardCharsets.UTF_8));
            if (point.equals("player")) stop.run();
            if (point.equals("beforeClear")) {
                wal.append(TradeWal.Kind.COMMIT, ticket.transaction(), new JsonObject()); acknowledgments.acknowledge(wal); stop.run();
            }
            if (point.equals("header")) TradeWalFaultChannel.install(wal, 40, stop, false);
            ledger.commit(ticket, who -> playerFile(root).get(who)); stop.run();
        }
    }
}
