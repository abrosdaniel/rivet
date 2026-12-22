package dev.abros.rivet.server;

import dev.abros.rivet.mixin.TradeEntityManagerAccessor;
import dev.abros.rivet.mixin.TradeEntitySectionsAccessor;
import dev.abros.rivet.mixin.TradeEntityStorageAccessor;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.storage.LevelResource;

/** Test-only wrapper of the real native writer. No production failpoint or alternate persistence path. */
final class TradeCrashStorage extends SimpleRegionStorage {
    private final SimpleRegionStorage delegate;
    private final String fault;
    private volatile boolean pending;

    private TradeCrashStorage(ServerLevel level, SimpleRegionStorage delegate, String fault) {
        super(delegate.storageInfo(), level.getServer().getWorldPath(LevelResource.ROOT).resolve("rivet/crash-unused-storage"),
                DataFixers.getDataFixer(), false, DataFixTypes.ENTITY_CHUNK);
        this.delegate = delegate;
        this.fault = fault;
    }

    static void install(ServerLevel level, String fault) throws Exception {
        var manager = ((TradeEntityManagerAccessor) level).rivet$entityManager();
        var storage = (EntityStorage) ((TradeEntitySectionsAccessor) manager).rivet$storage();
        var original = ((TradeEntityStorageAccessor) storage).rivet$regions();
        var field = EntityStorage.class.getDeclaredField("simpleRegionStorage");
        field.setAccessible(true);
        field.set(storage, new TradeCrashStorage(level, original, fault));
    }

    @Override public CompletableFuture<java.util.Optional<CompoundTag>> read(ChunkPos position) { return delegate.read(position); }
    @Override public CompoundTag upgradeChunkTag(CompoundTag data, int fallback) { return delegate.upgradeChunkTag(data, fallback); }

    @Override public CompletableFuture<Void> write(ChunkPos position, CompoundTag data) {
        boolean handoff = data != null && data.getList("Entities", 10).stream().anyMatch(tag ->
                ((CompoundTag) tag).getCompound("NeoForgeData").contains(TradeDropPersistence.MARKER));
        if (!handoff) return delegate.write(position, data);
        pending = true;
        if (fault.equals("write")) return CompletableFuture.failedFuture(new IOException("Injected native write failure"));
        if (fault.equals("autosave")) {
            var older = data.copy();
            older.getList("Entities", 10).removeIf(tag -> ((CompoundTag) tag).getCompound("NeoForgeData").contains(TradeDropPersistence.MARKER));
            delegate.write(position, older); // Older queued autosave must not overwrite the later handoff.
        }
        var written = delegate.write(position, data);
        return fault.equals("after-write") ? written.thenRun(() -> checkpoint(fault)) : written;
    }

    @Override public CompletableFuture<Void> synchronize(boolean force) {
        if (!pending) return delegate.synchronize(force);
        pending = false;
        if (fault.equals("sync")) return CompletableFuture.failedFuture(new IOException("Injected native sync failure"));
        var synced = delegate.synchronize(force);
        return fault.equals("after-sync") ? synced.thenRun(() -> checkpoint(fault)) : synced;
    }

    private static void checkpoint(String point) {
        System.out.println("RIVET_TRADE_CRASH_CHECKPOINT " + point);
        try { new CountDownLatch(1).await(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
    }

    @Override public void close() throws IOException { try { delegate.close(); } finally { super.close(); } }
}
