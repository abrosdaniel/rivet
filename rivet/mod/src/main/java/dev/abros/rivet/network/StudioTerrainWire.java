package dev.abros.rivet.network;

import java.util.function.Consumer;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;

/** Optional, server-to-client only. A null snapshot releases one chunk, a null position releases the view. */
public record StudioTerrainWire(ResourceLocation dimension, ChunkPos pos,
                                ClientboundLevelChunkWithLightPacket snapshot) implements CustomPacketPayload {
    public static Consumer<StudioTerrainWire> receive=packet->{};
    public static final Type<StudioTerrainWire> TYPE=new Type<>(ResourceLocation.fromNamespaceAndPath("rivet","studio_terrain"));
    public static final StreamCodec<RegistryFriendlyByteBuf,StudioTerrainWire> CODEC=StreamCodec.of((buf,p)->{
        buf.writeResourceLocation(p.dimension);
        buf.writeBoolean(p.pos!=null);
        if(p.pos==null)return;
        buf.writeChunkPos(p.pos);
        buf.writeBoolean(p.snapshot!=null);
        if(p.snapshot!=null)ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(buf,p.snapshot);
    },buf->{
        var dimension=buf.readResourceLocation();
        if(!buf.readBoolean())return new StudioTerrainWire(dimension,null,null);
        return new StudioTerrainWire(dimension,buf.readChunkPos(),
            buf.readBoolean()?ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf):null);
    });
    @Override public Type<StudioTerrainWire> type(){return TYPE;}
}
