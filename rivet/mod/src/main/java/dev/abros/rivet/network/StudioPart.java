package dev.abros.rivet.network;

import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.StudioTransfer;
import io.netty.util.AttributeKey;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import java.util.function.Consumer;

/** Optional on old servers. Keep both menu codecs and their limits unchanged. */
public record StudioPart(int index,boolean last,byte[] data) implements CustomPacketPayload {
    public static final Type<StudioPart> TYPE=new Type<>(ResourceLocation.fromNamespaceAndPath("rivet","studio_part"));
    static final StreamCodec<FriendlyByteBuf,StudioPart> CODEC=StreamCodec.of(
        (buf,p)->{buf.writeVarInt(p.index);buf.writeBoolean(p.last);buf.writeByteArray(p.data);},
        buf->new StudioPart(buf.readVarInt(),buf.readBoolean(),buf.readByteArray(StudioTransfer.PART)));
    private static final AttributeKey<dev.abros.rivet.core.IngressBudget> PARTS=AttributeKey.valueOf("rivet:studio_rate");
    private static final AttributeKey<StudioTransfer> STREAM=AttributeKey.valueOf("rivet:studio_part");
    @Override public Type<StudioPart> type(){return TYPE;}

    public static void send(String text,Consumer<StudioPart> out){
        var chunks=StudioTransfer.split(text);
        for(int i=0;i<chunks.size();i++)out.accept(new StudioPart(i,i==chunks.size()-1,chunks.get(i)));
    }

    static void receive(StudioPart p,IPayloadContext context){
        var slot=context.connection().channel().attr(STREAM);
        boolean request=context.flow().isServerbound();
        try{
            if(request){
                var rate=context.connection().channel().attr(PARTS);
                if(rate.get()==null)rate.set(new dev.abros.rivet.core.IngressBudget());
                // Compressed input has a separate budget. Keep menu/ack work available.
                if(!rate.get().acquire((p.data.length+3)/4))throw new java.io.IOException();
                rate.get().release();
            }
            if(p.index==0)slot.set(new StudioTransfer());
            var transfer=slot.get();
            if(transfer==null)throw new java.io.IOException();
            String text=transfer.accept(p.index,p.last,p.data);
            if(text==null)return;
            slot.set(null);
            var json=Json.parse(text);
            String kind=Json.opt(json,request?"action":"kind","");
            if(!kind.equals("studio") && (request || !kind.equals("studioFrame") && !kind.equals("studioProbe")))throw new java.io.IOException();
            Runnable deliver=()->{
                if(request)Protocol.featureRequest.accept(json,context);
                else if(Protocol.acceptsFeatureState.test(context.connection()))Protocol.featureState.accept(json);
            };
            // Full compressed input is metered above. File windows have a separate, bounded cadence.
            if(request){
                boolean file=kind.equals("studio") && Json.opt(json,"op","").equals("uploadMedia") && json.has("sha")
                    && text.length()<=704*1024 && Json.opt(json,"bytes","").length()>=text.length()-2048;
                Ingress.dispatch(file?text.length()/4:Math.min(text.length(),1024*1024),context,deliver);
            }
            else context.enqueueWork(deliver);
        }catch(Exception invalid){
            slot.set(null);
            context.disconnect(net.minecraft.network.chat.Component.literal("Invalid Rivet Studio transfer"));
        }
    }
}
