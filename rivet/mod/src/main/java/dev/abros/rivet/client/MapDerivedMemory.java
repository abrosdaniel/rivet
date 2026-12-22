package dev.abros.rivet.client;

import dev.abros.rivet.core.map.MapMemoryBudget;
import net.minecraft.client.Minecraft;

/** One disposable-pixel quota. Source terrain, writeback and Java/driver overhead are separate. */
final class MapDerivedMemory {
    private static final MapMemoryBudget MEMORY=new MapMemoryBudget(Math.clamp(Runtime.getRuntime().maxMemory()/16,64L<<20,256L<<20));
    static MapMemoryBudget.Lease[] reserve(Object protectedKey,long... sizes){
        if(!Minecraft.getInstance().isSameThread())throw new IllegalStateException("Map admission must run on the render thread");
        long bytes=0;for(long size:sizes)bytes=Math.addExact(bytes,size);
        if(bytes>MEMORY.limit())return null;
        for(int attempt=0;attempt<=32;attempt++){
            var result=MEMORY.reserveAll(sizes);if(result!=null)return result;
            if(attempt==32||!(MapRegionTextures.evictDerived(false,protectedKey)||MapTerrainCache.evictDerived(protectedKey)||MapRegionTextures.evictDerived(true,protectedKey)))return null;
        }
        return null;
    }
    static void close(MapMemoryBudget.Lease... leases){for(var lease:leases)if(lease!=null)lease.close();}
    static long used(){return MEMORY.used();}
    static long limit(){return MEMORY.limit();}
    static long peak(){return MEMORY.peak();}
    /** Leave room for the previous minimap plus the new upload and other map consumers. */
    static int minimapSide(){int side=64;while(side<2048&&12L*(side*2)*(side*2)<=MEMORY.limit()/4)side*=2;return side;}
    private MapDerivedMemory(){}
}
