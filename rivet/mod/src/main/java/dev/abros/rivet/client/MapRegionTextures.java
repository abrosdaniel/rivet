package dev.abros.rivet.client;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import java.util.*;

/** Fixed-size texture pages cover progressively larger world regions at overview scales. */
final class MapRegionTextures {
    record Key(String dimension,int x,int z,int level,int band){
        Key(String dimension,int x,int z,int level){this(dimension,x,z,level,dev.abros.rivet.core.map.MapLayer.SURFACE);}
        Key(dev.abros.rivet.core.map.MapLayer layer,int x,int z,int level){this(layer.dimension(),x,z,level,layer.band());}
        dev.abros.rivet.core.map.MapLayer layer(){return new dev.abros.rivet.core.map.MapLayer(dimension,band);}
        Key(String dimension,int x,int z){this(dimension,x,z,0);}
        Key{if(level<0||level>4)throw new IllegalArgumentException("Invalid region level");}
        int chunks(){return 4<<level;}
        int blocks(){return 64<<level;}
    }
    record Texture(ResourceLocation id,DynamicTexture texture,int level,long signature,boolean complete){}
    private record Prepared(NativeImage image,int level,long signature,boolean complete,long styleEpoch,dev.abros.rivet.core.map.MapMemoryBudget.Lease[] memory) implements AutoCloseable {
        @Override public void close(){try{image.close();}finally{MapDerivedMemory.close(memory);}}
    }
    private static Key activeKey;
    private static final Map<Key,Texture> textures=new LinkedHashMap<>(128,.75f,true);
    private static final Map<Key,Prepared> prepared=new LinkedHashMap<>();
    private static final Map<Key,dev.abros.rivet.core.map.MapMemoryBudget.Lease[]> textureMemory=new HashMap<>();
    static boolean evictDerived(boolean includeVisible,Object protectedKey){
        var key=textures.keySet().stream().filter(k->!k.equals(protectedKey)&&!k.equals(activeKey)&&(includeVisible||!visible.contains(k))).findFirst().orElse(null);
        if(key==null)return false;releaseTexture(key);checked.remove(key);saved.remove(key);saveRetry.remove(key);previewReads.remove(key);return true;
    }
    private static void releaseTexture(Key key){var removed=textures.remove(key);try{if(removed!=null)Minecraft.getInstance().getTextureManager().release(removed.id());}finally{var memory=textureMemory.remove(key);if(memory!=null)MapDerivedMemory.close(memory);}}
    private static void putPrepared(Key key,Prepared value){var old=prepared.put(key,value);if(old!=null)old.close();while(prepared.size()>512){var oldest=prepared.keySet().iterator().next();prepared.remove(oldest).close();checked.remove(oldest);previewReads.remove(oldest);}}

    private static final Map<Key,Long> checked=new HashMap<>();
    // Empty pages have no texture to cache. Revisit them only when exploration changes.
    private static final Map<Key,Long> empty=new LinkedHashMap<>(128,.75f,true);
    private static final Map<Key,Long> saved=new HashMap<>(),saveRetry=new HashMap<>();
    private static final Set<Key> pending=new HashSet<>();
    private static final Map<Key,Long> invalidated=new HashMap<>();
    private static long invalidation;
    /** An in-flight page must not publish pixels sampled before a block/edge change. */
    static void changed(WorldMapClient.TileKey tile){
        for(int level=0;level<=4;level++){
            int chunks=4<<level;var key=new Key(tile.layer(),Math.floorDiv(tile.x(),chunks),Math.floorDiv(tile.z(),chunks),level);
            checked.remove(key);
            var ready=prepared.get(key);
            if(ready!=null&&ready.signature()!=Long.MIN_VALUE){prepared.remove(key);ready.close();}
            if(pending.contains(key))invalidated.put(key,++invalidation);
        }
    }
    private static final Set<Key> previewReads=new LinkedHashSet<>(),previewPending=new HashSet<>();
    private static volatile long generation;
    private static long scanStart;
    private static int scans;
    private static final Set<Key> scanQueue=new LinkedHashSet<>();
    private static Set<Key> visible=Set.of();
    private static final MapCoverage coverage=new MapCoverage();
    private static int textureLimit=2048;
    /** Geometric coverage is independent of the asynchronously loaded exploration index. */
    static Set<Key> viewKeys(dev.abros.rivet.core.map.MapLayer layer,dev.abros.rivet.core.map.MapViewport view,int width,int height,double scale){
        int level=dev.abros.rivet.core.map.MapDetail.level(view.zoom(),scale),blocks=64<<level;
        int minX=(int)Math.floor(view.worldX(0,width/2d)/blocks),maxX=(int)Math.floor(view.worldX(width,width/2d)/blocks);
        int minZ=(int)Math.floor(view.worldZ(0,height/2d)/blocks),maxZ=(int)Math.floor(view.worldZ(height,height/2d)/blocks);
        var keys=new LinkedHashSet<Key>();
        for(int z=minZ;z<=maxZ;z++)for(int x=minX;x<=maxX;x++)keys.add(new Key(layer,x,z,level));
        return keys;
    }
    private static Set<Key> coverage(Set<Key> keys){return coverage.get(keys);}
    /** Read a view in one IO job and publish its saved pixels together, ahead of terrain work. */
    static void warm(Set<Key> keys){
        var repo=WorldMapClient.ownRepository();if(repo==null)return;
        int capacity=Math.min(64,512-prepared.size()-previewPending.size());if(capacity<=0)return;
        var missing=new LinkedHashMap<Key,dev.abros.rivet.core.map.MapMemoryBudget.Lease[]>();
        for(var key:coverage(keys)){
            if(textures.containsKey(key)||prepared.containsKey(key)||previewReads.contains(key))continue;
            var memory=MapDerivedMemory.reserve(key,16384,16384);if(memory==null)break;missing.put(key,memory);if(missing.size()>=capacity)break;
        }
        if(missing.isEmpty())return;long owner=generation;
        if(!WorldMapClient.previewIo(()->{
            var read=new LinkedHashMap<Key,Prepared>();boolean posted=false;
            try{
            for(var entry:missing.entrySet()){
                var key=entry.getKey();var memory=entry.getValue();NativeImage image=null;boolean retained=false;
                try{
                    if(owner!=generation)continue;
                    var pixels=repo.previews().read(key.layer(),key.x(),key.z(),key.level()).orElse(null);if(pixels==null)continue;
                    image=new NativeImage(64,64,false);for(int z=0;z<64;z++)for(int x=0;x<64;x++)image.setPixelRGBA(x,z,pixels[z*64+x]);
                    read.put(key,new Prepared(image,key.level(),Long.MIN_VALUE,false,MapTerrainCache.styleEpoch(),memory));retained=true;
                }catch(java.io.IOException ignored){}
                finally{if(!retained){if(image!=null)image.close();MapDerivedMemory.close(memory);}}
            }
            Minecraft.getInstance().execute(()->{
                if(owner!=generation){read.values().forEach(Prepared::close);return;}
                previewPending.removeAll(missing.keySet());
                for(var entry:read.entrySet()){
                    var key=entry.getKey();var value=entry.getValue();
                    if(textures.containsKey(key)||prepared.containsKey(key)){value.close();continue;}putPrepared(key,value);
                }
            });posted=true;
            }finally{if(!posted){read.values().forEach(Prepared::close);missing.values().forEach(MapDerivedMemory::close);Minecraft.getInstance().execute(()->{if(owner==generation){previewPending.removeAll(missing.keySet());previewReads.removeAll(missing.keySet());}});}}
        })){missing.values().forEach(MapDerivedMemory::close);return;}
        previewReads.addAll(missing.keySet());previewPending.addAll(missing.keySet());
        while(previewReads.size()>8192){var oldest=previewReads.iterator().next();previewReads.remove(oldest);}
    }
    static boolean restored(Set<Key> keys){
        for(var key:coverage(keys)){
            if(!textures.containsKey(key)&&!prepared.containsKey(key)&&!previewReads.contains(key))return false;
            if(previewPending.contains(key))return false;
            var ready=prepared.get(key);if(ready!=null&&ready.signature()==Long.MIN_VALUE)return false;
        }
        return true;
    }
    static void prepareView(Set<Key> keys){
        scanStart=System.nanoTime();scans=0;
        visible=coverage(keys);
        scanQueue.retainAll(keys);
        // Retain a full high-resolution viewport; a 4K view can exceed 2048 small pages.
        textureLimit=Math.clamp(visible.size()+256,2048,8192);
        warm(keys);
        for(var queued:List.copyOf(scanQueue)){texture(queued,queued.level(),true);if(scans>=8||System.nanoTime()-scanStart>=2_000_000)break;}
        for(var key:coverage(keys))if((keys.contains(key)&&previewReads.contains(key))||textures.containsKey(key)||prepared.containsKey(key))texture(key,key.level(),keys.contains(key)||scanQueue.contains(key));
    }
    private static boolean preview(Key key){
        var repo=WorldMapClient.ownRepository();if(repo==null||previewReads.contains(key))return previewPending.contains(key);
        var memory=MapDerivedMemory.reserve(key,16384,16384);if(memory==null)return false;long owner=generation;
        if(!WorldMapClient.previewIo(()->{
            boolean posted=false;try{
            int[] pixels=null;try{if(owner==generation)pixels=repo.previews().read(key.layer(),key.x(),key.z(),key.level()).orElse(null);}catch(java.io.IOException ignored){}
            int[] read=pixels;Minecraft.getInstance().execute(()->{
                boolean retained=false;NativeImage image=null;
                try{
                    if(owner!=generation)return;previewPending.remove(key);
                    if(read==null||textures.containsKey(key)||prepared.containsKey(key))return;
                    image=new NativeImage(64,64,false);for(int z=0;z<64;z++)for(int x=0;x<64;x++)image.setPixelRGBA(x,z,read[z*64+x]);
                    putPrepared(key,new Prepared(image,key.level(),Long.MIN_VALUE,false,MapTerrainCache.styleEpoch(),memory));retained=true;
                }finally{if(!retained){if(image!=null)image.close();MapDerivedMemory.close(memory);}}
            });posted=true;
            }finally{if(!posted){MapDerivedMemory.close(memory);Minecraft.getInstance().execute(()->{if(owner==generation){previewPending.remove(key);previewReads.remove(key);}});}}
        })){MapDerivedMemory.close(memory);return false;}
        previewReads.add(key);previewPending.add(key);while(previewReads.size()>8192){var oldest=previewReads.iterator().next();previewReads.remove(oldest);}return true;
    }
    private static void persist(Key key,Texture texture){
        var repo=WorldMapClient.ownRepository();if(repo==null||!texture.complete()||Objects.equals(saved.get(key),texture.signature())||System.currentTimeMillis()<saveRetry.getOrDefault(key,0L))return;
        var memory=MapDerivedMemory.reserve(key,16384);if(memory==null)return;
        int[] pixels;
        try{var image=texture.texture().getPixels();pixels=new int[4096];for(int z=0;z<64;z++)for(int x=0;x<64;x++)pixels[z*64+x]=image.getPixelRGBA(x,z);}
        catch(RuntimeException|Error failure){MapDerivedMemory.close(memory);throw failure;}
        long owner=generation,signature=texture.signature();
        if(WorldMapClient.previewIo(()->{
            try{repo.previews().writePyramid(key.layer(),key.x(),key.z(),key.level(),pixels);}
            catch(java.io.IOException failure){Minecraft.getInstance().execute(()->{
                if(owner!=generation||!Objects.equals(saved.get(key),signature))return;
                saved.remove(key);saveRetry.put(key,System.currentTimeMillis()+5000);
                com.mojang.logging.LogUtils.getLogger().warn("Could not save map preview; will retry",failure);
            });}finally{MapDerivedMemory.close(memory);}
        }))saved.put(key,signature);else MapDerivedMemory.close(memory);
    }
    static Texture texture(Key key,int level){return texture(key,level,true);}
    private static Texture texture(Key key,int level,boolean compose){var previous=activeKey;activeKey=key;try{return resolve(key,level,compose);}finally{activeKey=previous;}}
    private static Texture resolve(Key key,int level,boolean compose){
        if(key.level()!=level)throw new IllegalArgumentException("Region level mismatch");
        var existing=textures.get(key);var ready=prepared.get(key);
        if(existing==null&&ready==null&&preview(key)){scanQueue.remove(key);return null;}
        // Disk previews intentionally show the previous view until fresh terrain is composed.
        if(ready!=null&&ready.signature()!=Long.MIN_VALUE&&ready.styleEpoch()!=MapTerrainCache.styleEpoch()){prepared.remove(key);ready.close();checked.remove(key);ready=null;}
        if(ready!=null&&MapTerrainCache.uploadAllowed()){
            prepared.remove(key);
            if(existing!=null&&existing.level()!=ready.level()){releaseTexture(key);existing=null;}
            long uploadStarted=dev.abros.rivet.core.PerformanceMetrics.start();
            try{
                var id=existing==null?ResourceLocation.fromNamespaceAndPath("rivet","map/region/"+UUID.randomUUID()):existing.id();
                var dynamic=MapTextureUpload.install(id,existing==null?null:existing.texture(),ready.image(),value->{value.setFilter(false,false);clamp(value);});
                existing=new Texture(id,dynamic,ready.level(),ready.signature(),ready.complete());
            }catch(RuntimeException|Error failure){
                try{releaseTexture(key);}finally{ready.close();checked.remove(key);previewReads.remove(key);}throw failure;
            }finally{MapTerrainCache.uploaded();}
            dev.abros.rivet.core.PerformanceMetrics.end("client.map.upload",uploadStarted);
            textures.put(key,existing);var oldMemory=textureMemory.put(key,ready.memory());if(oldMemory!=null)MapDerivedMemory.close(oldMemory);persist(key,existing);
    while(textures.size()>textureLimit){var oldest=textures.keySet().stream().filter(k->!visible.contains(k)).findFirst().orElseGet(()->textures.keySet().iterator().next());releaseTexture(oldest);checked.remove(oldest);saved.remove(oldest);saveRetry.remove(oldest);}
        }
        if(existing!=null)persist(key,existing);
        if(!compose||pending.contains(key)||prepared.containsKey(key)||!WorldMapClient.indexAreaReady(key.layer(),key.x()*key.chunks()-1,(key.x()+1)*key.chunks()-1,key.z()*key.chunks()-1,(key.z()+1)*key.chunks()-1)){scanQueue.remove(key);return existing;}
        long stamp=MapTerrainCache.stateRevision()+WorldMapClient.terrainIndexRevision();
        if(existing==null&&Objects.equals(empty.get(key),WorldMapClient.terrainIndexRevision())){scanQueue.remove(key);return null;}
        if(existing!=null&&Objects.equals(checked.get(key),stamp)){scanQueue.remove(key);return existing;}
        // Bound source validation as well as uploads; overview pages span thousands of chunks.
        if(scanQueue.size()>=1024&&!scanQueue.contains(key))return existing;
        scanQueue.add(key);
        if(!scanQueue.iterator().next().equals(key)||!MapTerrainCache.canWork()||scans>=8||(scans>0&&System.nanoTime()-scanStart>=2_000_000))return existing;
        scanQueue.remove(key);scans++;
        int chunks=key.chunks();
        var images=new MapTerrainCache.Image[chunks*chunks];boolean retained=false;
        try{
        long signature=level;boolean any=false,complete=true;
        for(int z=0;z<chunks;z++)for(int x=0;x<chunks;x++){
            var tileKey=new WorldMapClient.TileKey(key.layer(),key.x()*chunks+x,key.z()*chunks+z);
            var image=MapTerrainCache.image(tileKey,level);images[z*chunks+x]=image==null?null:image.retain();
            if(image==null&&WorldMapClient.explored(tileKey)||MapTerrainCache.waiting(tileKey))complete=false;
            signature=signature*31+(image==null?0:image.revision());any|=image!=null;
        }
        if(!any){
            if(complete){empty.put(key,WorldMapClient.terrainIndexRevision());while(empty.size()>8192)empty.remove(empty.keySet().iterator().next());}
            return existing;
        }
        empty.remove(key);
        // Merge each new batch into the last pixels. Only complete pages are persisted.
        if(existing!=null&&existing.signature()==signature&&existing.level()==level){if(complete){checked.put(key,stamp);if(!existing.complete()){existing=new Texture(existing.id(),existing.texture(),existing.level(),existing.signature(),true);textures.put(key,existing);persist(key,existing);}}return existing;}
        if(!MapTerrainCache.canWork())return existing;
        var memory=MapDerivedMemory.reserve(key,16384,16384);if(memory==null)return existing;
        // Missing source pages during a disk/cache refill must not erase already drawn terrain.
        int[] previous;
        try{previous=new int[64*64];if(existing!=null){var pixels=existing.texture().getPixels();for(int z=0;z<64;z++)for(int x=0;x<64;x++)previous[z*64+x]=pixels.getPixelRGBA(x,z);}}
        catch(RuntimeException|Error failure){MapDerivedMemory.close(memory);throw failure;}
        long owner=generation,targetSignature=signature,styleEpoch=MapTerrainCache.styleEpoch(),invalidationStamp=invalidated.getOrDefault(key,0L);boolean targetComplete=complete;pending.add(key);
        Runnable cancelled=()->{MapDerivedMemory.close(memory);MapTerrainCache.closeImages(Arrays.asList(images));if(generation==owner){pending.remove(key);checked.remove(key);}};
        if(!MapTerrainCache.derived(()->generation==owner&&styleEpoch==MapTerrainCache.styleEpoch(),()->{
            int tileSide=16>>level,side=64;var image=new NativeImage(side,side,false);
            boolean posted=false;
            try{
            for(int z=0;z<side;z++)for(int x=0;x<side;x++){
                var source=images[z/tileSide*chunks+x/tileSide];int color=source==null?0:source.levels()[level][z%tileSide*tileSide+x%tileSide];
                image.setPixelRGBA(x,z,source==null?previous[z*64+x]:color&0xff00ff00|(color&255)<<16|(color>>>16&255));
            }
            Minecraft.getInstance().execute(()->{if(generation!=owner){image.close();MapDerivedMemory.close(memory);return;}pending.remove(key);long currentInvalidation=invalidated.getOrDefault(key,0L);invalidated.remove(key);if(invalidationStamp!=currentInvalidation||styleEpoch!=MapTerrainCache.styleEpoch()){image.close();MapDerivedMemory.close(memory);checked.remove(key);return;}putPrepared(key,new Prepared(image,level,targetSignature,targetComplete,styleEpoch,memory));});
            posted=true;
            }finally{MapTerrainCache.closeImages(Arrays.asList(images));if(!posted){image.close();MapDerivedMemory.close(memory);}}
        },cancelled)){cancelled.run();}else{retained=true;if(complete)checked.put(key,stamp);else checked.remove(key);}
        return existing;
        }finally{if(!retained)MapTerrainCache.closeImages(Arrays.asList(images));}
    }
    private static void clamp(DynamicTexture texture){texture.bind();com.mojang.blaze3d.platform.GlStateManager._texParameter(3553,10242,33071);com.mojang.blaze3d.platform.GlStateManager._texParameter(3553,10243,33071);}
    static boolean fallback(net.minecraft.client.gui.GuiGraphics g,Key key,float left,float top,float right,float bottom){
        for(int level=key.level()+1;level<=4;level++){
            int scale=1<<(level-key.level());var parent=textures.get(new Key(key.layer(),Math.floorDiv(key.x(),scale),Math.floorDiv(key.z(),scale),level));
            if(parent==null)continue;
            float u=Math.floorMod(key.x(),scale)/(float)scale,v=Math.floorMod(key.z(),scale)/(float)scale;
            draw(g,parent,left,top,right,bottom,u,v,u+1f/scale,v+1f/scale);return true;
        }
        for(int level=key.level()-1;level>=0;level--){
            int scale=1<<(key.level()-level);boolean any=false;
            for(int z=0;z<scale;z++)for(int x=0;x<scale;x++){
                var child=textures.get(new Key(key.layer(),key.x()*scale+x,key.z()*scale+z,level));if(child==null)continue;any=true;
                draw(g,child,left+(right-left)*x/scale,top+(bottom-top)*z/scale,left+(right-left)*(x+1)/scale,top+(bottom-top)*(z+1)/scale);
            }
            if(any)return true;
        }
        return false;
    }
    static void draw(net.minecraft.client.gui.GuiGraphics g,Texture texture,float left,float top,float right,float bottom){
        draw(g,texture,left,top,right,bottom,0,0,1,1);
    }
    private static void draw(net.minecraft.client.gui.GuiGraphics g,Texture texture,float left,float top,float right,float bottom,float u0,float v0,float u1,float v1){
        g.flush();com.mojang.blaze3d.systems.RenderSystem.setShaderColor(1,1,1,1);com.mojang.blaze3d.systems.RenderSystem.setShaderTexture(0,texture.id());com.mojang.blaze3d.systems.RenderSystem.setShader(net.minecraft.client.renderer.GameRenderer::getPositionTexShader);com.mojang.blaze3d.systems.RenderSystem.enableBlend();com.mojang.blaze3d.systems.RenderSystem.defaultBlendFunc();
        var matrix=g.pose().last().pose();var vertices=com.mojang.blaze3d.vertex.Tesselator.getInstance().begin(com.mojang.blaze3d.vertex.VertexFormat.Mode.QUADS,com.mojang.blaze3d.vertex.DefaultVertexFormat.POSITION_TEX);
        vertices.addVertex(matrix,left,top,0).setUv(u0,v0);vertices.addVertex(matrix,left,bottom,0).setUv(u0,v1);vertices.addVertex(matrix,right,bottom,0).setUv(u1,v1);vertices.addVertex(matrix,right,top,0).setUv(u1,v0);com.mojang.blaze3d.vertex.BufferUploader.drawWithShader(vertices.buildOrThrow());com.mojang.blaze3d.systems.RenderSystem.disableBlend();
    }
    static void reset(){generation++;invalidated.clear();empty.clear();scanQueue.clear();visible=Set.of();coverage.clear();textureLimit=2048;for(var key:List.copyOf(textures.keySet()))releaseTexture(key);for(var image:prepared.values())image.close();prepared.clear();pending.clear();checked.clear();saved.clear();saveRetry.clear();previewReads.clear();previewPending.clear();}
    private MapRegionTextures(){}
}
