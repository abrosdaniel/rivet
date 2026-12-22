package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiConsumer;

/** Immutable streamed checkpoint. Publishing CURRENT never deletes an earlier checkpoint or WAL.
 * Consumers stage recovered state until replay returns successfully; no partial state owns items. */
public final class TradeCheckpoint {
    @FunctionalInterface public interface EntrySource { void forEach(Consumer<Entry> sink) throws IOException; }
    public enum Table { DEAL, SNAPSHOT, HISTORY, CURSOR, BLOCKED, INBOX, NOTICE, DROP, META, RECEIPT, PLAYER_RECEIPT }
    public record Entry(Table table, String key, JsonObject value) {
        public Entry {
            if (table == null || key == null || key.isBlank() || key.length() > 160 || key.chars().anyMatch(Character::isISOControl) || value == null)
                throw new IllegalArgumentException("Invalid Trade checkpoint entry");
        }
    }
    public record Descriptor(String id, TradeWal.Head anchor, long records, long bytes, String digest) {}
    public record Location(String generation, long offset, int length, String digest) {}
    private final Path directory;
    private final Descriptor descriptor;

    private TradeCheckpoint(Path directory, Descriptor descriptor) { this.directory = directory; this.descriptor = descriptor; }
    public Descriptor descriptor() { return descriptor; }

    /** Called by the journal owner with a consistent immutable snapshot at anchor. */
    public static TradeCheckpoint publish(Path root, TradeWal wal, TradeWal.Head anchor, Iterable<Entry> entries) throws IOException {
        var prepared = prepare(root, wal, anchor, entries); prepared.activate(root, wal); return prepared;
    }
    public static TradeCheckpoint publishFrom(Path root, TradeWal wal, TradeWal.Head anchor, EntrySource source) throws IOException {
        var prepared = prepareFrom(root, wal, anchor, source); prepared.activate(root, wal); return prepared;
    }

    /** Preparing an immutable generation does not alter CURRENT or delete any recovery input. */
    public static TradeCheckpoint prepare(Path root, TradeWal wal, TradeWal.Head anchor, Iterable<Entry> entries) throws IOException {
        return prepareFrom(root, wal, anchor, sink -> { for (var entry : entries) sink.accept(entry); });
    }

    /** Push source allows a previous checkpoint to be copied sequentially without a record-sized
     * list or one file open per archived item. Source and output are owned by the same IO worker. */
    public static TradeCheckpoint prepareFrom(Path root, TradeWal wal, TradeWal.Head anchor, EntrySource source) throws IOException {
        TradeFiles.requireDirectory(root);
        wal.durableHead();
        wal.requirePrefix(anchor);
        wal.requireCheckpointBoundary(anchor);
        Path checkpoints = root.resolve("checkpoints"); TradeFiles.directory(checkpoints);
        String id = UUID.randomUUID().toString(); Path temporary = checkpoints.resolve(id + ".preparing");
        Files.createDirectory(temporary);
        // Incomplete/orphan directories are deliberately retained. A later verified compactor may
        // remove them, but publication failure never guesses whether the previous CURRENT survived.
        Path data = temporary.resolve("state.bin"); var digest = TradeFiles.digest();
        long[] progress = {0, 0}; var keys = new HashSet<String>();
        try (var channel = FileChannel.open(data, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            var output = new DataOutputStream(new java.io.BufferedOutputStream(new DigestOutputStream(Channels.newOutputStream(channel), digest), 64 * 1024));
            source.forEach(entry -> {
                try {
                    interrupted();
                    if (!keys.add(entry.table() + ":" + entry.key())) throw new IOException("Duplicate Trade checkpoint entry");
                    byte[] encoded = encode(entry);
                    output.writeInt(encoded.length); output.write(TradeFiles.digest().digest(encoded)); output.write(encoded);
                    progress[0] = Math.addExact(progress[0], 1); progress[1] = Math.addExact(progress[1], 36L + encoded.length);
                } catch (IOException error) { throw new UncheckedIOException(error); }
            });
            output.flush(); channel.force(true);
        } catch (UncheckedIOException error) { throw error.getCause(); }
        var descriptor = new Descriptor(id, anchor, progress[0], progress[1], HexFormat.of().formatHex(digest.digest()));
        byte[] manifest = manifest(descriptor);
        TradeFiles.write(temporary.resolve("manifest.json"), manifest); TradeFiles.forceDirectory(temporary);
        Path committed = checkpoints.resolve(id);
        Files.move(temporary, committed, StandardCopyOption.ATOMIC_MOVE); TradeFiles.forceDirectory(checkpoints);
        return new TradeCheckpoint(committed, descriptor);
    }

    /** The writer revalidates the prepared generation before the single atomic publication point. */
    public void activate(Path root, TradeWal wal) throws IOException {
        TradeFiles.requireDirectory(root); TradeFiles.requireDirectory(root.resolve("checkpoints")); TradeFiles.requireDirectory(directory);
        if (!Files.isSameFile(root.resolve("checkpoints").resolve(descriptor.id()), directory)) throw new IOException("Checkpoint belongs to another Trade store");
        wal.durableHead(); requireJournal(wal); validateData();
        if (Files.exists(root.resolve("CURRENT"), LinkOption.NOFOLLOW_LINKS)
                && open(root).descriptor().anchor().sequence() > descriptor.anchor().sequence())
            throw new IOException("Trade checkpoint cannot move backwards");
        byte[] expected = manifest(descriptor);
        if (!java.security.MessageDigest.isEqual(expected, TradeFiles.read(directory.resolve("manifest.json"), 8192)))
            throw new IOException("Prepared Trade checkpoint manifest changed");
        var current = new JsonObject(); current.addProperty("format", 2); current.addProperty("id", descriptor.id());
        current.addProperty("manifest", TradeFiles.hash(expected));
        TradeFiles.write(root.resolve("CURRENT"), TradeWal.encodePayload(current, 4096));
    }

    /** Missing/corrupt CURRENT is an error, never an invitation to choose an older checkpoint. */
    public static TradeCheckpoint open(Path root) throws IOException {
        try {
            TradeFiles.requireDirectory(root); TradeFiles.requireDirectory(root.resolve("checkpoints"));
            var current = Json.parse(new String(TradeFiles.read(root.resolve("CURRENT"), 4096), StandardCharsets.UTF_8), 4096);
            Json.keys(current, "format", "id", "manifest");
            if (number(current, "format") != 2) throw new IOException("Unsupported Trade checkpoint pointer");
            String id = Json.str(current, "id");
            if (!UUID.fromString(id).toString().equals(id)) throw new IOException("Invalid Trade checkpoint identity");
            Path directory = root.resolve("checkpoints").resolve(id);
            TradeFiles.requireDirectory(directory);
            byte[] bytes = TradeFiles.read(directory.resolve("manifest.json"), 8192);
            if (!TradeFiles.hash(bytes).equals(Json.str(current, "manifest"))) throw new IOException("Trade checkpoint manifest checksum mismatch");
            var manifest = Json.parse(new String(bytes, StandardCharsets.UTF_8), 8192);
            Json.keys(manifest, "format", "id", "sequence", "hash", "records", "bytes", "digest");
            if (number(manifest, "format") != 2 || !id.equals(Json.str(manifest, "id"))) throw new IOException("Invalid Trade checkpoint manifest");
            var anchor = TradeFiles.head(number(manifest, "sequence"), Json.str(manifest, "hash"));
            long records = number(manifest, "records"), length = number(manifest, "bytes");
            String digest = Json.str(manifest, "digest");
            if (records < 0 || length < 0 || records > length / 38 || !digest.matches("[0-9a-f]{64}")) throw new IOException("Invalid Trade checkpoint bounds");
            var result = new TradeCheckpoint(directory, new Descriptor(id, anchor, records, length, digest));
            result.validateData(); return result;
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade checkpoint metadata", invalid); }
    }

    public void requireJournal(TradeWal wal) throws IOException { wal.requirePrefix(descriptor.anchor()); }

    public void replay(Consumer<Entry> consumer) throws IOException {
        replayIndexed((entry, location) -> consumer.accept(entry));
    }

    /** Location is a rebuildable index address, never an independent proof of item ownership. */
    public void replayIndexed(BiConsumer<Entry, Location> consumer) throws IOException {
        validateData();
        var seen = new HashSet<String>(); long count = 0, bytes = 0;
        try (var input = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(directory.resolve("state.bin"), LinkOption.NOFOLLOW_LINKS), 64 * 1024))) {
            while (bytes < descriptor.bytes()) {
                interrupted();
                int length = input.readInt();
                if (length < 2 || length > TradeWal.MAX_PAYLOAD || length > descriptor.bytes() - bytes - 36) throw new IOException("Invalid Trade checkpoint record length");
                byte[] hash = input.readNBytes(32);
                byte[] encoded = input.readNBytes(length);
                if (encoded.length != length) throw new IOException("Incomplete Trade checkpoint record");
                if (!java.security.MessageDigest.isEqual(hash, TradeFiles.digest().digest(encoded))) throw new IOException("Trade checkpoint record checksum mismatch");
                var entry = decode(encoded);
                if (!seen.add(entry.table() + ":" + entry.key())) throw new IOException("Duplicate Trade checkpoint entry");
                consumer.accept(entry, new Location(descriptor.id(), bytes, length, HexFormat.of().formatHex(hash))); count++; bytes += 36L + length;
            }
            if (input.read() != -1 || count != descriptor.records()) throw new IOException("Trade checkpoint record count mismatch");
        }
    }

    /** Bounded lazy body read, intended for an IO worker. This never scans the archive. */
    public Entry read(Location location) throws IOException {
        TradeFiles.requireDirectory(directory.getParent()); TradeFiles.requireDirectory(directory);
        if (location == null || !descriptor.id().equals(location.generation()) || location.offset() < 0
                || location.length() < 2 || location.length() > TradeWal.MAX_PAYLOAD
                || location.offset() > descriptor.bytes() - 36L - location.length()
                || location.digest() == null || !location.digest().matches("[0-9a-f]{64}")) throw new IOException("Invalid Trade checkpoint location");
        try (var channel = FileChannel.open(directory.resolve("state.bin"), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.position(location.offset()); var header = ByteBuffer.allocate(36); read(channel, header); header.flip();
            int length = header.getInt(); byte[] hash = new byte[32]; header.get(hash);
            if (length != location.length() || !java.security.MessageDigest.isEqual(hash, HexFormat.of().parseHex(location.digest())))
                throw new IOException("Trade checkpoint index differs from its record");
            var encoded = ByteBuffer.allocate(length); read(channel, encoded);
            if (!java.security.MessageDigest.isEqual(hash, TradeFiles.digest().digest(encoded.array()))) throw new IOException("Trade checkpoint record checksum mismatch");
            return decode(encoded.array());
        }
    }
    private static void read(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) { interrupted(); if (channel.read(buffer) < 0) throw new IOException("Incomplete Trade checkpoint record"); }
    }
    private static void interrupted() throws java.io.InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Trade checkpoint operation interrupted");
    }

    private void validateData() throws IOException {
        TradeFiles.requireDirectory(directory.getParent()); TradeFiles.requireDirectory(directory);
        Path data = directory.resolve("state.bin");
        if (!Files.isRegularFile(data, LinkOption.NOFOLLOW_LINKS) || Files.size(data) != descriptor.bytes()) throw new IOException("Trade checkpoint state size mismatch");
        var digest = TradeFiles.digest();
        try (var input = new DigestInputStream(Files.newInputStream(data, LinkOption.NOFOLLOW_LINKS), digest)) {
            byte[] buffer = new byte[64 * 1024]; while (input.read(buffer) != -1) { interrupted(); }
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(descriptor.digest())) throw new IOException("Trade checkpoint state checksum mismatch");
    }

    static byte[] encode(Entry entry) throws IOException {
        var value = new JsonObject(); value.addProperty("table", entry.table().name()); value.addProperty("key", entry.key()); value.add("value", entry.value());
        return TradeWal.encodePayload(value, TradeWal.MAX_PAYLOAD);
    }
    private static Entry decode(byte[] bytes) throws IOException {
        try {
            var value = Json.parse(new String(bytes, StandardCharsets.UTF_8), TradeWal.MAX_PAYLOAD);
            Json.keys(value, "table", "key", "value");
            return new Entry(Table.valueOf(Json.str(value, "table")), Json.str(value, "key"), value.getAsJsonObject("value"));
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade checkpoint record", invalid); }
    }
    private static byte[] manifest(Descriptor descriptor) throws IOException {
        var value = new JsonObject(); value.addProperty("format", 2); value.addProperty("id", descriptor.id());
        value.addProperty("sequence", descriptor.anchor().sequence()); value.addProperty("hash", descriptor.anchor().hash());
        value.addProperty("records", descriptor.records()); value.addProperty("bytes", descriptor.bytes()); value.addProperty("digest", descriptor.digest());
        return TradeWal.encodePayload(value, 8192);
    }
    private static long number(JsonObject value, String name) { return value.get(name).getAsBigDecimal().longValueExact(); }
}
