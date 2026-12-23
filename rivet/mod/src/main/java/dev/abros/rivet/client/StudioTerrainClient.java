package dev.abros.rivet.client;

import dev.abros.rivet.network.StudioTerrainWire;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

/** A separate, bounded view. Never move the vanilla cache centre away from the player. */
public final class StudioTerrainClient {
    private static volatile ClientChunkCache owner;
    private static final ConcurrentHashMap<Long,LevelChunk> extra=new ConcurrentHashMap<>();
    private static LevelChunk applying;
    private StudioTerrainClient(){}
    public static LevelChunk applying(){return applying;}
    public static LevelChunk lookup(ClientChunkCache cache,int x,int z){
        return owner==cache?extra.get(ChunkPos.asLong(x,z)):null;
    }
    static void tick(){
        var level=Minecraft.getInstance().level;
        if(owner!=null && (level==null || owner!=level.getChunkSource())){
            owner=null;extra.clear();
        }
        StudioReadiness.tick();
    }
    static void receive(StudioTerrainWire data){
        var mc=Minecraft.getInstance();
        var level=mc.level;
        if(level==null || mc.getConnection()==null || !level.dimension().location().equals(data.dimension()))return;
        var cache=level.getChunkSource();
        if(owner!=cache){extra.clear();owner=cache;}
        if(data.pos()==null){
            for(var chunk:java.util.List.copyOf(extra.values()))apply(mc,chunk.getPos(),null);
        }else apply(mc,data.pos(),data.snapshot());
    }
    private static void apply(Minecraft mc,ChunkPos pos,net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket packet){
        var level=mc.level;
        var cache=level.getChunkSource();
        var old=extra.remove(pos.toLong());
        if(old!=null)old.clearAllBlockEntities();
        if(cache.getChunk(pos.x,pos.z,false)!=null)return;
        if(packet==null){
            if(old!=null){
                level.unload(old);
                mc.getConnection().handleForgetLevelChunk(new ClientboundForgetLevelChunkPacket(pos));
                for(int y=level.getMinSection();y<level.getMaxSection();y++)level.setSectionDirtyWithNeighbors(pos.x,y,pos.z);
            }
            return;
        }
        if(extra.size()>=256 || packet.getX()!=pos.x || packet.getZ()!=pos.z)return;
        var chunk=new LevelChunk(level,pos);
        var body=packet.getChunkData();
        chunk.replaceWithPacketData(body.getReadBuffer(),body.getHeightmaps(),body.getBlockEntitiesTagsConsumer(pos.x,pos.z));
        extra.put(pos.toLong(),chunk);
        level.onChunkLoaded(pos);
        StudioSodium.blocksLoaded(level,pos);
        // Keep vanilla's queued light work and mesh invalidation, without replacing body chunks.
        applying=chunk;
        try{mc.getConnection().handleLevelChunkWithLight(packet);}
        finally{applying=null;}
    }
    static boolean loaded(double x,double z){
        var level=Minecraft.getInstance().level;
        return level!=null && level.getChunkSource().getChunk(net.minecraft.util.Mth.floor(x)>>4,net.minecraft.util.Mth.floor(z)>>4,false)!=null;
    }
}
