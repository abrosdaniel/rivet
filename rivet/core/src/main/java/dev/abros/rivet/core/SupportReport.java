package dev.abros.rivet.core;

import com.google.gson.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Local, explicitly requested diagnostics. Unknown fields and all free-form text are excluded. */
public final class SupportReport {
    private static final int MAX_BYTES = 64 * 1024, KEEP = 10;
    private static final Object FILES = new Object();
    private static final Set<String> ADAPTERS = Set.of("create-access-denied", "numismatics", "envelope", "indexor", "spark",
            "luckperms", "plasmovoice", "voicechat", "waystones");
    private static final Set<String> METRICS = Set.of("database.transaction", "database.acquire", "database.lock",
            "auth.kdf.queue", "auth.kdf.work", "queue.read.wait", "queue.read.work", "queue.write.wait", "queue.write.work",
            "queue.control.wait", "queue.control.work", "changes.queue", "changes.read", "changes.applyQueue",
            "map.positions.prepare", "map.positions.fill", "map.positions.policies", "map.positions.groups",
            "trade.drop.persist", "trade.drop.block", "trade.player.persist", "trade.journal.commit", "trade.maintenance");
    private final JsonObject document;

    private SupportReport(JsonObject document) { this.document = document; }

    public static SupportReport capture(String version, JsonObject source) {
        var out = new JsonObject();
        out.addProperty("schema", 1);
        out.addProperty("rivetVersion", version != null && version.matches("[0-9]{1,5}\\.[0-9]{1,5}\\.[0-9]{1,5}") ? version : "unknown");
        out.addProperty("createdAt", System.currentTimeMillis());
        choice(source, out, "system", Set.of("linux", "windows", "macos", "other"));
        choice(source, out, "architecture", Set.of("x64", "arm64", "other"));
        numbers(source, out, "javaFeature", "heapUsedBytes", "heapMaxBytes", "databaseLatencyMs");
        bool(source, out, "databaseHealthy");
        bool(source, out, "databaseDetailsUnavailable");
        out.add("databasePool", numericObject(source, "databasePool", "active", "idle", "total", "waiting", "capacity"));
        var queues = new JsonObject();
        for (String lane : List.of("WRITE", "READ", "CONTROL")) {
            JsonObject row = object(object(source, "queues"), lane), safe = new JsonObject();
            numbers(row, safe, "active", "queued", "capacity", "completed", "rejected", "oldestAgeMillis");
            bool(row, safe, "stopping");
            if (!safe.isEmpty()) queues.add(lane, safe);
        }
        out.add("queues", queues);
        var outbox = numericObject(source, "outbox", "pending", "oldestAgeMillis");
        outbox.add("delivery", numericObject(object(source, "outbox"), "delivery",
                "attempts", "failed", "acknowledgedBatches", "coalesced", "resyncSignals", "firstFailureAt", "lastFailureAt"));
        out.add("outbox", outbox);
        out.add("passwordWork", numericObject(source, "passwordWork", "capacity", "active", "waiting", "rejected"));
        var tradeSource = object(source, "trade");
        var trade = numericObject(source, "trade", "sequence", "openViews", "pendingDrops",
                "diskCheckedAt", "journalBytes", "checkpointBytes", "usableBytes");
        choice(tradeSource, trade, "state", Set.of("READY", "BUSY", "STOPPING", "FAILED", "RECOVERING", "UNAVAILABLE"));
        bool(tradeSource, trade, "lowSpace");
        var tradeQueue = numericObject(tradeSource, "queue", "active", "queued", "capacity", "completed", "rejected");
        bool(object(tradeSource, "queue"), tradeQueue, "stopping");
        trade.add("queue", tradeQueue); out.add("trade", trade);
        var modules = new JsonObject();
        for (String id : List.of("builder", "auth", "map", "chat", "skin", "trade", "groups", "reports", "server"))
            bool(object(source, "modules"), modules, id);
        out.add("modules", modules);
        var adapters = new JsonArray();
        for (JsonElement entry : array(source, "adapters")) {
            if (!entry.isJsonObject()) continue;
            var row = entry.getAsJsonObject();
            String id = text(row, "id");
            if (!ADAPTERS.contains(id)) continue;
            var safe = new JsonObject(); safe.addProperty("id", id);
            bool(row, safe, "detected"); bool(row, safe, "available");
            choice(row, safe, "runtimeState", Set.of("DISABLED", "ABSENT", "SUSPENDED", "INCOMPATIBLE", "STARTING", "FAILED", "READY", "UNAVAILABLE"));
            choice(row, safe, "apiState", Set.of("NOT_CHECKED", "SUPPORTED", "UNSUPPORTED"));
            numbers(row, safe, "failures", "totalFailures", "lastCheckAt", "lastSuccessAt");
            adapters.add(safe); if (adapters.size() == ADAPTERS.size()) break;
        }
        out.add("adapters", adapters);
        var metrics = new JsonObject();
        for (String id : new TreeSet<>(METRICS)) {
            var safe = numericObject(object(source, "timings"), id, "count", "totalNanos", "maxNanos", "failures");
            if (!safe.isEmpty()) metrics.add(id, safe);
        }
        out.add("timings", metrics);
        // No exception type/message, command text, correlation ID or caller-supplied operation label.
        var errors = new JsonArray();
        for (JsonElement entry : array(source, "recentErrors")) {
            if (!entry.isJsonObject()) continue;
            var row = entry.getAsJsonObject(); String operation = text(row, "operation");
            var safe = new JsonObject(); safe.addProperty("operation", MenuCommands.known(operation) ? operation : "other");
            numbers(row, safe, "count", "firstAt", "lastAt"); errors.add(safe);
            if (errors.size() == 10) break;
        }
        out.add("recentErrors", errors);
        return new SupportReport(out);
    }

    public JsonObject json() { return document.deepCopy(); }

    /** No caller-controlled output path; rejects symlinked Rivet output directories. */
    public Path write(Path gameDirectory) throws IOException {
        synchronized (FILES) { return writeLocked(gameDirectory); }
    }

    private Path writeLocked(Path gameDirectory) throws IOException {
        byte[] bytes = (Json.GSON.toJson(document) + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("Diagnostic report exceeds its size limit");
        Path directory = child(child(gameDirectory, "rivet"), "diagnostics");
        Path temporary = Files.getFileStore(directory).supportsFileAttributeView("posix")
                ? Files.createTempFile(directory, ".report-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(directory, ".report-", ".tmp");
        Path target = directory.resolve("report-" + UUID.randomUUID() + ".json");
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            trim(directory, target);
            return target;
        } finally { Files.deleteIfExists(temporary); }
    }

    private static Path child(Path parent, String name) throws IOException {
        Path child = parent.resolve(name);
        try { Files.createDirectory(child); } catch (FileAlreadyExistsException exists) { /* validate below */ }
        if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Diagnostic directory is not a regular directory");
        return child;
    }
    private static void trim(Path directory, Path keep) throws IOException {
        try (var stream = Files.list(directory)) {
            var prior = stream.filter(path -> !path.equals(keep) && path.getFileName().toString().matches("report-[0-9a-f-]{36}\\.json")
                    && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .sorted(Comparator.comparingLong(SupportReport::modified).reversed()).toList();
            for (int n = KEEP - 1; n < prior.size(); n++) Files.deleteIfExists(prior.get(n));
        }
    }
    private static long modified(Path path) {
        try { return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis(); }
        catch (IOException ignored) { return Long.MIN_VALUE; }
    }
    private static JsonObject numericObject(JsonObject source, String name, String... fields) {
        var result = new JsonObject(); numbers(object(source, name), result, fields); return result;
    }
    private static void numbers(JsonObject from, JsonObject to, String... fields) {
        for (String field : fields) {
            JsonElement value = from.get(field);
            if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) continue;
            try { long number = value.getAsBigDecimal().longValueExact(); if (number >= 0) to.addProperty(field, number); }
            catch (ArithmeticException | NumberFormatException invalid) { /* not a diagnostic counter */ }
        }
    }
    private static void bool(JsonObject from, JsonObject to, String field) {
        JsonElement value = from.get(field);
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) to.add(field, value.deepCopy());
    }
    private static void choice(JsonObject from, JsonObject to, String field, Set<String> values) {
        String value = text(from, field); if (values.contains(value)) to.addProperty(field, value);
    }
    private static String text(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : "";
    }
    private static JsonObject object(JsonObject source, String field) {
        JsonElement value = source.get(field); return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
    }
    private static JsonArray array(JsonObject source, String field) {
        JsonElement value = source.get(field); return value != null && value.isJsonArray() ? value.getAsJsonArray() : new JsonArray();
    }
}
