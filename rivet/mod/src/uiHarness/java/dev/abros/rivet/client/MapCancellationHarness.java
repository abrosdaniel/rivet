package dev.abros.rivet.client;

import com.google.gson.*;
import dev.abros.rivet.core.map.*;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Holds the real colour worker, queues64 actual tiles, resets and checks fresh work still completes. */
@EventBusSubscriber(modid="rivet",value=Dist.CLIENT)
public final class MapCancellationHarness {
    private static final String ADDRESS=System.getenv("RIVET_MAP_CANCEL_ADDRESS"),OUTPUT=System.getenv("RIVET_MAP_CANCEL_OUTPUT");
    private static final String DIM="rivet:cancel-fixture";
    private static final CountDownLatch held=new CountDownLatch(1),release=new CountDownLatch(1);
    private static final com.sun.management.ThreadMXBean threads=(com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
    private static final JsonObject result=new JsonObject();
    private static int phase=-1,ticks;private static long deadline,workerId,allocated,cpu,started;
    private static volatile boolean done;
    private static ThreadPoolExecutor worker;
    private static Map<WorldMapClient.TileKey,MapTile> tiles;
    private static long queuedBytes;
    private static Object field(Class<?> owner,String name)throws Exception{var f=owner.getDeclaredField(name);f.setAccessible(true);return f.get(null);}
    private static void check(boolean value,String message){if(!value)throw new IllegalStateException(message);}

    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event){
        if(ADDRESS==null||OUTPUT==null||done)return;
        var mc=Minecraft.getInstance();
        try{
            if(phase==-1){
                if(!(mc.screen instanceof TitleScreen))return;
                deadline=System.currentTimeMillis()+60000;phase=0;
                ConnectScreen.startConnecting(mc.screen,mc,ServerAddress.parseString(ADDRESS),new ServerData("Derived map cancellation",ADDRESS,ServerData.Type.OTHER),false,null);return;
            }
            if(System.currentTimeMillis()>deadline)throw new IllegalStateException("Map cancellation timeout phase="+phase);
            if(!WorldMapClient.ready())return;
            if(phase==0){
                if(++ticks<60)return;
                mc.setScreen(new QuietScreen());threads.setThreadAllocatedMemoryEnabled(true);threads.setThreadCpuTimeEnabled(true);
                worker=(ThreadPoolExecutor)field(MapTerrainCache.class,"WORKER");
                tiles=(Map<WorldMapClient.TileKey,MapTile>)field(WorldMapClient.class,"tiles");
                Minimap.reset();MapRegionTextures.reset();MapMobIcons.clear();MapTerrainCache.reset();
                phase=10;return;
            }
            if(phase==10){
                // Reset invalidates previews immediately, but their I/O owners keep
                // reservations until the real pending work and callbacks finish.
                if(MapDerivedMemory.used()!=0||worker.getActiveCount()!=0||!worker.getQueue().isEmpty())return;
                check(MapTerrainCache.work(()->{workerId=Thread.currentThread().threadId();held.countDown();try{release.await(15,TimeUnit.SECONDS);}catch(InterruptedException ex){Thread.currentThread().interrupt();}}),"Unable to hold colour worker");
                phase=1;return;
            }
            if(phase==1){
                if(held.getCount()!=0)return;
                check(MapDerivedMemory.used()==0,"Previous map work retained memory at quiet barrier: "+MapDerivedMemory.used());
                uploadFailureContract();
                for(int z=-1;z<8;z++)for(int x=-1;x<8;x++){
                    var tile=new MapTile();for(int pz=0;pz<16;pz++)for(int px=0;px<16;px++)tile.set(px,pz,0xff336699,70+px+pz);
                    tiles.put(new WorldMapClient.TileKey(DIM,x,z),tile);
                }
                var quota=(MapMemoryBudget)field(MapDerivedMemory.class,"MEMORY");
                var pressure=quota.reserve(quota.limit());check(pressure!=null,"Cannot exhaust empty map quota");
                var first=new WorldMapClient.TileKey(DIM,0,0);
                check(MapTerrainCache.image(first)==null&&worker.getQueue().isEmpty(),"Exhausted quota admitted derived tile work");
                check(tiles.get(first).color(0,0)!=0,"Derived exhaustion discarded source exploration");pressure.close();
                for(int z=0;z<8;z++)for(int x=0;x<8;x++)MapTerrainCache.image(new WorldMapClient.TileKey(DIM,x,z));
                check(worker.getQueue().size()==64,"Expected64 queued real tile jobs, got "+worker.getQueue().size());
                queuedBytes=MapDerivedMemory.used();check(queuedBytes>=64*(1364+9984),"Queued snapshots are not fully charged: "+queuedBytes);
                allocated=threads.getThreadAllocatedBytes(workerId);cpu=threads.getThreadCpuTime(workerId);
                MapTerrainCache.reset();check(MapDerivedMemory.used()==queuedBytes,"Reset released buffers still owned by queued jobs");started=System.nanoTime();release.countDown();phase=2;return;
            }
            if(phase==2){
                if(worker.getActiveCount()!=0||!worker.getQueue().isEmpty())return;
                if(MapDerivedMemory.used()!=0)return; // cancellation cleanup returns to the render thread
                result.addProperty("queuedTiles",64);result.addProperty("queuedBytes",queuedBytes);result.addProperty("quotaBytes",MapDerivedMemory.limit());result.addProperty("workerAllocatedBytes",threads.getThreadAllocatedBytes(workerId)-allocated);
                result.addProperty("workerCpuMs",(threads.getThreadCpuTime(workerId)-cpu)/1e6);
                result.addProperty("observedDrainMs",(System.nanoTime()-started)/1e6);
                check(((Map<?,?>)field(MapTerrainCache.class,"images")).isEmpty(),"Stale colour result was applied");
                check(((Set<?>)field(MapTerrainCache.class,"pending")).isEmpty(),"Stale pending entries survived reset");
                MapTerrainCache.image(new WorldMapClient.TileKey(DIM,0,0));phase=3;return;
            }
            if(phase==3){
                var image=MapTerrainCache.image(new WorldMapClient.TileKey(DIM,0,0));if(image==null)return;
                check(image.levels()[0][0]!=0,"Fresh colour work did not render pixels");
                var shared=image.retain();MapTerrainCache.reset();check(MapDerivedMemory.used()==1364,"Worker lease did not retain exactly one colour pyramid");
                var quota=(MapMemoryBudget)field(MapDerivedMemory.class,"MEMORY");var pressure=quota.reserve(quota.limit()-1364);
                check(pressure!=null&&quota.reserve(1)==null,"Shared buffers exceeded map quota");
                shared.close();check(quota.used()==quota.limit()-1364,"Last shared consumer did not release memory");pressure.close();
                check(quota.used()==0,"Quota not recovered after cancellation and eviction");
                result.addProperty("quotaExhaustion",true);result.addProperty("sharedLease",true);result.addProperty("uploadFailure",true);
                var current=Class.forName("dev.abros.rivet.client.MapTerrainCache").getDeclaredMethods();
                result.addProperty("earlyCancellation",Arrays.stream(current).anyMatch(m->m.getName().equals("derived")));
                phase=4;return;
            }
            if(phase==4&&MinimapUploadChecks.tick(result)){
                Files.writeString(Path.of(OUTPUT),new GsonBuilder().setPrettyPrinting().create().toJson(result));
                cleanup();System.out.println("RIVET_MAP_CANCEL_OK "+result);mc.stop();
            }
        }catch(Throwable failure){cleanup();System.out.println("RIVET_MAP_CANCEL_FAILED");failure.printStackTrace();mc.stop();}
    }
    private static void uploadFailureContract(){
        var mc=Minecraft.getInstance();var id=net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("rivet","map/quota-fixture");
        for(boolean replace:new boolean[]{false,true}){
            net.minecraft.client.renderer.texture.DynamicTexture previous=null;
            if(replace){previous=new net.minecraft.client.renderer.texture.DynamicTexture(new com.mojang.blaze3d.platform.NativeImage(8,8,false));mc.getTextureManager().register(id,previous);}
            var pixels=new com.mojang.blaze3d.platform.NativeImage(8,8,false);var textureId=new int[]{0};
            try(var state=new MapPortraitState()){
                try{MapTextureUpload.install(id,previous,pixels,value->{textureId[0]=value.getId();throw new IllegalStateException("fixture upload failure");});throw new AssertionError("Upload fault was swallowed");}
                catch(IllegalStateException expected){check(expected.getMessage().equals("fixture upload failure"),"Unexpected upload failure");}
            }
            check(textureId[0]!=0&&!org.lwjgl.opengl.GL11.glIsTexture(textureId[0]),"Failed upload retained GPU texture");
            try{pixels.getPixelRGBA(0,0);throw new AssertionError("Failed upload retained native pixels");}catch(IllegalStateException expected){}
        }
    }
    private static void cleanup(){done=true;release.countDown();if(tiles!=null)tiles.keySet().removeIf(k->k.dimension().equals(DIM));Minimap.reset();MapTerrainCache.reset();}
    private static final class QuietScreen extends Screen {
        QuietScreen(){super(Component.literal("Map queue check"));}
        @Override public void render(GuiGraphics g,int mx,int my,float delta){g.fill(0,0,width,height,0xff24292e);}
    }
}
