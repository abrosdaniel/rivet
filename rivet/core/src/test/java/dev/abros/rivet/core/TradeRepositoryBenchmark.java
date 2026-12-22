package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.trade.TradeAcknowledgments;
import dev.abros.rivet.core.trade.TradeCheckpoint;
import dev.abros.rivet.core.trade.TradeMutation;
import dev.abros.rivet.core.trade.TradePreparation;
import dev.abros.rivet.core.trade.TradeRepository;
import dev.abros.rivet.core.trade.TradeSnapshotCodec;
import dev.abros.rivet.core.trade.TradeWal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Same archive dataset as the legacy baseline. Explicit isolated benchmark, never a test gate.
 * Measures the complete repository protocol, including PREPARED/HEAD atomic replacements.
 * Native inventory/player/entity save latency is measured separately by Q05, not simulated here. */
public final class TradeRepositoryBenchmark {
    private static final String PLAYER = new UUID(0, 1).toString();
    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("archive count, repetitions, NEW output directory required");
        String dataset = args[0]; int count = TradeStorageBenchmark.archives(dataset), repetitions = Integer.parseInt(args[1]);
        if (count < 1 || count > 100_000 || repetitions < 1 || repetitions > 10) throw new IllegalArgumentException("Invalid benchmark bounds");
        Path output = Path.of(args[2]); Files.createDirectory(output); Path template = output.resolve("template");
        Files.createDirectory(template);
        initialize(template, dataset);
        var measurements = new ArrayList<JsonObject>(); UUID store = UUID.randomUUID();
        for (int run = -1; run < repetitions; run++) {
            Path directory = output.resolve("run-" + (run + 1)); copy(template, directory);
            var physical = new HashMap<String, String>(Map.of(PLAYER, ""));
            gc(); long heapBefore = heap(), started = System.nanoTime();
            var repository = TradeRepository.open(directory, store, physical);
            long opened = System.nanoTime(); gc(); long heapOpened = heap();
            long walBefore = walBytes(directory); long readAt = System.nanoTime();
            var view = repository.view("active"); var change = new TradeMutation(view, "active");
            change.edit(PLAYER, view.deals.get("active").revision,
                    List.of(new TradeBook.Item(view.deals.get("active").left.getFirst().data(), 63)), 100);
            var delta = change.seal(); long mutated = System.nanoTime();
            var prepared = repository.prepare(delta, PLAYER, null, physical::get); long preparedAt = System.nanoTime();
            long preparationBytes = Files.size(directory.resolve("PREPARED"));
            physical.put(PLAYER, prepared.receipt());
            long commitAt = System.nanoTime(); repository.commit(prepared, physical::get); long committed = System.nanoTime();
            long bytes = walBytes(directory) - walBefore + preparationBytes + Files.size(directory.resolve("PREPARED")) + Files.size(directory.resolve("HEAD"));
            if (repository.deal("active").left.getFirst().count() != 63) throw new AssertionError("Mutation not committed");
            repository.close(); gc(); long recoverAt = System.nanoTime();
            repository = TradeRepository.open(directory, store, physical); long recovered = System.nanoTime();
            if (repository.deal("active").left.getFirst().count() != 63) throw new AssertionError("Receipt recovery changed ownership");
            gc(); long heapRecovered = heap();
            long checkpointAt = System.nanoTime(); var checkpoint = repository.checkpoint(); long checkpointed = System.nanoTime();
            long checkpointBytes = treeBytes(directory.resolve("checkpoints").resolve(checkpoint.id()));
            repository.close();
            var row = new JsonObject(); row.addProperty("run", run); row.addProperty("result", "success");
            row.addProperty("openMillis", millis(opened - started)); row.addProperty("perDealReadAndMutationMillis", millis(mutated - readAt));
            row.addProperty("prepareMillis", millis(preparedAt - mutated)); row.addProperty("commitMillis", millis(committed - commitAt));
            row.addProperty("recoverMillis", millis(recovered - recoverAt)); row.addProperty("checkpointMillis", millis(checkpointed - checkpointAt));
            row.addProperty("bytesWritten", bytes); row.addProperty("checkpointBytes", checkpointBytes);
            row.addProperty("heapBefore", heapBefore); row.addProperty("heapAfterOpenGc", heapOpened); row.addProperty("heapAfterRecoveryGc", heapRecovered);
            if (run >= 0) measurements.add(row);
            delete(directory);
        }
        delete(template);
        var report = new JsonObject(); report.addProperty("schema", 1); report.addProperty("model", "per-deal-repository-v2");
        report.addProperty("dataset", dataset); report.addProperty("archives", count); report.addProperty("active", 1); report.addProperty("warmupRuns", 1); report.addProperty("measuredRuns", repetitions);
        report.addProperty("maxHeapBytes", Runtime.getRuntime().maxMemory()); report.addProperty("javaVersion", System.getProperty("java.version"));
        report.addProperty("repositoryClassSha256", hash(TradeRepository.class)); report.addProperty("ledgerClassSha256", hash(dev.abros.rivet.core.trade.TradeLedger.class));
        report.addProperty("scope", "Core IO-owner protocol; no native player/entity save or live TPS claim");
        report.addProperty("bytesScope", "WAL append bytes plus PREPARED prepare/clear and HEAD replacement bytes; filesystem allocation/metadata excluded");
        report.add("measurements", Json.GSON.toJsonTree(measurements));
        Files.writeString(output.resolve("result.json"), Json.GSON.toJson(report));
        System.out.println("RIVET_TRADE_REPOSITORY_BENCHMARK " + count + " archives; " + output.resolve("result.json"));
    }
    static void initialize(Path root, String dataset) throws Exception {
        var book = TradeStorageBenchmark.fixture(dataset);
        try (var wal = new TradeWal(root.resolve("wal"))) {
            TradeAcknowledgments.create(root, wal); TradePreparation.create(root, wal);
            TradeCheckpoint.publish(root, wal, wal.head(), TradeSnapshotCodec.entries(book, Map.of(), Map.of()));
        }
    }
    private static void copy(Path from, Path to) throws Exception {
        try (var paths = Files.walk(from)) {
            for (Path path : paths.toList()) {
                Path target = to.resolve(from.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(target); else Files.copy(path, target);
            }
        }
    }
    private static long treeBytes(Path root) throws Exception {
        long total = 0;
        try (var paths = Files.walk(root)) { for (Path path : paths.filter(Files::isRegularFile).toList()) total = Math.addExact(total, Files.size(path)); }
        return total;
    }
    private static long walBytes(Path root) throws Exception { return treeBytes(root.resolve("wal")); }
    private static void delete(Path root) throws Exception {
        try (var paths = Files.walk(root)) { for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path); }
    }
    private static String hash(Class<?> type) throws Exception {
        try (var input = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            if (input == null) throw new IllegalStateException("Missing benchmark class bytes");
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(input.readAllBytes()));
        }
    }
    private static void gc() throws InterruptedException { System.gc(); Thread.sleep(100); }
    private static long heap() { return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory(); }
    private static double millis(long nanos) { return nanos / 1_000_000.0; }
}
