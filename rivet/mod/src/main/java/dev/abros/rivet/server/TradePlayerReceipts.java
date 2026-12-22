package dev.abros.rivet.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

/** Disk reader used only by the Trade IO owner. Missing/unreadable player data is never an empty
 * receipt. A baseline without a Rivet tag is empty only after a real player.dat was decoded. */
final class TradePlayerReceipts {
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private final Path directory;
    TradePlayerReceipts(Path directory) throws IOException {
        this.directory = directory;
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Trade player-data directory is unavailable");
    }
    Path file(String player) throws IOException {
        try {
            if (!UUID.fromString(player).toString().equals(player)) throw new IOException("Invalid Trade player identity");
            return directory.resolve(player + ".dat");
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade player identity", invalid); }
    }
    String read(String player) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Trade player-data directory is unavailable");
        Path file = file(player);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_BYTES) throw new IOException("Trade player data is missing, unreadable or exceeds the recovery budget");
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            var data = NbtIo.readCompressed(input, NbtAccounter.create(MAX_BYTES));
            if (data.contains("NeoForgeData") && !data.contains("NeoForgeData", Tag.TAG_COMPOUND)) throw new IOException("Invalid Trade player-data compound");
            var forge = data.getCompound("NeoForgeData");
            if (forge.contains(ServerTrades.RECEIPT) && !forge.contains(ServerTrades.RECEIPT, Tag.TAG_STRING)) throw new IOException("Invalid Trade player receipt type");
            return forge.getString(ServerTrades.RECEIPT);
        } catch (RuntimeException invalid) { throw new IOException("Cannot decode Trade player receipt within its recovery budget", invalid); }
    }
    Map<String, String> all() throws IOException {
        var result = new HashMap<String, String>();
        try (var files = Files.list(directory)) {
            for (var file : files.filter(path -> path.getFileName().toString().endsWith(".dat")).toList()) {
                String name = file.getFileName().toString(); String player = name.substring(0, name.length() - 4);
                // PlayerDataStorage writes UUID-<random digits>.dat before replacing UUID.dat.
                // A crash may retain that incomplete save. It is never an ownership receipt,
                // even when the canonical file is missing; required players are checked later.
                if (temporary(player)) continue;
                result.put(player, read(player));
            }
        }
        return Map.copyOf(result);
    }
    private static boolean temporary(String name) {
        if (name.length() < 38 || name.length() > 57 || name.charAt(36) != '-') return false;
        try {
            String player = name.substring(0, 36);
            if (!UUID.fromString(player).toString().equals(player)) return false;
        } catch (IllegalArgumentException invalid) { return false; }
        for (int i = 37; i < name.length(); i++) if (name.charAt(i) < '0' || name.charAt(i) > '9') return false;
        return true;
    }
    boolean legacy(String player, String expected) {
        try {
            // Historical PREPARE may precede the first player save. Only this old-format recovery
            // predicate retains that distinction; v2 requires an existing durable baseline.
            if (!Files.exists(file(player), LinkOption.NOFOLLOW_LINKS)) return false;
            return read(player).equals(expected);
        } catch (IOException error) { throw new java.io.UncheckedIOException("Cannot recover the legacy Trade player receipt", error); }
    }
}
