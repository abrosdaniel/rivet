package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.trade.TradeMutation;
import dev.abros.rivet.core.trade.TradeRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Explicit single-owner sustained fsync benchmark; not a native TPS or concurrency simulation. */
public final class TradeRepositoryLoadBenchmark {
    private static final String PLAYER = new UUID(0, 1).toString();
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("dataset and NEW output directory required");
        String dataset = args[0]; int archives = TradeStorageBenchmark.archives(dataset);
        if (archives < 1 || archives > 100000) throw new IllegalArgumentException("Invalid dataset");
        Path output = Path.of(args[1]); Files.createDirectory(output); Path data = output.resolve("data"); Files.createDirectory(data);
        TradeRepositoryBenchmark.initialize(data, dataset);
        var physical = new HashMap<>(Map.of(PLAYER, "")); var rows = new ArrayList<JsonObject>(); UUID store = UUID.randomUUID();
        try (var repository = TradeRepository.open(data, store, physical)) {
            for (int index = -20; index < 200; index++) {
                long started = System.nanoTime(); var view = repository.view("active"); var mutation = new TradeMutation(view, "active");
                int count = view.deals.get("active").left.getFirst().count() == 64 ? 63 : 64;
                mutation.edit(PLAYER, mutation.deal().revision, List.of(new TradeBook.Item(mutation.deal().left.getFirst().data(), count)), 100);
                var delta = mutation.seal(); long changed = System.nanoTime();
                var pending = repository.prepare(delta, PLAYER, null, physical::get); long prepared = System.nanoTime();
                physical.put(PLAYER, pending.receipt()); repository.commit(pending, physical::get); long committed = System.nanoTime();
                var row = new JsonObject(); row.addProperty("editMillis", ms(changed - started)); row.addProperty("prepareMillis", ms(prepared - changed));
                row.addProperty("commitMillis", ms(committed - prepared)); row.addProperty("totalMillis", ms(committed - started));
                if (index >= 0) rows.add(row);
            }
        }
        long recovery = System.nanoTime();
        try (var repository = TradeRepository.open(data, store, physical)) {
            if (repository.deal("active").left.getFirst().count() != 64) throw new AssertionError("Repeated transfers changed the final count");
        }
        long recovered = System.nanoTime();
        var report = new JsonObject(); report.addProperty("schema", 1); report.addProperty("dataset", dataset);
        report.addProperty("warmup", 20); report.addProperty("samples", rows.size()); report.addProperty("java", System.getProperty("java.version"));
        report.addProperty("maxHeapBytes", Runtime.getRuntime().maxMemory()); report.addProperty("recoveryMillis", ms(recovered - recovery));
        report.addProperty("scope", "Single core IO owner; includes fsync/anchors, excludes native player/entity saves, game tick scheduling and competing players");
        var summary = new JsonObject();
        for (String field : List.of("editMillis", "prepareMillis", "commitMillis", "totalMillis")) {
            double[] values = rows.stream().mapToDouble(row -> row.get(field).getAsDouble()).sorted().toArray(); var distribution = new JsonObject();
            distribution.addProperty("p50", values[(int) Math.ceil(values.length * .50) - 1]);
            distribution.addProperty("p95", values[(int) Math.ceil(values.length * .95) - 1]);
            distribution.addProperty("p99", values[(int) Math.ceil(values.length * .99) - 1]);
            distribution.addProperty("max", values[values.length - 1]); summary.add(field, distribution);
        }
        report.add("summary", summary); report.add("measurements", Json.GSON.toJsonTree(rows));
        Files.writeString(output.resolve("result.json"), Json.GSON.toJson(report));
        // Preserve the complete logical data for one independent open check, then remove disposable bytes.
        try (var paths = Files.walk(data)) { for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path); }
        System.out.println("RIVET_TRADE_LOAD_BENCHMARK_OK " + dataset);
    }
    private static double ms(long nanos) { return nanos / 1_000_000.0; }
    private TradeRepositoryLoadBenchmark() {}
}
