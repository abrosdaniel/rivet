package dev.abros.rivet.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import static dev.abros.rivet.server.TradeStorageFixtureChecks.*;

final class TradePlayerReceiptsChecks {
    private final Path root;
    TradePlayerReceiptsChecks(Path root) throws java.io.IOException { this.root = root; Files.createDirectories(root); }
    private final String player = UUID.randomUUID().toString();
    private Path file(String id) { return root.resolve(id + ".dat"); }
    private void save(String id, String receipt) throws IOException {
        var data = new CompoundTag(); var forge = new CompoundTag(); forge.putString(ServerTrades.RECEIPT, receipt);
        data.put("NeoForgeData", forge); NbtIo.writeCompressed(data, file(id));
    }
    void missingFileIsNotAnEmptyReceiptButDecodedLegacyBaselineIs() throws Exception {
        var reader = new TradePlayerReceipts(root);
        assertThrows(IOException.class, () -> reader.read(player)); assertFalse(reader.legacy(player, "legacy"));
        NbtIo.writeCompressed(new CompoundTag(), file(player)); assertEquals("", reader.read(player));
        save(player, "legacy"); assertTrue(reader.legacy(player, "legacy")); assertFalse(reader.legacy(player, "other"));
    }
    void enumerationIncludesOfflinePlayersAndPreservesTheirExactReceipts() throws Exception {
        String offline = UUID.randomUUID().toString(); save(player, "legacy"); save(offline, "2:opaque-v2-receipt");
        Files.writeString(root.resolve(player + ".dat_old"), "old save is not current ownership");
        assertEquals(Map.of(player, "legacy", offline, "2:opaque-v2-receipt"), new TradePlayerReceipts(root).all());
    }
    void interruptedNativeSaveIsNeverUsedAsTheAuthoritativePlayerReceipt() throws Exception {
        var reader = new TradePlayerReceipts(root);
        save(player, "committed-receipt");
        save(player + "-388139527874271805", "uncommitted-temp-receipt");
        Files.writeString(file(player + "-18446744073709551615"), "incomplete compressed NBT");
        assertEquals(Map.of(player, "committed-receipt"), reader.all());
        Files.delete(file(player));
        assertEquals(Map.of(), reader.all());
        assertThrows(IOException.class, () -> reader.read(player));
        Files.writeString(file(player + "-unexpected"), "not a vanilla temporary save");
        assertThrows(IOException.class, reader::all);
    }
    void malformedCompoundAndNonStringReceiptCannotBecomeAnEmptyBaseline() throws Exception {
        var reader = new TradePlayerReceipts(root); var data = new CompoundTag(); data.putString("NeoForgeData", "wrong type");
        NbtIo.writeCompressed(data, file(player)); assertThrows(IOException.class, () -> reader.read(player));
        data = new CompoundTag(); var forge = new CompoundTag(); forge.putLong(ServerTrades.RECEIPT, 17); data.put("NeoForgeData", forge);
        NbtIo.writeCompressed(data, file(player)); assertThrows(IOException.class, reader::all);
        Files.writeString(file(player), "truncated player file"); assertThrows(IOException.class, () -> reader.read(player));
    }
    void invalidNamesAndOversizedFilesFailBeforeDecoding() throws Exception {
        var reader = new TradePlayerReceipts(root); assertThrows(IOException.class, () -> reader.file("../player"));
        try (var file = new java.io.RandomAccessFile(file(player).toFile(), "rw")) { file.setLength(64L * 1024 * 1024 + 1); }
        assertThrows(IOException.class, () -> reader.read(player));
        Files.delete(file(player)); Files.writeString(root.resolve("unknown.dat"), "not a Minecraft player identity");
        assertThrows(IOException.class, reader::all);
    }
}
