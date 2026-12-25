package dev.abros.rivet.server;

import com.mojang.authlib.GameProfile;
import dev.abros.rivet.network.StudioTerrainWire;
import io.netty.buffer.Unpooled;
import java.util.*;
import java.util.function.BooleanSupplier;
import net.minecraft.network.*;
import net.minecraft.network.protocol.*;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.*;
import net.minecraft.server.network.*;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.bus.api.*;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Dedicated fixture. Exercise the real camera scheduler and vanilla tracker with in-process sinks. */
@EventBusSubscriber(modid="rivet")
public final class StudioAudienceFixture {
    private static final int count=Math.clamp(Integer.parseInt(System.getenv().getOrDefault("RIVET_TEST_VIEWERS","100")),1,200);
    private static final int lastStatic=1100+Math.max(0,count-100)*7;
    private static final boolean enabled="audienceLoad".equals(System.getenv("RIVET_STUDIO_STAGE"));
    private static final List<ServerPlayer> viewers=new ArrayList<>();
    private static final List<Cow> herd=new ArrayList<>();
    private static final List<Long> samples=new ArrayList<>();
    private static long started,wall,bytes,updates;
    private static int frame,chunks,peak,prior,clears;
    private static final class Sink extends ServerGamePacketListenerImpl {
        Sink(ServerPlayer p){
            super(p.server,new Connection(PacketFlow.SERVERBOUND),p,CommonListenerCookie.createInitial(p.getGameProfile(),false));
        }
        @Override public boolean isAcceptingMessages(){return true;}
        @Override public void send(Packet<?> packet){send(packet,null);}
        @Override public void send(Packet<?> packet,PacketSendListener ignored){
            if(packet instanceof ClientboundCustomPayloadPacket custom && custom.payload() instanceof StudioTerrainWire wire){
                if(wire.pos()==null)clears++;
                if(wire.snapshot()==null)return;
                chunks++;
                var buf=new RegistryFriendlyByteBuf(Unpooled.buffer(),player.registryAccess());
                try{StudioTerrainWire.CODEC.encode(buf,wire);bytes+=buf.readableBytes();}
                finally{buf.release();}
            }else if(packet instanceof ClientboundMoveEntityPacket || packet instanceof ClientboundTeleportEntityPacket)updates++;
        }
    }
    private static Object field(String name)throws ReflectiveOperationException{
        var f=StudioTerrain.class.getDeclaredField(name);f.setAccessible(true);return f.get(null);
    }
    @SuppressWarnings("unchecked")
    private static void focus(ServerLevel level,int count,int x)throws ReflectiveOperationException{
        var map=(Map<UUID,Object>)field("views");
        var constructor=Class.forName(StudioTerrain.class.getName()+"$View").getDeclaredConstructor(ServerPlayer.class,BooleanSupplier.class);
        constructor.setAccessible(true);
        var focus=StudioTerrain.class.getDeclaredMethod("focus",ServerPlayer.class,ChunkPos.class,ChunkPos.class,boolean.class);
        focus.setAccessible(true);
        for(int i=0;i<count;i++){
            if(viewers.size()==i){
                var p=new FakePlayer(level,new GameProfile(UUID.randomUUID(),"Camera"+i));
                new Sink(p);viewers.add(p);
                map.put(p.getUUID(),constructor.newInstance(p,(BooleanSupplier)()->true));
            }
            focus.invoke(null,viewers.get(i),new ChunkPos(x,0),null,false);
        }
    }
    @SubscribeEvent(priority=EventPriority.HIGHEST)
    public static void pre(ServerTickEvent.Pre e)throws ReflectiveOperationException{
        if(!enabled || frame>=(lastStatic+400))return;
        started=System.nanoTime();frame++;
        var level=e.getServer().overworld();
        if(frame==1 || frame==101 || frame==301 || frame==(lastStatic+1) || frame==(lastStatic+301)){
            samples.clear();wall=started;chunks=prior=peak=0;updates=bytes=0;
        }
        if(frame>=101 && frame<=(lastStatic+300) && frame%5==1)
            focus(level,frame<=300?1:count,frame<=lastStatic?24:24+(frame-(lastStatic+1))/75);
        if(frame==200){
            for(int i=0;i<24;i++){
                var cow=new Cow(net.minecraft.world.entity.EntityType.COW,level);
                cow.moveTo(394+i%5,160,5+i/5);cow.setNoGravity(true);cow.setNoAi(true);cow.setPersistenceRequired();
                if(!level.addFreshEntity(cow))throw new AssertionError("spawn");
                // Synthetic viewers are not in ServerLevel.players(), so replay vanilla's
                // spawn notification for the first one. Later viewers use normal chunk pairing.
                var map=((dev.abros.rivet.mixin.StudioTrackingAccessor)level.getChunkSource().chunkMap).rivet$trackers();
                ((dev.abros.rivet.mixin.StudioTrackerInvoker)map.get(cow.getId())).rivet$refresh(viewers.getFirst());
                herd.add(cow);
            }
        }
        if(frame%3==0 && frame<=(lastStatic+300)){
            for(var cow:herd)cow.setPos(cow.getX(),160+Math.sin(frame*.1),cow.getZ());
        }
    }
    @SubscribeEvent(priority=EventPriority.LOWEST)
    public static void post(ServerTickEvent.Post e)throws ReflectiveOperationException{
        if(!enabled || frame>(lastStatic+400) || started==0)return;
        long now=System.nanoTime();
        samples.add(now-started);
        peak=Math.max(peak,chunks-prior);prior=chunks;
        if(frame==100 || frame==300 || frame==lastStatic || frame==(lastStatic+300) || frame==(lastStatic+400)){
            Collections.sort(samples);
            int watchers=herd.isEmpty()?0:e.getServer().overworld().getChunkSource().chunkMap.getPlayersWatching(herd.getFirst()).size();
            int active=((Set<?>)field("active")).size(),tickets=((Set<?>)field("tickets")).size();
            System.out.printf(Locale.ROOT,"STUDIO_LOAD tick=%d mean=%.3f p95=%.3f max=%.3f over50=%d wall=%.2f chunks=%d peak=%d bytes=%d moves=%d watchers=%d active=%d tickets=%d clears=%d%n",
                frame,samples.stream().mapToLong(Long::longValue).average().orElseThrow()/1e6,
                samples.get(samples.size()*95/100)/1e6,samples.getLast()/1e6,samples.stream().filter(t->t>50000000).count(),
                (now-wall)/1e9,chunks,peak,bytes,updates,watchers,active,tickets,clears);
            if(peak>8 || active>64 || tickets>256 || frame==lastStatic && (watchers!=count || updates==0 || chunks<(count-1)*49))
                throw new AssertionError("Camera budget or delivery");
            if(frame==(lastStatic+400)){
                if(clears!=count || active+watchers+tickets!=0 || !((Map<?,?>)field("views")).isEmpty())throw new AssertionError("Camera leak");
                System.out.println("STUDIO_LOAD_OK");
                frame++;
            }
        }
    }
}
