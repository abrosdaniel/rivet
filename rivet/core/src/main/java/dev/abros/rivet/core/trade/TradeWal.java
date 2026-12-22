package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import com.google.gson.JsonIOException;
import dev.abros.rivet.core.Json;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/** Segmented, checksummed Trade log. Not enabled by the legacy runtime until migration is verified.
 * A caller owns receipt resolution: this class never guesses item ownership or discards a damaged record. */
public final class TradeWal implements AutoCloseable {
    public enum Kind { PREPARE, COMMIT, ABORT, REJECT_DROP }
    private static final Kind[] KINDS = Kind.values();
    private static final java.util.Set<Path> OWNERS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public record Location(String segment, long offset, int length, long sequence, String hash) {}
    public record Entry(long sequence, Kind kind, UUID transaction, JsonObject payload, String hash, Location location) {
        public Head head() { return new Head(sequence, hash); }
    }
    public record Head(long sequence, String hash) {}
    public record IncompleteTail(String segment, long offset, long bytesPresent) {}
    private record State(long sequence, byte[] hash, Path last, IncompleteTail tail) {}
    private static final int MAGIC = 0x52565732, VERSION = 2, HEADER_CONTENT = 100, HEADER_SIZE = 132;
    public static final int MAX_PAYLOAD = 64 * 1024 * 1024;
    private final Path directory;
    private Head base;
    private final long segmentBytes;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private FileChannel writer;
    private Path writerPath;
    private Location lastLocation;
    private long sequence;
    private byte[] headHash = new byte[32];
    private IncompleteTail tail;
    private boolean closed, failed, replaying;

    public TradeWal(Path directory) throws IOException { this(directory, 32L * 1024 * 1024); }

    public TradeWal(Path directory, long segmentBytes) throws IOException {
        this(directory, segmentBytes, new Head(0, "0".repeat(64)));
    }

    /** The caller must validate CURRENT's checkpoint and acknowledged head before supplying base.
     * Older segment files are retained/ignored; this class never deletes recovery input. */
    public TradeWal(Path directory, long segmentBytes, Head base) throws IOException {
        if (segmentBytes < HEADER_SIZE + 2 || segmentBytes > 256L * 1024 * 1024) throw new IllegalArgumentException("Invalid Trade WAL segment size");
        if (base == null) throw new IllegalArgumentException("Missing Trade checkpoint anchor");
        this.base = TradeFiles.head(base.sequence(), base.hash());
        TradeFiles.directory(directory);
        this.directory = directory.toRealPath(); this.segmentBytes = segmentBytes;
        // Do not even open a second descriptor in this JVM: on some platforms closing it can
        // release process-wide POSIX locks belonging to the first descriptor.
        if (!OWNERS.add(this.directory)) throw new IOException("Trade WAL is already owned by this process");
        FileChannel channel = null;
        FileLock acquired;
        try {
            channel = FileChannel.open(this.directory.resolve("writer.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            acquired = channel.tryLock();
            if (acquired == null) throw new IOException("Trade WAL is already owned by another writer");
        } catch (IOException | RuntimeException error) {
            if (channel != null) try { channel.close(); } catch (IOException close) { error.addSuppressed(close); }
            if (channel == null || !channel.isOpen()) OWNERS.remove(this.directory);
            throw new IOException("Cannot acquire the Trade WAL writer lock", error);
        }
        lockChannel = channel; lock = acquired;
        try {
            var state = scan(entry -> lastLocation = entry.location());
            sequence = state.sequence(); headHash = state.hash(); tail = state.tail();
            if (state.last() != null) {
                writerPath = state.last();
                writer = FileChannel.open(state.last(), StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                writer.position(writer.size());
            }
        } catch (IOException | RuntimeException error) {
            try { if (writer != null) writer.close(); } catch (IOException close) { error.addSuppressed(close); }
            try { lock.release(); } catch (IOException close) { error.addSuppressed(close); }
            try { lockChannel.close(); } catch (IOException close) { error.addSuppressed(close); }
            if (!lock.isValid() && !lockChannel.isOpen()) OWNERS.remove(this.directory);
            throw error;
        }
    }

    public synchronized Head head() { return new Head(sequence, java.util.HexFormat.of().formatHex(headHash)); }
    public synchronized Location lastLocation() { return lastLocation; }
    Head base() { return base; }
    synchronized Head durableHead() throws IOException { writable(); return head(); }
    public synchronized Optional<IncompleteTail> incompleteTail() { return Optional.ofNullable(tail); }

    /** Creates a segment boundary at a stable checkpoint cut. Domain must have no unresolved PREPARE.
     * A later CURRENT may use the returned anchor while old segments remain available as backup. */
    public synchronized Head checkpointBoundary() throws IOException {
        writable();
        try { if (writer == null || writer.size() != 0) rotate(Math.addExact(sequence, 1)); }
        catch (IOException error) { failed = true; throw error; }
        return head();
    }
    synchronized void requireCheckpointBoundary(Head anchor) throws IOException {
        if (head().equals(anchor)) checkpointBoundary();
        Path following = directory.resolve(String.format(java.util.Locale.ROOT, "%020d.wal", Math.addExact(anchor.sequence(), 1)));
        if (!Files.isRegularFile(following, LinkOption.NOFOLLOW_LINKS)) throw corrupt("Checkpoint has no durable segment boundary");
    }

    /** Repository has already verified/published CURRENT and rebound every prefix address.
     * Advancing the in-memory base precedes any prefix deletion; restart reads the same CURRENT. */
    synchronized void adoptCheckpoint(Head anchor) throws IOException {
        writable();
        if (anchor.sequence() < base.sequence()) throw new IOException("Trade compaction cannot move its checkpoint backwards");
        requirePrefix(anchor); requireCheckpointBoundary(anchor);
        base = anchor;
        if (lastLocation != null && lastLocation.sequence() <= base.sequence()) lastLocation = null;
    }

    /** Serial order remains global. PREPARE must be durable before a caller changes world/player files. */
    public synchronized long append(Kind kind, UUID transaction, JsonObject payload) throws IOException {
        writable();
        if (kind == null || transaction == null || payload == null) throw new IllegalArgumentException("Missing Trade WAL record field");
        byte[] data = encodePayload(payload, MAX_PAYLOAD);
        long next = Math.addExact(sequence, 1);
        var header = ByteBuffer.allocate(HEADER_SIZE);
        header.putInt(MAGIC).putShort((short) VERSION).put((byte) (kind.ordinal() + 1)).put((byte) 0)
                .putLong(next).putInt(data.length).putLong(transaction.getMostSignificantBits()).putLong(transaction.getLeastSignificantBits())
                .put(headHash).put(hash(data));
        header.put(hash(Arrays.copyOf(header.array(), HEADER_CONTENT))).flip();
        try {
            if (writer == null || writer.size() > 0 && writer.size() + HEADER_SIZE + data.length > segmentBytes) rotate(next);
            long offset = writer.position();
            writeFully(writer, header); writeFully(writer, ByteBuffer.wrap(data)); writer.force(true);
            sequence = next; headHash = hash(header.array());
            lastLocation = new Location(writerPath.getFileName().toString(), offset, data.length, next, java.util.HexFormat.of().formatHex(headHash));
            return sequence;
        } catch (IOException error) {
            failed = true; // A timeout/error is not proof that an append was absent. Reopen and reconcile.
            throw error;
        }
    }

    /** Streams one bounded record at a time. Valid prefix inspection is allowed before resolving an incomplete tail. */
    public synchronized void replay(Consumer<Entry> consumer) throws IOException {
        ensureOpen();
        if (replaying) throw new IllegalStateException("Trade WAL replay is already in progress");
        replaying = true;
        try {
            var state = scan(consumer);
            if (state.sequence() != sequence || !MessageDigest.isEqual(state.hash(), headHash)) throw corrupt("Journal changed outside its writer");
        } finally { replaying = false; }
    }

    /** Reads one immutable, already chain-verified record selected by a rebuilt index. Does not
     * scan prior segments and never treats a cached location as independent ownership evidence. */
    public synchronized Entry read(Location location) throws IOException {
        ensureOpen(); TradeFiles.requireDirectory(directory);
        if (location == null || location.segment() == null || !location.segment().matches("[0-9]{20}\\.wal")
                || location.offset() < 0 || location.length() < 2 || location.length() > MAX_PAYLOAD
                || location.sequence() <= base.sequence() || location.sequence() > sequence || location.hash() == null
                || !location.hash().matches("[0-9a-f]{64}")) throw corrupt("Invalid record location");
        try (var input = FileChannel.open(directory.resolve(location.segment()), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (location.offset() > input.size() - HEADER_SIZE - (long) location.length()) throw corrupt("Record location exceeds its segment");
            input.position(location.offset()); byte[] raw = read(input, HEADER_SIZE);
            if (!MessageDigest.isEqual(hash(raw), java.util.HexFormat.of().parseHex(location.hash()))
                    || !MessageDigest.isEqual(hash(Arrays.copyOf(raw, HEADER_CONTENT)), Arrays.copyOfRange(raw, HEADER_CONTENT, HEADER_SIZE)))
                throw corrupt("Record index differs from its header");
            var header = ByteBuffer.wrap(raw);
            int magic = header.getInt(), version = Short.toUnsignedInt(header.getShort()), kind = Byte.toUnsignedInt(header.get()), flags = Byte.toUnsignedInt(header.get());
            long seq = header.getLong(); int length = header.getInt(); UUID transaction = new UUID(header.getLong(), header.getLong());
            header.position(header.position() + 32); byte[] digest = new byte[32]; header.get(digest);
            if (magic != MAGIC || version != VERSION || flags != 0 || kind < 1 || kind > KINDS.length
                    || seq != location.sequence() || length != location.length()) throw corrupt("Invalid indexed record header");
            byte[] data = read(input, length);
            if (!MessageDigest.isEqual(hash(data), digest)) throw corrupt("Indexed record payload checksum mismatch");
            JsonObject payload;
            try { payload = Json.parse(new String(data, StandardCharsets.UTF_8), MAX_PAYLOAD); }
            catch (RuntimeException invalid) { throw corrupt("Invalid indexed record payload"); }
            return new Entry(seq, KINDS[kind - 1], transaction, payload, location.hash(), location);
        }
    }

    /** Verifies an independently durable receipt/checkpoint anchor against the valid log prefix.
     * Checksums alone cannot detect removal of a complete suffix. The domain must supply every
     * still-owned receipt anchor before accepting recovery or allowing a new mutation. */
    public synchronized void requirePrefix(Head required) throws IOException {
        ensureOpen();
        if (required == null || required.sequence() < 0 || required.hash() == null || !required.hash().matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid Trade WAL anchor");
        try {
            var state = scan(entry -> {}, required);
            if (state.sequence() != sequence || !MessageDigest.isEqual(state.hash(), headHash)) throw corrupt("Journal changed outside its writer");
        } catch (IOException error) { failed = true; throw error; }
    }

    static byte[] encodePayload(JsonObject payload, int maximum) throws IOException {
        validatePayload(payload, 0);
        var bytes = new ByteArrayOutputStream(Math.min(maximum, 8192));
        var bounded = new OutputStream() {
            private void reserve(int count) throws IOException {
                if (count > maximum - bytes.size()) throw new IOException("Trade WAL record exceeds the supported payload limit");
            }
            @Override public void write(int value) throws IOException { reserve(1); bytes.write(value); }
            @Override public void write(byte[] value, int offset, int count) throws IOException { reserve(count); bytes.write(value, offset, count); }
        };
        try (var writer = new OutputStreamWriter(bounded, StandardCharsets.UTF_8)) {
            Json.GSON.toJson(payload, writer);
        } catch (JsonIOException invalid) {
            if (invalid.getCause() instanceof IOException limit) throw limit;
            throw invalid;
        }
        return bytes.toByteArray();
    }

    private static void validatePayload(com.google.gson.JsonElement value, int depth) throws IOException {
        // Match the strict recovery reader before any durable append. A writer must never
        // acknowledge a tree which its own decoder will reject after restart.
        if (depth > 32) throw new IOException("Trade WAL payload nesting limit");
        if (value.isJsonObject()) {
            for (var entry : value.getAsJsonObject().entrySet()) validatePayload(entry.getValue(), depth + 1);
        } else if (value.isJsonArray()) {
            if (value.getAsJsonArray().size() > 20001) throw new IOException("Trade WAL payload array limit");
            for (var entry : value.getAsJsonArray()) validatePayload(entry, depth + 1);
        }
    }

    /** Explicit crash recovery only, after the domain has inspected the valid prefix and player receipts.
     * Complete bad checksums are never eligible for this operation. */
    public synchronized void discardIncompleteTail(long expectedHead) throws IOException {
        ensureOpen();
        if (failed || replaying || tail == null || sequence != expectedHead) throw new IOException("Trade WAL tail is not eligible for recovery");
        try {
            writer.truncate(tail.offset()); writer.force(true); writer.position(tail.offset()); tail = null;
        } catch (IOException error) { failed = true; throw error; }
    }

    private void writable() throws IOException {
        ensureOpen();
        TradeFiles.requireDirectory(directory);
        if (failed) throw new IOException("Trade WAL write result is unresolved; reopen and reconcile before writing");
        if (tail != null) throw new IOException("Trade WAL has an unresolved incomplete tail");
        if (replaying) throw new IOException("Cannot append while replaying Trade WAL");
    }
    private void ensureOpen() throws IOException { if (closed) throw new IOException("Trade WAL is closed"); }

    private void rotate(long first) throws IOException {
        if (writer != null) writer.close();
        writerPath = directory.resolve(String.format(java.util.Locale.ROOT, "%020d.wal", first));
        writer = FileChannel.open(writerPath,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        writer.force(true); // Empty checkpoint boundaries must persist too.
        forceDirectory();
    }

    private State scan(Consumer<Entry> consumer) throws IOException { return scan(consumer, null); }

    private State scan(Consumer<Entry> consumer, Head required) throws IOException {
        List<Path> files;
        try (var entries = Files.list(directory)) {
            files = entries.filter(path -> path.getFileName().toString().endsWith(".wal")).sorted().toList();
        }
        long lastSequence = base.sequence(); byte[] previous = java.util.HexFormat.of().parseHex(base.hash()); Path last = null;
        boolean anchored = required == null || required.equals(base);
        for (int index = 0; index < files.size(); index++) {
            Path path = files.get(index); String name = path.getFileName().toString();
            if (!name.matches("[0-9]{20}\\.wal") || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw corrupt("Invalid segment entry");
            long first;
            try { first = Long.parseLong(name.substring(0, 20)); }
            catch (NumberFormatException invalid) { throw corrupt("Invalid segment sequence"); }
            if (first < 1) throw corrupt("Invalid segment sequence");
            if (first <= base.sequence()) continue; // CURRENT owns this prefix; never choose a fallback generation.
            if (first != lastSequence + 1) throw corrupt("Missing or reordered segment");
            last = path; boolean finalSegment = index == files.size() - 1;
            try (var input = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                long size = input.size();
                while (input.position() < size) {
                    long offset = input.position(), remaining = size - offset;
                    if (remaining < HEADER_SIZE) {
                        if (!finalSegment) throw corrupt("Incomplete record before the final segment");
                        return checked(new State(lastSequence, previous, last, new IncompleteTail(name, offset, remaining)), anchored);
                    }
                    byte[] rawHeader = read(input, HEADER_SIZE);
                    if (!MessageDigest.isEqual(hash(Arrays.copyOf(rawHeader, HEADER_CONTENT)), Arrays.copyOfRange(rawHeader, HEADER_CONTENT, HEADER_SIZE)))
                        throw corrupt("Record header checksum mismatch");
                    var header = ByteBuffer.wrap(rawHeader);
                    int magic = header.getInt(), version = Short.toUnsignedInt(header.getShort()), kind = Byte.toUnsignedInt(header.get()), flags = Byte.toUnsignedInt(header.get());
                    long seq = header.getLong(); int length = header.getInt(); UUID transaction = new UUID(header.getLong(), header.getLong());
                    byte[] prior = new byte[32], digest = new byte[32]; header.get(prior).get(digest);
                    if (magic != MAGIC || version != VERSION || flags != 0 || kind < 1 || kind > KINDS.length) throw corrupt("Unsupported record header");
                    if (seq != lastSequence + 1 || !MessageDigest.isEqual(prior, previous)) throw corrupt("Record chain or sequence mismatch");
                    if (length < 2 || length > MAX_PAYLOAD) throw corrupt("Invalid payload size");
                    if (input.size() - input.position() < length) {
                        if (!finalSegment) throw corrupt("Incomplete payload before the final segment");
                        return checked(new State(lastSequence, previous, last, new IncompleteTail(name, offset, size - offset)), anchored);
                    }
                    byte[] data = read(input, length);
                    if (!MessageDigest.isEqual(hash(data), digest)) throw corrupt("Record payload checksum mismatch");
                    JsonObject payload;
                    try { payload = Json.parse(new String(data, StandardCharsets.UTF_8), MAX_PAYLOAD); }
                    catch (RuntimeException invalid) { throw corrupt("Invalid record payload"); }
                    previous = hash(rawHeader);
                    String checksum = java.util.HexFormat.of().formatHex(previous);
                    consumer.accept(new Entry(seq, KINDS[kind - 1], transaction, payload, checksum, new Location(name, offset, length, seq, checksum)));
                    lastSequence = seq;
                    if (required != null && required.sequence() == seq) {
                        if (!MessageDigest.isEqual(previous, java.util.HexFormat.of().parseHex(required.hash()))) throw corrupt("Receipt/checkpoint anchor differs from journal");
                        anchored = true;
                    }
                }
                if (size == 0 && !finalSegment) throw corrupt("Empty non-final segment");
            }
        }
        if (base.sequence() > 0 && last == null) throw corrupt("Checkpoint segment boundary is missing");
        return checked(new State(lastSequence, previous, last, null), anchored);
    }

    private static State checked(State state, boolean anchored) throws IOException {
        if (!anchored) throw corrupt("Receipt/checkpoint anchor is missing from journal");
        return state;
    }

    private static byte[] read(FileChannel input, int length) throws IOException {
        var target = ByteBuffer.allocate(length);
        while (target.hasRemaining()) if (input.read(target) < 0) throw corrupt("Segment changed during read");
        return target.array();
    }
    private static void writeFully(FileChannel output, ByteBuffer data) throws IOException { while (data.hasRemaining()) output.write(data); }
    private static byte[] hash(byte[] data) {
        try { return MessageDigest.getInstance("SHA-256").digest(data); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static IOException corrupt(String reason) { return new IOException("Trade WAL is corrupt: " + reason); }
    private void forceDirectory() throws IOException {
        TradeFiles.forceDirectory(directory);
    }
    @Override public synchronized void close() throws IOException {
        if (closed) return; closed = true;
        IOException failure = null;
        try { if (writer != null) writer.close(); } catch (IOException error) { failure = error; }
        try { lock.release(); } catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        try { lockChannel.close(); } catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        if (!lock.isValid() && !lockChannel.isOpen()) OWNERS.remove(directory);
        if (failure != null) throw failure;
    }
}
