package dev.abros.rivet.client;

import dev.abros.rivet.core.map.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Two separate launches in a disposable profile. The seeded terrain is outside server view distance. */
@EventBusSubscriber(modid="rivet",value=Dist.CLIENT)
public final class MapRejoinHarness {
    private static final String MODE=System.getenv("RIVET_MAP_REJOIN");
    private static boolean connecting,started,done;
    private static WorldMapScreen map;
    private static long start;
    private static int best,frames,zoomTicks;
    private static boolean mini;
    private static Object minimapField(String name){
        try{
            var f=Minimap.class.getDeclaredField(name);f.setAccessible(true);return f.get(null);
        }catch(ReflectiveOperationException failure){throw new AssertionError(failure);}
    }
    @SuppressWarnings("unchecked")
    private static MapRegionTextures.Texture uploaded(MapRegionTextures.Key key){
        try{
            var f=MapRegionTextures.class.getDeclaredField("textures");f.setAccessible(true);
            return ((java.util.Map<MapRegionTextures.Key,MapRegionTextures.Texture>)f.get(null)).get(key);
        }catch(ReflectiveOperationException failure){throw new AssertionError(failure);}
    }
    private static final int X=-10048,Z=10048,N=32;
    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event){
        if(MODE==null||done)return;
        var mc=Minecraft.getInstance();
        if(!connecting&&mc.screen instanceof TitleScreen){
            var address=System.getenv("RIVET_MAP_REJOIN_ADDRESS");
            connecting=true;mc.options.pauseOnLostFocus=false;
            ConnectScreen.startConnecting(mc.screen,mc,ServerAddress.parseString(address),new ServerData("Rejoin",address,ServerData.Type.OTHER),false,null);
        }
        if(!WorldMapClient.ready()||!WorldMapClient.markersReady()||mc.level==null)return;
        var layer=MapLayer.surface(mc.level.dimension().location().toString());
        if(mc.level.getChunkSource().getChunk(X,Z,net.minecraft.world.level.chunk.status.ChunkStatus.FULL,false)!=null)throw new AssertionError("Unexpected server terrain");
        if(!started){
            if(mc.screen!=null)return;
            started=true;start=System.nanoTime();
            if("seed".equals(MODE)){
                var repo=WorldMapClient.ownRepository();
                var origin=mc.player.chunkPosition();
                java.util.concurrent.CompletableFuture.runAsync(()->{
                    var tile=new MapTile();
                    for(int i=0;i<256;i++)tile.set(i%16,i/16,0xff55aa33,64);
                    try{
                        repo.write(layer,origin.x+8,origin.z,tile);
                        for(int i=0;i<N*N;i++)repo.write(layer,X+i%N,Z+i/N,tile);}
                    catch(Exception failure){throw new RuntimeException(failure);}
                }).whenComplete((unused,error)->mc.execute(()->{if(error!=null)throw new AssertionError(error);finish();}));
                return;
            }
            map=new WorldMapScreen(null);mc.setScreen(map);
            map.view.center(X*16+N*8,Z*16+N*8);map.view.zoomAt(-100,0,0,0,0);
        }
        if(mini){
            if(++zoomTicks<=24){
                MapSettings.INSTANCE.zoom=zoomTicks%2==0?.25f:2f;Minimap.invalidate();return;
            }
            var origin=mc.player.chunkPosition();
            if(mc.level.getChunkSource().getChunk(origin.x+8,origin.z,net.minecraft.world.level.chunk.status.ChunkStatus.FULL,false)!=null)
                throw new AssertionError("Minimap target inside view distance");
            var area=(Minimap.Area)minimapField("displayed");
            var colors=(int[])minimapField("displayedColors");
            if(area!=null && area.sample(colors,(origin.x+8)*16+8,origin.z*16+8)!=0){
                System.out.println("RIVET_MINIMAP_REJOIN_OK");finish();
            }else if(zoomTicks>400)throw new AssertionError("Minimap did not recover explored tile");
            return;
        }
        if(map==null)return;
        if(++frames<=24){map.view.zoomAt(frames%2==0?-100:9,0,0,0,0);return;}
        int detail=MapDetail.level(map.view.zoom(),mc.getWindow().getGuiScale()),side=4<<detail;
        int count=0;
        for(int z=Z;z<Z+N;z+=side)for(int x=X;x<X+N;x+=side){
            var key=new MapRegionTextures.Key(layer,Math.floorDiv(x,side),Math.floorDiv(z,side),detail);
            var page=uploaded(key);
            if(page==null)continue;
            var pixels=page.texture().getPixels();
            for(int j=z;j<Math.min(z+side,Z+N);j++)for(int i=x;i<Math.min(x+side,X+N);i++)
                if(pixels.getPixelRGBA(Math.floorMod(i,side)*(16>>detail),Math.floorMod(j,side)*(16>>detail))!=0)count++;
        }
        if(count>best){best=count;System.out.println("MAP_REJOIN_PROGRESS "+count+" ms="+(System.nanoTime()-start)/1000000);}
        if(count==N*N){mini=true;mc.setScreen(null);MapSettings.INSTANCE.enabled=true;}
        else if(System.nanoTime()-start>60000000000L)throw new AssertionError("Terrain stalled at "+count);
    }
    private static void finish(){done=true;System.out.println("RIVET_MAP_REJOIN_OK "+MODE);Minecraft.getInstance().stop();}
}
