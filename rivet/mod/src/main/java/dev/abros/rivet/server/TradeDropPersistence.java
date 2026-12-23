package dev.abros.rivet.server;

import dev.abros.rivet.core.PerformanceMetrics;
import dev.abros.rivet.core.TradeJournal;
import dev.abros.rivet.mixin.TradeEntityManagerAccessor;
import dev.abros.rivet.mixin.TradeEntitySectionsAccessor;
import dev.abros.rivet.mixin.TradeEntityStorageAccessor;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.chunk.storage.EntityStorage;

/** Targeted handoff to the native entity store, never a save-all or a second world writer. */
final class TradeDropPersistence {
    static final String MARKER = "rivetTradeDrop";

    private TradeDropPersistence() {}

    // A block chunk can be visible before its entity store has finished loading.
    // Probe only. Never load or generate terrain on behalf of a transfer.
    static boolean ready(ServerLevel level, net.minecraft.world.level.ChunkPos position) {
        return ((TradeEntityManagerAccessor) level).rivet$entityManager().areEntitiesLoaded(position.toLong());
    }

    static void verify(ServerLevel level, ItemEntity drop, TradeJournal.Drop intent, String receipt) throws IOException {
        var position = drop.chunkPosition();
        if (drop.level() != level || !drop.getStringUUID().equals(intent.entity())
                || !level.dimension().location().toString().equals(intent.dimension())
                || position.x != intent.chunkX() || position.z != intent.chunkZ()
                || receipt.isEmpty() || !receipt.equals(drop.getPersistentData().getString(MARKER))) {
            throw new IOException("A handler changed the pending Trade drop identity, location or receipt");
        }
    }

    static void persist(ServerLevel level, ItemEntity drop, TradeJournal.Drop intent, String receipt) throws Exception {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Trade entity capture outside server thread");
        long started = System.nanoTime();
        boolean failed = true;
        try {
            verify(level, drop, intent, receipt);
            var manager = ((TradeEntityManagerAccessor) level).rivet$entityManager();
            var position = drop.chunkPosition();
            if (!manager.areEntitiesLoaded(position.toLong())) {
                throw new IOException("Trade drop entity chunk is not loaded; no generation or partial snapshot is permitted");
            }
            var sections = (TradeEntitySectionsAccessor) manager;
            if (!(sections.rivet$storage() instanceof EntityStorage storage)) {
                throw new IOException("Unsupported native entity storage for Trade drops");
            }
            ListTag entities = new ListTag();
            boolean captured = false;
            for (Entity entity : sections.rivet$sections().getExistingSectionsInChunk(position.toLong())
                    .flatMap(section -> section.getEntities().filter(Entity::shouldBeSaved)).toList()) {
                var tag = new CompoundTag();
                // Native EntityStorage logs and skips serialization failures. A transaction must fail instead.
                if (!entity.save(tag)) throw new IOException("Cannot serialize an entity in the Trade drop chunk");
                entities.add(tag);
                if (entity == drop) {
                    captured = tag.hasUUID("UUID") && tag.getUUID("UUID").toString().equals(intent.entity())
                            && tag.getCompound("NeoForgeData").getString(MARKER).equals(receipt);
                }
            }
            if (!captured || drop.isRemoved()) throw new IOException("Trade drop absent from native entity snapshot");
            var snapshot = NbtUtils.addCurrentDataVersion(new CompoundTag());
            snapshot.put("Entities", entities);
            snapshot.putIntArray("Position", new int[]{position.x, position.z});
            var access = (TradeEntityStorageAccessor) storage;
            access.rivet$emptyChunks().remove(position.toLong());
            // Use the same ordered IOWorker as vanilla saves: a queued older autosave cannot overwrite this later.
            // The game thread cannot mutate ownership between capture and durable handoff.
            access.rivet$regions().write(position, snapshot)
                    .thenCompose(unused -> access.rivet$regions().synchronize(true))
                    .get(30, TimeUnit.SECONDS);
            failed = false;
        } finally {
            PerformanceMetrics.record("trade.drop.persist", System.nanoTime() - started, failed);
        }
    }
}
