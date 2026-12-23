package dev.abros.rivet.mixin;

import dev.abros.rivet.client.StudioTerrainClient;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientChunkCache.class)
abstract class StudioChunkCacheMixin {
    // The normal player cache always wins, including during teleports and camera return.
    @Inject(method="getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/LevelChunk;",
        at=@At("RETURN"),cancellable=true)
    private void rivet$cameraChunk(int x,int z,ChunkStatus status,boolean fallback,CallbackInfoReturnable<LevelChunk> ci){
        if(ci.getReturnValue()!=null && !(ci.getReturnValue() instanceof EmptyLevelChunk))return;
        var extra=StudioTerrainClient.lookup((ClientChunkCache)(Object)this,x,z);
        if(extra!=null)ci.setReturnValue(extra);
    }

    @Inject(method="replaceWithPacketData",at=@At("HEAD"),cancellable=true)
    private void rivet$cameraSnapshot(CallbackInfoReturnable<LevelChunk> ci){
        var chunk=StudioTerrainClient.applying();
        if(chunk!=null)ci.setReturnValue(chunk);
    }
}
