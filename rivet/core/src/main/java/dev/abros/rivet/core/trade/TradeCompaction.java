package dev.abros.rivet.core.trade;

import dev.abros.rivet.core.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Deletes redundant physical versions only. Logical history, escrow and protocol evidence
 * remain in the selected checkpoint. A retained previous generation is diagnostic, not fallback. */
final class TradeCompaction {
    record Result(int operations, long bytes, boolean more) {}
    private record Generation(Path path, long sequence) {}
    private record Removal(Path path, boolean generation) {}
    static final class Plan {
        private final Path root;
        private final TradeCheckpoint.Descriptor checkpoint;
        private final String manifestHash;
        private final List<Removal> removals;
        private int next;
        private Plan(Path root, TradeCheckpoint.Descriptor checkpoint, String manifestHash, List<Removal> removals) {
            this.root = root; this.checkpoint = checkpoint; this.manifestHash = manifestHash; this.removals = List.copyOf(removals);
        }
        Result remove(int limit) throws IOException {
            if (limit < 1 || limit > 128) throw new IllegalArgumentException("Invalid Trade compaction budget");
            // A plan cannot delete through a different selected generation, even if called later.
            requirePointer(root, checkpoint, manifestHash);
            TradeFiles.requireDirectory(root.resolve("wal")); TradeFiles.requireDirectory(root.resolve("checkpoints"));
            int operations = 0; long bytes = 0;
            while (next < removals.size() && operations < limit) {
                interrupted(); var item = removals.get(next++);
                if (!item.generation()) {
                    regular(item.path()); bytes += Files.size(item.path()); Files.delete(item.path());
                    TradeFiles.forceDirectory(item.path().getParent());
                } else {
                    Path path = item.path(); TradeFiles.requireDirectory(path); knownContents(path);
                    if (!path.getFileName().toString().startsWith("gc-")) {
                        Path garbage = path.resolveSibling("gc-" + path.getFileName());
                        Files.move(path, garbage, StandardCopyOption.ATOMIC_MOVE); TradeFiles.forceDirectory(path.getParent()); path = garbage;
                    }
                    // Atomic gc rename makes an interrupted pair deletion recognizable on retry.
                    for (String name : List.of("state.bin", "manifest.json")) {
                        Path file = path.resolve(name);
                        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) { regular(file); bytes += Files.size(file); Files.delete(file); }
                    }
                    TradeFiles.forceDirectory(path); Files.delete(path); TradeFiles.forceDirectory(path.getParent());
                }
                operations++;
            }
            return new Result(operations, bytes, next < removals.size());
        }
    }

    /** Called after repository address rebinding at an acknowledged stable cut. */
    static Plan prepare(Path root, TradeWal wal, TradeCheckpoint selected) throws IOException {
        TradeFiles.requireDirectory(root); var checked = TradeCheckpoint.open(root);
        if (!checked.descriptor().equals(selected.descriptor())) throw new IOException("Trade compaction checkpoint changed");
        wal.adoptCheckpoint(checked.descriptor().anchor());
        var removals = new ArrayList<Removal>(); Path segments = root.resolve("wal"); TradeFiles.requireDirectory(segments);
        try (var files = Files.list(segments)) {
            for (Path file : files.sorted().toList()) {
                String name = file.getFileName().toString();
                if (!name.matches("[0-9]{20}\\.wal")) continue;
                regular(file);
                long first;
                try { first = Long.parseLong(name.substring(0, 20)); } catch (NumberFormatException error) { throw new IOException("Invalid Trade segment name", error); }
                if (first < 1) throw new IOException("Invalid Trade segment name");
                if (first <= checked.descriptor().anchor().sequence()) removals.add(new Removal(file, false));
            }
        }
        Path checkpoints = root.resolve("checkpoints"); TradeFiles.requireDirectory(checkpoints);
        var generations = new ArrayList<Generation>();
        try (var files = Files.list(checkpoints)) {
            for (Path path : files.sorted().toList()) {
                String name = path.getFileName().toString();
                if (name.equals(checked.descriptor().id()) || name.endsWith(".preparing")) continue;
                if (name.startsWith("gc-") && uuid(name.substring(3))) {
                    TradeFiles.requireDirectory(path); knownContents(path); removals.add(new Removal(path, true)); continue;
                }
                if (!uuid(name)) continue;
                TradeFiles.requireDirectory(path); knownContents(path);
                var manifest = Json.parse(new String(TradeFiles.read(path.resolve("manifest.json"), 8192), StandardCharsets.UTF_8), 8192);
                Json.keys(manifest, "format", "id", "sequence", "hash", "records", "bytes", "digest");
                long sequence;
                try {
                    if (manifest.get("format").getAsBigDecimal().longValueExact() != 2 || !name.equals(Json.str(manifest, "id"))) throw new IOException("Invalid redundant Trade generation");
                    sequence = manifest.get("sequence").getAsBigDecimal().longValueExact();
                } catch (RuntimeException invalid) { throw new IOException("Invalid redundant Trade generation", invalid); }
                if (sequence < 0) throw new IOException("Invalid redundant Trade generation");
                // An unactivated future cut is retained for diagnosis, not guessed away.
                if (sequence <= checked.descriptor().anchor().sequence()) generations.add(new Generation(path, sequence));
            }
        }
        generations.sort(Comparator.comparingLong(Generation::sequence).thenComparing(value -> value.path().toString()).reversed());
        for (int i = 1; i < generations.size(); i++) removals.add(new Removal(generations.get(i).path(), true));
        String manifestHash = TradeFiles.hash(TradeFiles.read(checkpoints.resolve(checked.descriptor().id()).resolve("manifest.json"), 8192));
        return new Plan(root, checked.descriptor(), manifestHash, removals);
    }
    private static void requirePointer(Path root, TradeCheckpoint.Descriptor expected, String manifestHash) throws IOException {
        TradeFiles.requireDirectory(root);
        TradeFiles.requireDirectory(root.resolve("checkpoints")); TradeFiles.requireDirectory(root.resolve("checkpoints").resolve(expected.id()));
        var pointer = Json.parse(new String(TradeFiles.read(root.resolve("CURRENT"), 4096), StandardCharsets.UTF_8), 4096);
        Json.keys(pointer, "format", "id", "manifest");
        try {
            if (pointer.get("format").getAsBigDecimal().longValueExact() != 2) throw new IOException("Unsupported Trade compaction pointer");
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade compaction pointer format", invalid); }
        if (!expected.id().equals(Json.str(pointer, "id")) || !manifestHash.equals(Json.str(pointer, "manifest"))) throw new IOException("Trade compaction CURRENT changed");
        var manifest = root.resolve("checkpoints").resolve(expected.id()).resolve("manifest.json");
        if (!TradeFiles.hash(TradeFiles.read(manifest, 8192)).equals(manifestHash)) throw new IOException("Trade compaction manifest changed");
    }
    private static void knownContents(Path path) throws IOException {
        try (var files = Files.list(path)) {
            for (var file : files.toList()) {
                if (!List.of("state.bin", "manifest.json").contains(file.getFileName().toString())) throw new IOException("Unexpected file in redundant Trade checkpoint");
                regular(file);
            }
        }
    }
    private static void regular(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Trade compaction refuses a non-regular file");
    }
    private static boolean uuid(String value) { try { return UUID.fromString(value).toString().equals(value); } catch (IllegalArgumentException ignored) { return false; } }
    private static void interrupted() throws java.io.InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Trade compaction interrupted");
    }
    private TradeCompaction() {}
}
