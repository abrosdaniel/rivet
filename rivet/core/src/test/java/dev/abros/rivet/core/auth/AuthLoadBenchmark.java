package dev.abros.rivet.core.auth;

import dev.abros.rivet.core.DatabaseSettings;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.PgDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Explicit synthetic login/register/reset load; never points at a production database. */
public final class AuthLoadBenchmark {
    private static final char[] PASSWORD = "Synthetic benchmark password, not an account secret".toCharArray();

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[0].startsWith("rivet_q23_"))
            throw new IllegalArgumentException("Isolated rivet_q23_* database and NEW output file required");
        Path output = Path.of(args[1]);
        if (Files.exists(output)) throw new IllegalArgumentException("Output already exists");
        var settings = new DatabaseSettings("127.0.0.1", Integer.parseInt(System.getenv("RIVET_TEST_DB_PORT")),
                args[0], "rivet_test", System.getenv("RIVET_TEST_DB_PASSWORD"), "disable", "", 8);
        var samples = new ArrayList<Sample>();
        try (var database = new PgDatabase(settings); var auth = new AuthStore(database)) {
            for (int i = 0; i < 24; i++) auth.register("Fixture" + i, id(i), PASSWORD, 0);
            for (String operation : List.of("login", "register", "reset")) {
                for (int run = -1; run < 3; run++) {
                    int currentRun = run;
                    var work = new ArrayList<Callable<Void>>();
                    for (int i = 0; i < 24; i++) {
                        int player = i;
                        String token = operation.equals("reset") ? auth.invite("fixture", "Fixture" + i, 1) : "";
                        work.add(() -> {
                            switch (operation) {
                                case "login" -> auth.login("Fixture" + player, id(player), PASSWORD, 2);
                                case "register" -> auth.register("New" + (currentRun + 1) + "_" + player,
                                        new UUID(currentRun + 2, player + 100).toString(), PASSWORD, 2);
                                case "reset" -> auth.reset("Fixture" + player, id(player), token, PASSWORD, 2);
                                default -> throw new IllegalStateException();
                            }
                            return null;
                        });
                    }
                    var sample = measure(database, operation, run, work);
                    if (run >= 0) samples.add(sample);
                }
            }
        }
        var result = new com.google.gson.JsonObject();
        result.addProperty("schema", 1);
        result.addProperty("workload", "24 distinct synthetic accounts; six auth callers and one concurrent menu reader; eight database connections");
        result.addProperty("java", System.getProperty("java.version"));
        result.addProperty("processors", Runtime.getRuntime().availableProcessors());
        result.addProperty("maxHeapBytes", Runtime.getRuntime().maxMemory());
        result.addProperty("authStoreSha256", hash(AuthStore.class));
        result.addProperty("authSecretsSha256", hash(AuthSecrets.class));
        result.add("samples", Json.GSON.toJsonTree(samples));
        Files.writeString(output, Json.GSON.toJson(result), java.nio.file.StandardOpenOption.CREATE_NEW);
        System.out.println("RIVET_AUTH_LOAD_OK samples=" + samples.size());
    }

    private static Sample measure(PgDatabase db, String operation, int run, List<Callable<Void>> tasks) throws Exception {
        var running = new AtomicBoolean(true);
        var latencies = new java.util.concurrent.ConcurrentLinkedQueue<Long>();
        var menu = new ArrayList<Long>();
        var occupancy = new ArrayList<Integer>();
        long started = System.nanoTime();
        try (var workers = Executors.newFixedThreadPool(6); var sampler = Executors.newSingleThreadExecutor()) {
            var sampling = sampler.submit(() -> {
                while (running.get()) {
                    occupancy.add(db.activeConnections());
                    long before = System.nanoTime();
                    try {
                        db.communityTransaction(() -> {
                            try (var q = db.connection().createStatement(); var rows = q.executeQuery("SELECT count(*) FROM people")) {
                                rows.next(); rows.getLong(1);
                            }
                            return null;
                        });
                        menu.add(System.nanoTime() - before);
                        Thread.sleep(2);
                    } catch (Exception failure) { throw new RuntimeException(failure); }
                }
            });
            try {
                var measured = tasks.stream().<Callable<Void>>map(task -> () -> {
                    long before = System.nanoTime();
                    task.call();
                    latencies.add(System.nanoTime() - before);
                    return null;
                }).toList();
                for (var result : workers.invokeAll(measured)) result.get(90, TimeUnit.SECONDS);
            } finally { running.set(false); }
            sampling.get(5, TimeUnit.SECONDS);
        }
        return new Sample(operation, run, (System.nanoTime() - started) / 1_000_000.0,
                summary(new ArrayList<>(latencies)), summary(menu), occupancy.stream().mapToInt(i -> i).max().orElse(0),
                occupancy.stream().mapToInt(i -> i).average().orElse(0), occupancy.size());
    }

    private static Distribution summary(List<Long> samples) {
        samples.sort(Long::compare);
        return new Distribution(samples.size(), percentile(samples, .5), percentile(samples, .95), percentile(samples, .99));
    }
    private static double percentile(List<Long> values, double p) {
        return values.isEmpty() ? 0 : values.get(Math.min(values.size() - 1, (int)Math.ceil(values.size() * p) - 1)) / 1_000_000.0;
    }
    private static String id(int index) { return new UUID(0, index + 1).toString(); }
    private static String hash(Class<?> type) throws Exception {
        try (var bytes = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return AuthSecrets.digest(bytes.readAllBytes());
        }
    }
    private record Distribution(int count, double p50Millis, double p95Millis, double p99Millis) {}
    private record Sample(String operation, int run, double totalMillis, Distribution auth, Distribution menu,
                          int maximumActiveConnections, double averageActiveConnections, int occupancySamples) {}
}
