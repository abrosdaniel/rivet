package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.abros.rivet.core.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Connection-scoped, bounded texture cache. Decoding never touches GL or game state. */
final class StudioTextures {
    private static final Map<StudioAsset,ResourceLocation> textures=new LinkedHashMap<>();
    private static final Map<StudioAsset,StudioPcm> audio=new LinkedHashMap<>();
    static StudioPcm samples(StudioAsset asset){return audio.get(asset);}
    private static final Map<String,Batch> batches=new HashMap<>();
    private static final class Part {
        final StudioAsset image;
        final byte[] bytes;
        int offset;
        Part(StudioAsset image){this.image=image;bytes=new byte[image.size()];}
    }
    private static final class Batch {
        final Map<String,Part> missing;
        final Consumer<Boolean> complete;
        long expires=ClientStudio.now()+14000;
        Batch(Map<String,Part> missing,Consumer<Boolean> complete){
            this.missing=missing;
            this.complete=complete;
        }
    }
    private static Set<StudioAsset> pinned=Set.of();
    private static int parts;
    static int parts(){return parts;}
    static void reset(){
        parts=0;StudioSkyShader.reset();
        batches.clear();pinned=Set.of();
        textures.values().forEach(id->Minecraft.getInstance().getTextureManager().release(id));
        textures.clear();audio.clear();
    }
    static void tick(){
        for(var ticket:List.copyOf(batches.keySet())){
            var batch=batches.get(ticket);
            if(batch!=null && ClientStudio.now()>batch.expires)finish(ticket,batch,false);
        }
        if(batches.isEmpty() && ClientStudio.active()==null)pinned=Set.of();
    }
    static boolean ready(StudioAsset image){return image.program()?StudioSkyShader.ready(image):image.audio()?audio.containsKey(image):textures.containsKey(image);}
    static Set<String> expect(String ticket,List<StudioAsset> manifest,boolean live,Consumer<Boolean> complete){
        var missing=new HashMap<String,Part>();
        long total=0,pixels=0;
        if(manifest.size()>StudioAsset.MAX_FILES || batches.size()>=2 || batches.containsKey(ticket)){
            complete.accept(false);return Set.of();
        }
        for(var image:manifest){
            total+=image.size();pixels+=(long)image.width()*image.height();
            if(total>StudioAsset.TOTAL_BYTES || pixels>StudioAsset.MAX_PIXELS){complete.accept(false);return Set.of();}
            if(!ready(image))missing.put(image.hash(),new Part(image));
        }
        if(live)pinned=Set.copyOf(manifest);
        if(missing.isEmpty())complete.accept(true);
        else batches.put(ticket,new Batch(missing,complete));
        return Set.copyOf(missing.keySet());
    }
    private static StudioCache cache(){
        var mc=Minecraft.getInstance();
        var server=mc.getCurrentServer();
        return server==null || mc.player==null?null:new StudioCache(mc.gameDirectory.toPath(),server.ip,mc.player.getUUID());
    }
    static void restore(StudioAsset asset,Consumer<Boolean> complete){
        var ticket=UUID.randomUUID().toString();
        prepare(ticket,List.of(asset),false,complete,missing->{
            var batch=batches.get(ticket);
            if(batch!=null)finish(ticket,batch,false);
        });
    }
    static void prepare(String ticket,List<StudioAsset> manifest,boolean live,Consumer<Boolean> complete,Consumer<Set<String>> need){
        var missing=expect(ticket,manifest,live,complete);
        if(missing.isEmpty())return;
        var batch=batches.get(ticket);
        var cache=cache();
        if(cache==null){need.accept(missing);return;}
        var files=List.copyOf(batch.missing.values());
        var mc=Minecraft.getInstance();
        try{
            CompletableFuture.supplyAsync(()->{
                var hits=new HashMap<String,byte[]>();
                for(var part:files){
                    var data=cache.read(part.image);
                    if(data!=null)hits.put(part.image.hash(),data);
                }
                return hits;
            },Client.NETWORK).whenComplete((hits,error)->mc.execute(()->{
                if(batches.get(ticket)!=batch)return;
                if(error!=null){need.accept(missing);return;}
                var request=new HashSet<>(missing);
                request.removeAll(hits.keySet());
                if(!request.isEmpty())need.accept(request);
                for(var part:files){
                    var data=hits.get(part.image.hash());
                    if(data==null || part.offset!=0)continue;
                    System.arraycopy(data,0,part.bytes,0,data.length);
                    part.offset=data.length;
                    decode(ticket,batch,part,null);
                }
            }));
        }catch(RejectedExecutionException busy){need.accept(missing);}
    }
    private static void finish(String ticket,Batch batch,boolean ok){
        if(batches.remove(ticket,batch))batch.complete.accept(ok);
    }
    static void receive(JsonObject packet){
        String ticket=Json.opt(packet,"ticket","");
        var batch=batches.get(ticket);
        if(batch==null)return;
        String hash=Json.opt(packet,"hash","");
        var part=batch.missing.get(hash);
        if(part==null || part.offset==part.bytes.length)return;
        try{
            if(packet.get("part").getAsInt()!=part.offset/StudioAsset.PART)throw new IllegalArgumentException();
            byte[] data=Base64.getDecoder().decode(Json.str(packet,"data"));
            if(data.length!=Math.min(StudioAsset.PART,part.bytes.length-part.offset))throw new IllegalArgumentException();
            System.arraycopy(data,0,part.bytes,part.offset,data.length);
            batch.expires=ClientStudio.now()+14000;
            part.offset+=data.length;parts++;
            if(part.offset<part.bytes.length)return;
            decode(ticket,batch,part,cache());
        }catch(RuntimeException invalid){finish(ticket,batch,false);}
    }
    private static void decode(String ticket,Batch batch,Part part,StudioCache cache){
        String hash=part.image.hash();
        var mc=Minecraft.getInstance();
        CompletableFuture.supplyAsync(()->{
            try{
                Object decoded=part.image.program()?StudioPackage.decode(part.image,part.bytes):part.image.audio()?StudioPcm.decode(part.image,part.bytes):part.image.decode(part.bytes);
                if(cache!=null)cache.save(part.image,part.bytes);
                return decoded;
            }
            catch(Exception bad){throw new CompletionException(bad);}
        },Client.NETWORK).whenComplete((pixels,failure)->mc.execute(()->{
            if(batches.get(ticket)!=batch)return;
            try{
                if(failure!=null)throw new IllegalArgumentException();
                if(pixels instanceof StudioPackage pack)StudioSkyShader.install(pack,pinned);
                else if(pixels instanceof StudioPcm pcm){
                    if(audio.size()>=16){
                        var old=audio.keySet().stream().filter(key->!pinned.contains(key)).findFirst().orElseThrow();
                        audio.remove(old);
                    }
                    audio.put(part.image,pcm);
                }else install(part.image,(int[])pixels);
                batch.missing.remove(hash);
                if(batch.missing.isEmpty())finish(ticket,batch,true);
            }catch(RuntimeException invalid){
                com.mojang.logging.LogUtils.getLogger().warn("Studio resource unavailable",invalid);
                finish(ticket,batch,false);
            }
        }));
    }
    private static void install(StudioAsset image,int[] argb){
        if(ready(image))return;
        int pixels=image.width()*image.height();
        for(var item:textures.keySet())pixels+=item.width()*item.height();
        var it=textures.entrySet().iterator();
        while((pixels>2*StudioAsset.MAX_PIXELS || textures.size()>=16) && it.hasNext()){
            var old=it.next();
            if(pinned.contains(old.getKey()))continue;
            Minecraft.getInstance().getTextureManager().release(old.getValue());
            pixels-=old.getKey().width()*old.getKey().height();it.remove();
        }
        if(pixels>2*StudioAsset.MAX_PIXELS || textures.size()>=16)throw new IllegalStateException();
        var id=ResourceLocation.fromNamespaceAndPath("rivet","studio/"+image.hash());
        var png=new NativeImage(image.width(),image.height(),false);
        for(int i=0;i<argb.length;i++){
            int c=argb[i];
            png.setPixelRGBA(i%image.width(),i/image.width(),(c&0xff00ff00)|((c>>16)&255)|((c&255)<<16));
        }
        MapTextureUpload.install(id,null,png,t->t.setFilter(true,false));
        textures.put(image,id);
    }
    static void draw(GuiGraphics g,StudioAsset image,float opacity,int x,int y,int width,int height){
        var id=textures.get(image);
        if(id==null || opacity<=0)return;
        double scale=Math.min((double)width/image.width(),(double)height/image.height());
        int w=Math.max(1,(int)(image.width()*scale)),h=Math.max(1,(int)(image.height()*scale));
        g.flush();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShaderColor(1,1,1,opacity);
        try{
            g.blit(id,x+(width-w)/2,y+(height-h)/2,w,h,0f,0f,image.width(),image.height(),image.width(),image.height());
        }finally{
            RenderSystem.setShaderColor(1,1,1,1);RenderSystem.disableBlend();
        }
    }
    private StudioTextures(){}
}
