package dev.abros.rivet.mixin;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EntityStorage.class)
public interface TradeEntityStorageAccessor {
    @Accessor("simpleRegionStorage") SimpleRegionStorage rivet$regions();
    @Accessor("emptyChunks") LongSet rivet$emptyChunks();
}
