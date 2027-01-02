package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.abros.rivet.core.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;
import java.util.*;
import java.nio.file.*;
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
        byte[] bytes;
        long offset;
        Path movie;
        int filled,queued;
        CompletableFuture<Void> writes=CompletableFuture.completedFuture(null);
        Part(StudioAsset image){this.image=image;}
    }
    private static final class Batch {
        final Map<String,Part> missing;
        final Consumer<Boolean> complete;
        long expires=ClientStudio.now()+idle;
        Batch(Map<String,Part> missing,Consumer<Boolean> complete){
            this.missing=missing;
            this.complete=complete;
        }
    }
    private record Resume(Path path,long offset){}
    private static final Map<String,Resume> resumes=new HashMap<>();
    static void offsets(JsonObject packet,Collection<String> hashes){
        var offsets=new JsonObject();
        for(String hash:hashes){
            var prior=resumes.get(hash);
            if(prior!=null && prior.offset>0)offsets.addProperty(hash,prior.offset/StudioAsset.PART);
        }
        if(!offsets.isEmpty())packet.add("offsets",offsets);
    }
    private static Set<StudioAsset> pinned=Set.of();
    private static int parts;
    private static int cacheMiB=256,cacheFiles=512,idle=60000;
    static long activity;
    static void policy(JsonObject p){
        if(p.has("modelDistance"))StudioMeshes.distance=Math.clamp(p.get("modelDistance").getAsInt(),1,30000000);
        if(p.has("modelCacheMiB"))StudioMeshes.cacheMiB=Math.min(Math.clamp(p.get("modelCacheMiB").getAsInt(),0,1024),
            (int)Math.clamp(Runtime.getRuntime().maxMemory()/(16L*1048576),32,512));
        if(p.has("modelIdleSeconds"))StudioMeshes.idleSeconds=Math.clamp(p.get("modelIdleSeconds").getAsInt(),1,86400);
        if(!p.has("mediaIdleSeconds"))return;
        idle=Math.clamp(p.get("mediaIdleSeconds").getAsInt(),30,600)*1000;
        cacheMiB=Math.clamp(p.get("mediaCacheMiB").getAsInt(),0,512);
        cacheFiles=Math.clamp(p.get("mediaCacheFiles").getAsInt(),1,2048);
    }
    static int timeout(){return idle+5000;}
    static int parts(){return parts;}
    static void reset(){
        parts=0;resumes.clear();queue.clear();activity=0;idle=60000;cacheMiB=256;cacheFiles=512;StudioSkyShader.reset();StudioMeshes.reset();
        batches.clear();pinned=Set.of();
        textures.values().forEach(id->Minecraft.getInstance().getTextureManager().release(id));
        StudioThumbnails.clear();textures.clear();audio.clear();
    }
    private static long nextSweep;
    static void tick(){
        if(ClientStudio.now()>nextSweep){
            nextSweep=ClientStudio.now()+10000;
            StudioSkyShader.sweep();
            if(ClientStudio.visibleWorkbench()==null && batches.isEmpty())StudioMeshes.evict(pinned,false,0);
        }
        while(decoding<2 && !queue.isEmpty()){
            var job=queue.removeFirst();
            if(batches.get(job.ticket)!=job.batch)continue;
            decoding++;
            try{decode(job.ticket,job.batch,job.part,job.cache);}
            catch(RejectedExecutionException busy){decoding--;finish(job.ticket,job.batch,false);}
        }
        for(var ticket:List.copyOf(batches.keySet())){
            var batch=batches.get(ticket);
            if(batch!=null && ClientStudio.now()>batch.expires)finish(ticket,batch,false);
        }
        if(batches.isEmpty() && ClientStudio.active()==null)pinned=Set.of();
    }
    static boolean ready(StudioAsset image){return image.model()?StudioMeshes.ready(image):image.program() || image.video()?StudioSkyShader.ready(image):image.audio()?audio.containsKey(image):textures.containsKey(image);}
    static Set<String> expect(String ticket,List<StudioAsset> manifest,boolean live,Consumer<Boolean> complete){
        var missing=new HashMap<String,Part>();
        long total=0,pixels=0;
        if(manifest.size()>StudioAsset.MAX_FILES || batches.size()>=2 || batches.containsKey(ticket)){
            complete.accept(false);return Set.of();
        }
        for(var image:manifest){
            total+=image.memoryBytes();pixels+=(long)image.width()*image.height();
            if(total>StudioAsset.TOTAL_BYTES || pixels>StudioAsset.MAX_PIXELS){complete.accept(false);return Set.of();}
            if(!ready(image)){
                var part=new Part(image);
                var resume=resumes.get(image.hash());
                if(image.video() && resume!=null){part.movie=resume.path;part.offset=resume.offset;}
                missing.put(image.hash(),part);
            }
        }
        if(live)pinned=Set.copyOf(manifest);
        if(missing.isEmpty())complete.accept(true);
        else batches.put(ticket,new Batch(missing,complete));
        return Set.copyOf(missing.keySet());
    }
    private static StudioCache cache(){
        var mc=Minecraft.getInstance();
        var server=mc.getCurrentServer();
        return server==null || mc.player==null?null:new StudioCache(mc.gameDirectory.toPath(),server.ip,mc.player.getUUID(),cacheMiB,cacheFiles);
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
        if(manifest.stream().anyMatch(StudioAsset::video))batch.expires=ClientStudio.now()+Math.max(300000,idle);
        var cache=cache();
        if(cache==null){need.accept(missing);return;}
        readNext(ticket,batch,cache,new ArrayDeque<>(batch.missing.values()),new LinkedHashSet<>(),need);
    }
    private static void readNext(String ticket,Batch batch,StudioCache cache,Deque<Part> parts,
                                 Set<String> missing,Consumer<Set<String>> need){
        if(batches.get(ticket)!=batch)return;
        if(parts.isEmpty()){
            if(!missing.isEmpty())need.accept(missing);
            return;
        }
        var part=parts.removeFirst();
        var mc=Minecraft.getInstance();
        try{
            if(part.image.video()){
                CompletableFuture.supplyAsync(()->{
                    try{
                        Path path=cache.movie(part.image);
                        if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && Files.size(path)==part.image.size()
                            && Hashes.sha256(path).equals(part.image.hash()))return new Resume(path,part.image.size());
                        return new Resume(path,StudioFileWindow.resume(path,part.image.size()));
                    }catch(Exception e){throw new CompletionException(e);}
                },Client.NETWORK).whenComplete((resume,error)->mc.execute(()->{
                    if(batches.get(ticket)!=batch)return;
                    if(error!=null){finish(ticket,batch,false);return;}
                    activity=ClientStudio.now();batch.expires=activity+idle;
                    part.movie=resume.path;part.offset=resume.offset;
                    if(part.offset==part.image.size()){
                        resumes.remove(part.image.hash());
                        enqueue(ticket,batch,part,null);
                    }else{
                        resumes.put(part.image.hash(),resume);
                        missing.add(part.image.hash());
                    }
                    readNext(ticket,batch,cache,parts,missing,need);
                }));
                return;
            }
            CompletableFuture.supplyAsync(()->cache.read(part.image),Client.NETWORK).whenComplete((data,error)->mc.execute(()->{
                if(batches.get(ticket)!=batch)return;
                batch.expires=ClientStudio.now()+idle;
                if(error!=null || data==null)missing.add(part.image.hash());
                else if(part.offset==0){
                    part.bytes=data;part.offset=data.length;
                    enqueue(ticket,batch,part,null);
                }
                readNext(ticket,batch,cache,parts,missing,need);
            }));
        }catch(RejectedExecutionException busy){finish(ticket,batch,false);}
    }
    private record Decode(String ticket,Batch batch,Part part,StudioCache cache){}
    private static final Deque<Decode> queue=new ArrayDeque<>();
    private static int decoding;
    private static void enqueue(String ticket,Batch batch,Part part,StudioCache cache){
        queue.addLast(new Decode(ticket,batch,part,cache));
    }
    private static void finish(String ticket,Batch batch,boolean ok){
        queue.removeIf(job->job.batch==batch);
        if(batches.remove(ticket,batch))batch.complete.accept(ok);
    }
    static void receive(JsonObject packet){
        String ticket=Json.opt(packet,"ticket","");
        var batch=batches.get(ticket);
        if(batch==null)return;
        String hash=Json.opt(packet,"hash","");
        var part=batch.missing.get(hash);
        if(part==null || part.offset==part.image.size())return;
        try{
            if(packet.get("part").getAsInt()!=part.offset/StudioAsset.PART)throw new IllegalArgumentException();
            byte[] data=Base64.getDecoder().decode(Json.str(packet,"data"));
            if(part.image.video()){
                if(part.movie==null || data.length!=Math.min(StudioAsset.PART,part.image.size()-part.offset))throw new IllegalArgumentException();
                if(part.bytes==null)part.bytes=new byte[StudioFileWindow.WINDOW];
                System.arraycopy(data,0,part.bytes,part.filled,data.length);
                part.filled+=data.length;part.offset+=data.length;parts++;
                activity=ClientStudio.now();batch.expires=activity+idle;
                if(part.filled==part.bytes.length || part.offset==part.image.size()){
                    if(++part.queued>16)throw new IllegalArgumentException();
                    var mc=Minecraft.getInstance();
                    long end=part.offset;
                    byte[] window=part.filled==part.bytes.length?part.bytes:Arrays.copyOf(part.bytes,part.filled);
                    part.bytes=null;part.filled=0;
                    part.writes=part.writes.thenRunAsync(()->{
                        try{StudioFileWindow.append(part.movie,end-window.length,window,part.image.size(),hash);}
                        catch(Exception invalid){throw new CompletionException(invalid);}
                    },Client.NETWORK);
                    part.writes.whenComplete((nil,error)->mc.execute(()->{
                        part.queued--;
                        if(batches.get(ticket)!=batch)return;
                        if(error!=null){resumes.remove(hash);finish(ticket,batch,false);}
                        else if(end==part.image.size()){
                            resumes.remove(hash);batch.expires=ClientStudio.now()+idle;
                            enqueue(ticket,batch,part,null);
                        }
                    }));
                }
                return;
            }
            if(part.bytes==null)part.bytes=new byte[Math.toIntExact(part.image.size())];
            if(data.length!=Math.min(StudioAsset.PART,part.bytes.length-part.offset))throw new IllegalArgumentException();
            System.arraycopy(data,0,part.bytes,(int)part.offset,data.length);
            batch.expires=ClientStudio.now()+idle;
            part.offset+=data.length;parts++;activity=ClientStudio.now();
            if(part.offset<part.bytes.length)return;
            enqueue(ticket,batch,part,cache());
        }catch(RuntimeException invalid){finish(ticket,batch,false);}
    }
    private static void decode(String ticket,Batch batch,Part part,StudioCache cache){
        String hash=part.image.hash();
        var mc=Minecraft.getInstance();
        var root=mc.gameDirectory.toPath();
        CompletableFuture.supplyAsync(()->{
            try{
                if(part.image.model() && !Hashes.sha256(part.bytes).equals(hash))throw new java.io.IOException("Invalid GLB hash");
                if(part.image.video()){
                    var movie=new StudioMovie(StudioCodec.ensure(root),part.movie,part.image.name());
                    var video=new StudioSkyShader.Video(movie,movie.material(part.image));
                    return video;
                }
                Object decoded=part.image.model()?StudioModel.decode(part.bytes,StudioModel.HARD):part.image.program()?StudioPackage.decode(part.image,part.bytes):part.image.audio()?StudioPcm.decode(part.image,part.bytes):part.image.decode(part.bytes);
                if(cache!=null)cache.save(part.image,part.bytes);
                return decoded;
            }
            catch(Exception bad){throw new CompletionException(bad);}
        },Client.NETWORK).whenComplete((pixels,failure)->mc.execute(()->{
            decoding--;
            if(batches.get(ticket)==batch)batch.expires=ClientStudio.now()+idle;
            if(batches.get(ticket)!=batch)return;
            try{
                if(failure!=null)throw new IllegalArgumentException();
                if(pixels instanceof StudioModel model)StudioMeshes.install(part.image,model,pinned);
                else if(pixels instanceof StudioSkyShader.Video video)StudioSkyShader.install(video.pack(),pinned,video.movie());
                else if(pixels instanceof StudioPackage pack)StudioSkyShader.install(pack,pinned);
                else if(pixels instanceof StudioPcm pcm){
                    long bytes=part.image.size();
                    for(var asset:audio.keySet())bytes+=asset.size();
                    while(audio.size()>=StudioAsset.MAX_FILES || bytes>StudioAsset.TOTAL_BYTES){
                        if(audio.containsKey(part.image))break;
                        var old=audio.keySet().stream().filter(key->!pinned.contains(key)).findFirst().orElseThrow();
                        audio.remove(old);bytes-=old.size();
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
        while((pixels>2*StudioAsset.MAX_PIXELS || textures.size()>=StudioAsset.MAX_FILES) && it.hasNext()){
            var old=it.next();
            if(pinned.contains(old.getKey()))continue;
            Minecraft.getInstance().getTextureManager().release(old.getValue());
            pixels-=old.getKey().width()*old.getKey().height();it.remove();
        }
        if(pixels>2*StudioAsset.MAX_PIXELS || textures.size()>=StudioAsset.MAX_FILES)throw new IllegalStateException();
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
