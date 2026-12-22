package dev.abros.rivet.core;

import java.util.Arrays;

/** Manual identical-workload comparison; run with the before/after core classes first on the classpath. */
public final class OutboxProducerBenchmark {
    public static void main(String[] arguments) throws Exception {
        String database = System.getenv("RIVET_OUTBOX_BENCH_DB");
        if (database == null || !database.matches("rivet_outbox_[a-z0-9_]+"))
            throw new IllegalArgumentException("Use an isolated rivet_outbox_* benchmark database");
        int writes = Integer.parseInt(arguments[0]);
        if (writes < 4096 || writes > 100000) throw new IllegalArgumentException("Invalid workload");
        var settings = new DatabaseSettings("127.0.0.1", Integer.parseInt(System.getenv("RIVET_TEST_DB_PORT")),
                database, "rivet_test", System.getenv("RIVET_TEST_DB_PASSWORD"), "disable", "", 8);
        try (var db = new PgDatabase(settings)) {
            // Separate warmup data from measured outage. The consumer never runs.
            reset(db); run(db, 512); reset(db);
            long started = System.nanoTime();
            long[] transactions = run(db, writes);
            long elapsed = System.nanoTime() - started;
            long remaining = db.transaction(() -> {
                try (var query = db.connection().createStatement();
                     var rows = query.executeQuery("SELECT count(*) FROM community_events WHERE NOT delivered")) {
                    rows.next(); return rows.getLong(1);
                }
            });
            Arrays.sort(transactions);
            System.out.printf(java.util.Locale.ROOT,
                    "{\"writes\":%d,\"batchSize\":64,\"pendingRows\":%d,\"totalMs\":%.3f,\"transactionP50Ms\":%.3f,\"transactionP95Ms\":%.3f,\"transactionMaxMs\":%.3f}%n",
                    writes, remaining, elapsed / 1e6, percentile(transactions, .5) / 1e6,
                    percentile(transactions, .95) / 1e6, transactions[transactions.length - 1] / 1e6);
        }
    }

    private static long[] run(PgDatabase db, int writes) throws Exception {
        long[] samples = new long[(writes + 63) / 64];
        for (int offset = 0; offset < writes; offset += 64) {
            int first = offset, end = Math.min(writes, offset + 64);
            long started = System.nanoTime();
            db.transaction(() -> {
                for (int i = first; i < end; i++) ChangeOutbox.add(db, "notifications", "entity-" + i, "recipient-" + i);
                return null;
            });
            samples[offset / 64] = System.nanoTime() - started;
        }
        return samples;
    }

    private static long percentile(long[] sorted, double fraction) { return sorted[Math.min(sorted.length - 1, (int) Math.ceil(sorted.length * fraction) - 1)]; }
    private static void reset(PgDatabase db) throws Exception {
        db.transaction(() -> { try (var query = db.connection().createStatement()) { query.execute("TRUNCATE community_events RESTART IDENTITY"); } return null; });
    }
    private OutboxProducerBenchmark() {}
}
