package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/** Explicit isolated baseline, not a unit-test pass or a production command. */
public final class TradeStorageBenchmark {
    private static final String PLAYER = new UUID(0, 1).toString(), OTHER = new UUID(0, 2).toString();

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("archive count, repetitions, NEW output directory required");
        String dataset = args[0]; int count = archives(dataset), repetitions = Integer.parseInt(args[1]);
        if (count < 1 || count > 100_000 || repetitions < 1 || repetitions > 10) throw new IllegalArgumentException("Invalid benchmark bounds");
        Path output = Path.of(args[2]);
        Files.createDirectory(output);
        var book = fixture(dataset);
        var measurements = new ArrayList<JsonObject>();
        for (int run = -1; run < repetitions; run++) {
            System.gc();
            Thread.sleep(100);
            long heapBefore = heap(), started = System.nanoTime();
            var next = Json.GSON.fromJson(Json.GSON.toJson(book), TradeBook.class);
            long copied = System.nanoTime();
            var active = next.deals.get("active");
            next.edit(active.id, PLAYER, active.revision, List.of(new TradeBook.Item(active.left.getFirst().data(), 63)), 100);
            var snapshot = Json.GSON.toJsonTree(next).getAsJsonObject();
            long serialized = System.nanoTime();
            long heapAfter = heap();
            Path files = output.resolve("run-" + (run + 1));
            var journal = new TradeJournal(files);
            long prepared = serialized, committed = serialized, pendingBytes = 0, bookBytes = 0, recovered = serialized;
            String result = "success";
            try {
                journal.prepare(snapshot, PLAYER, "fixture-receipt");
                prepared = System.nanoTime();
                pendingBytes = Files.size(files.resolve("pending.json"));
                journal.commit();
                committed = System.nanoTime();
                bookBytes = Files.size(files.resolve("book.json"));
                var restored = journal.recover((player, receipt) -> { throw new AssertionError("Committed state must not replay a receipt"); });
                recovered = System.nanoTime();
                if (restored.getAsJsonObject("deals").size() != count + 1) throw new AssertionError("Archive changed during benchmark");
            } catch (IOException failure) {
                if (!failure.getMessage().equals("Trade journal capacity reached")) throw failure;
                result = "capacity-64MiB";
                prepared = System.nanoTime(); committed = prepared; recovered = prepared;
            }
            var row = new JsonObject();
            row.addProperty("run", run); row.addProperty("result", result);
            row.addProperty("copyMillis", millis(copied - started));
            row.addProperty("mutationAndSerializationMillis", millis(serialized - copied));
            row.addProperty("gameThreadWorkMillis", millis(serialized - started));
            row.addProperty("prepareMillis", millis(prepared - serialized));
            row.addProperty("commitMillis", millis(committed - prepared));
            row.addProperty("recoverMillis", millis(recovered - committed));
            row.addProperty("bytesWritten", pendingBytes + bookBytes);
            row.addProperty("bookBytes", bookBytes);
            row.addProperty("heapBefore", heapBefore); row.addProperty("heapAfterSerialization", heapAfter);
            var size = new CountingWriter(); Json.GSON.toJson(snapshot, size);
            row.addProperty("snapshotBytes", size.count); // This fixture contains ASCII strings only.
            if (run >= 0) measurements.add(row);
            // Keep only aggregate evidence, not huge disposable fixture snapshots from each repetition.
            try (var paths = Files.walk(files)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
            next = null;
            snapshot = null;
        }
        var report = new JsonObject();
        report.addProperty("schema", 1); report.addProperty("model", "legacy-full-book");
        report.addProperty("dataset", dataset); report.addProperty("archives", count); report.addProperty("active", 1);
        report.addProperty("warmupRuns", 1); report.addProperty("measuredRuns", repetitions);
        report.addProperty("maxHeapBytes", Runtime.getRuntime().maxMemory());
        report.addProperty("javaVersion", System.getProperty("java.version"));
        report.addProperty("journalClassSha256", classHash(TradeJournal.class));
        report.addProperty("bookClassSha256", classHash(TradeBook.class));
        report.add("measurements", Json.GSON.toJsonTree(measurements));
        Files.writeString(output.resolve("result.json"), Json.GSON.toJson(report));
        System.out.println("RIVET_TRADE_STORAGE_BENCHMARK " + count + " archives; " + output.resolve("result.json"));
    }

    static int archives(String dataset) {
        if (!dataset.startsWith("components:")) return Integer.parseInt(dataset);
        int mib = Integer.parseInt(dataset.substring("components:".length()));
        if (mib != 1 && mib != 10 && mib != 100) throw new IllegalArgumentException("Component dataset must be 1/10/100 MiB");
        return 10;
    }
    static TradeBook fixture(String dataset) {
        int count = archives(dataset);
        return dataset.startsWith("components:") ? fixture(count, Integer.parseInt(dataset.substring(11)) * 1048576 / (4 * count)) : fixture(count);
    }
    static TradeBook fixture(int archives) { return fixture(archives, 0); }
    private static TradeBook fixture(int archives, int componentBytes) {
        var book = new TradeBook();
        for (int i = 0; i < archives; i++) {
            var deal = new TradeBook.Deal();
            deal.id = new UUID(1, i + 1).toString(); deal.a = PLAYER; deal.b = OTHER;
            deal.nameA = "FixtureA"; deal.nameB = "FixtureB"; deal.status = "completed";
            deal.createdAt = 1_700_000_000_000L + i; deal.expires = deal.createdAt + 86400000;
            String data = Base64.getEncoder().encodeToString(("fixture:" + deal.id + ":" + "x".repeat(componentBytes == 0 ? 48 : componentBytes * 3 / 4)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            deal.publishedLeft = List.of(new TradeBook.Item(data, 64));
            deal.publishedRight = List.of(new TradeBook.Item(data + "right", 64));
            book.deals.put(deal.id, deal);
            book.record(deal, PLAYER, "completed", "", deal.createdAt + 1);
        }
        var active = new TradeBook.Deal(); active.id = "active"; active.a = PLAYER; active.b = OTHER;
        active.nameA = "FixtureA"; active.nameB = "FixtureB"; active.createdAt = 1_800_000_000_000L;
        active.expires = active.createdAt + 86400000; active.left.add(new TradeBook.Item(componentBytes == 0 ? "fixture-active-item" : "A".repeat(65536), 64));
        book.deals.put(active.id, active);
        return book;
    }
    private static String classHash(Class<?> type) throws Exception {
        try (var input = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            if (input == null) throw new IllegalStateException("Missing benchmark class bytes");
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(input.readAllBytes()));
        }
    }
    private static final class CountingWriter extends java.io.Writer {
        long count;
        @Override public void write(char[] data, int offset, int length) { count += length; }
        @Override public void flush() {}
        @Override public void close() {}
    }
    private static long heap() { return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory(); }
    private static double millis(long nanos) { return nanos / 1_000_000.0; }
}
