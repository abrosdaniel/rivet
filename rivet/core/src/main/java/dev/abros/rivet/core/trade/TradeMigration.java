package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeJournal;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;

/** Offline legacy conversion. The caller must own Minecraft's world lock and accept no players.
 * Each public phase is resumable; no phase deletes legacy files, backups, or incomplete targets.
 * Server startup completes this conversion before admitting players to the native Trade runtime. */
public final class TradeMigration implements AutoCloseable {
    public enum Phase { BACKED_UP, CONVERTED, FENCED, ACTIVE }
    private record Proof(long bytes, String hash) {}
    private record State(String id, Phase phase, String target, Map<String, Proof> source, TradeSnapshotCodec.Signature signature) {}
    private static final List<String> FILES = List.of("book.json", "aborted-drops.json", "notice-receipts.json");
    private static final Set<Path> OWNERS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Path root;
    private final FileChannel channel;
    private final FileLock lock;
    private State state;
    private boolean closed;

    private TradeMigration(Path root, FileChannel channel, FileLock lock) { this.root = root; this.channel = channel; this.lock = lock; }
    public Phase phase() { return state.phase(); }
    public Path backup() { return root.resolve("legacy-backups").resolve(state.id()); }
    public Path target() { if (state.target().isEmpty()) throw new IllegalStateException("Trade conversion has not completed"); return root.resolve(state.target()); }

    public static TradeMigration open(Path directory, BiPredicate<String, String> receipt) throws IOException {
        TradeFiles.directory(directory); Path root = directory.toRealPath();
        if (!OWNERS.add(root)) throw new IOException("Trade migration is already owned by this process");
        FileChannel channel = null; FileLock lock = null;
        try {
            channel = FileChannel.open(root.resolve("migration.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            lock = channel.tryLock(); if (lock == null) throw new IOException("Trade migration has another writer");
            var migration = new TradeMigration(root, channel, lock);
            if (Files.exists(root.resolve("migration-v2.json"), LinkOption.NOFOLLOW_LINKS)) migration.load();
            else migration.initialize(receipt);
            migration.verifyBackup(); return migration;
        } catch (IOException | RuntimeException failure) {
            if (lock != null) try { lock.release(); } catch (IOException error) { failure.addSuppressed(error); }
            if (channel != null) try { channel.close(); } catch (IOException error) { failure.addSuppressed(error); }
            if (channel == null || !channel.isOpen()) OWNERS.remove(root);
            throw failure;
        }
    }

    private void initialize(BiPredicate<String, String> receipt) throws IOException {
        if (Files.exists(root.resolve("legacy-backups"), LinkOption.NOFOLLOW_LINKS)) TradeFiles.requireDirectory(root.resolve("legacy-backups"));
        if (Files.exists(root.resolve("CURRENT"), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Trade format pointer exists without its migration state");
        Path pending = root.resolve("pending.json");
        if (Files.isRegularFile(pending, LinkOption.NOFOLLOW_LINKS) && Files.size(pending) <= 4096) {
            var value = Json.parse(new String(TradeFiles.read(pending, 4096), StandardCharsets.UTF_8), 4096);
            if (value.has("legacyWriterBlocked")) throw new IOException("Trade format fence exists without its migration state");
        }
        // Q05's established receipt/drop reconciliation precedes the backup. Never overwrite pending with a format sentinel.
        var legacy = new TradeJournal(root); TradeSnapshotCodec.legacy(legacy.recover(receipt));
        if (Files.exists(root.resolve("pending.json"), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unresolved legacy Trade transfer");
        var source = new LinkedHashMap<String, Proof>(); long size = 0;
        for (String name : FILES) { var proof = proof(root.resolve(name)); source.put(name, proof); size = Math.addExact(size, Math.max(0, proof.bytes())); }
        long required = Math.addExact(Math.multiplyExact(size, 4), 64L * 1024 * 1024);
        if (Files.getFileStore(root).getUsableSpace() < required) throw new IOException("Insufficient disk space for a verified Trade backup and conversion");
        String id = UUID.randomUUID().toString(); Path backup = root.resolve("legacy-backups").resolve(id);
        TradeFiles.directory(backup.getParent()); Files.createDirectory(backup);
        for (String name : FILES) if (source.get(name).bytes() >= 0) {
            Path copy = backup.resolve(name); Files.copy(root.resolve(name), copy);
            try (var file = FileChannel.open(copy, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { file.force(true); }
            if (!source.get(name).equals(proof(copy))) throw new IOException("Trade source changed while backing up");
        }
        TradeFiles.forceDirectory(backup); TradeFiles.forceDirectory(backup.getParent()); TradeFiles.forceDirectory(root);
        state = new State(id, Phase.BACKED_UP, "", Map.copyOf(source), null);
        persist(state);
    }

    /** Failed/unfinished attempts stay as orphan directories. A restart builds a fresh target from the verified backup. */
    public void convert() throws IOException {
        live(); verifyBackup(); verifySource();
        if (state.phase().ordinal() >= Phase.CONVERTED.ordinal()) { verifyTarget(); return; }
        var legacy = new TradeJournal(backup()); var book = TradeSnapshotCodec.legacy(legacy.load());
        var drops = legacy.abortedDrops(); var delivered = delivered(backup().resolve("notice-receipts.json"));
        var signature = TradeSnapshotCodec.signature(TradeSnapshotCodec.entries(book, drops, delivered));
        String name = "v2-" + UUID.randomUUID(); Path target = root.resolve(name); Files.createDirectory(target); TradeFiles.forceDirectory(root);
        try (var wal = new TradeWal(target.resolve("wal"))) {
            TradeAcknowledgments.create(target, wal);
            TradePreparation.create(target, wal);
            var checkpoint = TradeCheckpoint.publish(target, wal, wal.head(), TradeSnapshotCodec.entries(book, drops, delivered));
            equal(signature, checkpoint); checkpoint.replay(entry -> {});
        }
        verifySource();
        persist(new State(state.id(), Phase.CONVERTED, name, state.source(), signature));
    }

    /** Installs the tested old-writer fence only after durable backup and verified target conversion. */
    public void fence() throws IOException {
        installFence();
        if (state.phase() == Phase.CONVERTED) persist(new State(state.id(), Phase.FENCED, state.target(), state.source(), state.signature()));
    }
    // A distinct protocol boundary: a crash here leaves the durable fence ahead of its phase record.
    void installFence() throws IOException {
        live(); if (state.phase() == Phase.BACKED_UP) throw new IOException("Trade target must be converted before fencing");
        verifyBackup(); verifySource(); verifyTarget();
        byte[] expected = sentinel(); Path pending = root.resolve("pending.json");
        if (Files.exists(pending, LinkOption.NOFOLLOW_LINKS)) {
            if (!java.security.MessageDigest.isEqual(expected, TradeFiles.read(pending, 4096))) throw new IOException("Unexpected legacy Trade pending state during migration");
        } else {
            if (state.phase().ordinal() >= Phase.FENCED.ordinal()) throw new IOException("Trade format fence is missing");
            TradeFiles.write(pending, expected);
        }
    }

    /** Acknowledged format switch; legacy files remain behind the fence and are never used as fallback. */
    public Path activate() throws IOException {
        installPointer();
        if (state.phase() != Phase.ACTIVE) persist(new State(state.id(), Phase.ACTIVE, state.target(), state.source(), state.signature()));
        return target();
    }
    // A distinct protocol boundary: CURRENT may be durable while migration state still says FENCED.
    void installPointer() throws IOException {
        live(); if (state.phase().ordinal() < Phase.FENCED.ordinal()) throw new IOException("Trade legacy writer is not fenced");
        fence();
        var pointer = new JsonObject(); pointer.addProperty("format", 2); pointer.addProperty("migration", state.id()); pointer.addProperty("target", state.target());
        byte[] expected = TradeWal.encodePayload(pointer, 4096); Path current = root.resolve("CURRENT");
        if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            if (!java.security.MessageDigest.isEqual(expected, TradeFiles.read(current, 4096))) throw new IOException("Trade format pointer disagrees with its migration state");
        } else {
            if (state.phase() == Phase.ACTIVE) throw new IOException("Active Trade format pointer is missing");
            TradeFiles.write(current, expected);
        }
    }

    private byte[] sentinel() throws IOException {
        var value = new JsonObject(); value.addProperty("format", 2); value.addProperty("migration", state.id());
        value.addProperty("target", state.target()); value.addProperty("legacyWriterBlocked", true);
        return TradeWal.encodePayload(value, 4096);
    }
    private void verifyBackup() throws IOException {
        TradeFiles.requireDirectory(root.resolve("legacy-backups")); TradeFiles.requireDirectory(backup());
        for (String name : FILES) if (!state.source().get(name).equals(proof(backup().resolve(name)))) throw new IOException("Trade migration backup failed verification: " + name);
    }
    private void verifySource() throws IOException { for (String name : FILES) if (!state.source().get(name).equals(proof(root.resolve(name)))) throw new IOException("Legacy Trade source changed during migration"); }
    private void verifyTarget() throws IOException {
        TradeFiles.requireDirectory(target()); TradeFiles.requireDirectory(target().resolve("wal"));
        var checkpoint = TradeCheckpoint.open(target());
        try (var wal = new TradeWal(target().resolve("wal"), 32L * 1024 * 1024, checkpoint.descriptor().anchor())) {
            var acknowledgment = TradeAcknowledgments.open(target(), wal);
            TradePreparation.open(target(), wal);
            // Conversion target must still be pristine. Once runtime writes, normal recovery takes ownership.
            if (state.phase() != Phase.ACTIVE && (wal.head().sequence() != 0 || acknowledgment.head().sequence() != 0)) throw new IOException("Unactivated Trade conversion target was modified");
            if (checkpoint.descriptor().anchor().sequence() == 0) equal(state.signature(), checkpoint);
        }
    }
    private static void equal(TradeSnapshotCodec.Signature expected, TradeCheckpoint actual) throws IOException {
        var observed = actual.descriptor();
        if (expected == null || expected.records() != observed.records() || expected.bytes() != observed.bytes() || !expected.digest().equals(observed.digest()))
            throw new IOException("Trade conversion did not preserve the legacy snapshot");
    }
    private void persist(State next) throws IOException {
        TradeFiles.write(root.resolve("migration-v2.json"), TradeWal.encodePayload(Json.GSON.toJsonTree(next).getAsJsonObject(), 16384)); state = next;
    }
    private void load() throws IOException {
        try {
            var value = Json.parse(new String(TradeFiles.read(root.resolve("migration-v2.json"), 16384), StandardCharsets.UTF_8), 16384);
            Json.keys(value, "id", "phase", "target", "source", "signature");
            var source = new LinkedHashMap<String, Proof>();
            for (var entry : value.getAsJsonObject("source").entrySet()) {
                var proof = entry.getValue().getAsJsonObject(); Json.keys(proof, "bytes", "hash");
                source.put(entry.getKey(), new Proof(proof.get("bytes").getAsBigDecimal().longValueExact(), Json.str(proof, "hash")));
            }
            TradeSnapshotCodec.Signature signature = null;
            if (value.has("signature") && !value.get("signature").isJsonNull()) {
                var proof = value.getAsJsonObject("signature"); Json.keys(proof, "records", "bytes", "digest");
                signature = new TradeSnapshotCodec.Signature(proof.get("records").getAsBigDecimal().longValueExact(), proof.get("bytes").getAsBigDecimal().longValueExact(), Json.str(proof, "digest"));
                if (signature.records() < 1 || signature.bytes() < 1 || !signature.digest().matches("[0-9a-f]{64}")) throw new IOException("Invalid Trade conversion signature");
            }
            state = new State(Json.str(value, "id"), Phase.valueOf(Json.str(value, "phase")), Json.str(value, "target"), Map.copyOf(source), signature);
            if (state == null || !UUID.fromString(state.id()).toString().equals(state.id()) || state.phase() == null || state.source() == null
                    || !state.source().keySet().equals(Set.copyOf(FILES)) || state.target() == null) throw new IOException("Invalid Trade migration state");
            if (state.phase() == Phase.BACKED_UP) { if (!state.target().isEmpty() || state.signature() != null) throw new IOException("Invalid unfinished Trade migration"); }
            else if (!state.target().matches("v2-[0-9a-f-]{36}") || !UUID.fromString(state.target().substring(3)).toString().equals(state.target().substring(3)) || state.signature() == null)
                throw new IOException("Invalid Trade conversion target");
            for (var proof : state.source().values()) if (proof == null || proof.bytes() < -1 || proof.hash() == null
                    || (proof.bytes() < 0 ? !proof.hash().isEmpty() : !proof.hash().matches("[0-9a-f]{64}"))) throw new IOException("Invalid Trade backup manifest");
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade migration metadata", invalid); }
    }
    private static Proof proof(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return new Proof(-1, "");
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid legacy Trade file");
        var digest = TradeFiles.digest(); long size = 0;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[64 * 1024]; int count;
            while ((count = input.read(buffer)) != -1) { if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Trade migration interrupted"); digest.update(buffer, 0, count); size += count; }
        }
        return new Proof(size, HexFormat.of().formatHex(digest.digest()));
    }
    private static Map<String, Long> delivered(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return Map.of();
        var value = Json.parse(new String(TradeFiles.read(path, 64 * 1024 * 1024), StandardCharsets.UTF_8), 64 * 1024 * 1024);
        var result = new HashMap<String, Long>();
        try { for (var entry : value.entrySet()) { long sequence = entry.getValue().getAsBigDecimal().longValueExact(); if (sequence < 0) throw new IllegalArgumentException(); result.put(entry.getKey(), sequence); } }
        catch (RuntimeException invalid) { throw new IOException("Invalid Trade delivery receipt", invalid); }
        return Map.copyOf(result);
    }
    private void live() throws IOException { if (closed) throw new IOException("Trade migration is closed"); TradeFiles.requireDirectory(root); }
    @Override public void close() throws IOException {
        if (closed) return; closed = true;
        try { lock.release(); } finally { try { channel.close(); } finally { if (!channel.isOpen()) OWNERS.remove(root); } }
    }
}
