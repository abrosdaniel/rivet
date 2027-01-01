package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;

/** Prepared on the read lane. Only selected, validated pixels leave the server. */
record StudioImages(Map<StudioAsset,Source> chunks) {
    static StudioModel.Limits limits(ServerSettings s){
        return new StudioModel.Limits(s.number("studio.modelTriangles"),s.number("studio.modelTextureSide"),
            s.number("studio.modelBones"),s.number("studio.modelAnimations"),s.number("studio.modelTexturePixels"),
            s.number("studio.modelNodes"),
            s.number("studio.modelParts"),
            s.number("studio.modelTracks"),
            s.number("studio.modelTextures"),
            s.number("studio.modelVertices"),
            s.number("studio.modelKeys"),
            s.number("studio.modelDrawCalls"));
    }
    static StudioImages prepare(Path root,List<StudioAsset> manifest)throws IOException{
        var result=new LinkedHashMap<StudioAsset,Source>();
        long modelBytes=0;
        for(var expected:manifest){
            var data=StudioAsset.load(root,expected.name());
            if(!expected.equals(data.asset()))throw new IOException("Image revision changed");
            if(expected.model()){
                var settings=ServerDatabase.settings();
                modelBytes+=StudioModel.decode(data.bytes(),limits(settings)).gpuBytes;
                if(modelBytes>settings.number("studio.projectModelMiB")*1048576L)throw new IOException("Model budget");
            }
            result.put(expected,source(data));
        }
        return new StudioImages(Map.copyOf(result));
    }
    static List<String> encode(byte[] bytes){
        var encoded=new ArrayList<String>();
        for(int i=0;i<bytes.length;i+=StudioAsset.PART){
            byte[] part=Arrays.copyOfRange(bytes,i,Math.min(i+StudioAsset.PART,bytes.length));
            encoded.add(Base64.getEncoder().encodeToString(part));
        }
        return List.copyOf(encoded);
    }
    record Block(String hash,int index,String data){
        void send(ServerPlayer p,String ticket){
            var packet=ServerFeatures.message("studioImage","");
            packet.addProperty("ticket",ticket);
            packet.addProperty("hash",hash);
            packet.addProperty("part",index);
            packet.addProperty("data",data);
            ServerClientDelivery.sendLocalized(p,packet);
        }
    }
    List<StudioAsset> manifest(){return List.copyOf(chunks.keySet());}
    static final StudioDelivery delivery=new StudioDelivery();
    private static long tickTime;
    static long now(){return tickTime;}
    private static final StudioDelivery.Rate rate=new StudioDelivery.Rate();
    static void tick(long now,long tickNanos){
        tickTime=now;
        if(delivery.size()==0){rate.reset();return;}
        var settings=ServerDatabase.settings();
        int speed=rate.update(now,tickNanos,settings.number("studio.mediaBandwidthKiBps"),delivery.congested());
        int burst=Math.min(settings.number("studio.mediaBlocksPerTick"),Math.max(1,(speed+439)/440));
        delivery.tick(now,speed,settings.number("studio.viewerBandwidthKiBps"),burst);
    }
    static void clear(){
        delivery.clear();
        synchronized(encoded){encoded.clear();used=0;}
    }
    private static final Map<String,List<String>> encoded=new LinkedHashMap<>(64,.75f,true);
    private static long used;
    // The file is still validated on the read lane before reusing its wire representation.
    private static List<String> encoded(StudioAsset image,byte[] bytes){
        synchronized(encoded){
            var hit=encoded.get(image.hash());
            if(hit!=null)return hit;
        }
        var result=List.copyOf(encode(bytes));
        synchronized(encoded){
            if(encoded.putIfAbsent(image.hash(),result)==null)used+=result.size();
            var config=ServerDatabase.settings();
            while(used>config.number("studio.serverMediaCacheMiB")*64L || encoded.size()>config.number("studio.serverMediaCacheFiles")){
                var it=encoded.values().iterator();used-=it.next().size();it.remove();
            }
        }
        return result;
    }
    static String limit(StudioProject project,ServerSettings settings){
        var files=StudioAsset.manifest(project.scenes());
        if(files.size()>settings.number("studio.maxProjectFiles"))return "tooManyMedia";
        long total=0,pixels=0;
        for(var f:files){
            if((long)f.width()*f.height()>settings.number("studio.maxImagePixels"))return "largePixels";
            if(f.size()>(f.video()?settings.number("studio.videoFileMiB")*1048576L:f.model()?settings.number("studio.modelFileMiB")*1048576:settings.studioFileKiB()*1024))return "largeFile";
            total+=f.memoryBytes();pixels+=(long)f.width()*f.height();
        }
        if(total>settings.number("studio.maxProjectMediaMiB")*1048576L)return "largeMedia";
        if(pixels>settings.number("studio.maxProjectPixels"))return "largePixels";
        return "";
    }
    record Source(StudioAsset asset,Path video,List<String> parts){
        int size(){return (int)((asset.size()+StudioAsset.PART-1)/StudioAsset.PART);}
    }
    private static Source source(StudioAsset.Data data){
        return new Source(data.asset(),data.path(),data.path()==null?encoded(data.asset(),data.bytes()):List.of());
    }
    Cursor blocks(Set<String> requested,JsonObject q){
        return new Cursor(chunks.values().stream().filter(e->requested.contains(e.asset.hash())).toList(),q);
    }
    // A single read-ahead window per recipient. Only this cursor touches the server thread.
    static final class Cursor {
        private final ArrayDeque<Source> files;
        private final JsonObject offsets;
        private Source file;
        private int index,first;
        private java.util.concurrent.CompletableFuture<List<String>> window;
        Cursor(List<Source> sources,JsonObject q){
            files=new ArrayDeque<>(sources);
            offsets=q.has("offsets")?q.getAsJsonObject("offsets"):new JsonObject();
            advance();
        }
        private void advance(){
            file=files.pollFirst();index=0;window=null;
            if(file!=null && file.video!=null && offsets.has(file.asset.hash()))
                index=Math.clamp(offsets.get(file.asset.hash()).getAsLong(),0,file.size()-1);
        }
        boolean hasNext(){return file!=null;}
        int remaining(){return (file==null?0:file.size()-index)+files.stream().mapToInt(Source::size).sum();}
        boolean ready(){
            if(file==null)return false;
            if(file.video==null)return true;
            if(window==null){
                first=index;
                var source=file;
                long offset=(long)index*StudioAsset.PART;
                var future=new java.util.concurrent.CompletableFuture<List<String>>();
                window=future;
                try{
                    ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.READ,()->{
                        try{future.complete(encode(StudioFileWindow.read(source.video,offset,source.asset.size(),StudioFileWindow.WINDOW)));}
                        catch(Exception e){future.completeExceptionally(e);}
                    });
                }catch(RuntimeException busy){window=null;}
                return false;
            }
            return window.isDone() && !window.isCompletedExceptionally();
        }
        Block next(){
            String data=file.video==null?file.parts.get(index):window.join().get(index-first);
            var result=new Block(file.asset.hash(),index++,data);
            if(index==file.size())advance();
            else if(window!=null && index-first==window.join().size())window=null;
            return result;
        }
    }
    static void policy(JsonObject packet){
        var settings=ServerDatabase.settings();
        for(String key:List.of("videoFileMiB","uploadBufferMiB","modelCacheMiB","modelIdleSeconds","modelDistance","modelFileMiB","projectModelMiB","maxImagePixels","maxProjectMediaMiB","maxProjectFiles","maxProjectPixels","mediaIdleSeconds","mediaCacheMiB","mediaCacheFiles"))
            packet.addProperty(key,settings.number("studio."+key));
    }
    static void browse(ServerPlayer p,JsonObject q,JsonObject reply,boolean select){
        var root=p.server.getServerDirectory();
        var ticket=Json.str(q,"request");
        boolean modern=ServerIntegration.supports(p,"studio-stream");
        boolean video=ServerIntegration.supports(p,"studio-pack");
        boolean models=ServerIntegration.supports(p,"studio-models") && q.has("sequence");
        int max=ServerDatabase.settings().studioFileKiB()*1024;
        if(!select){
            policy(reply);
            var settings=ServerDatabase.settings();
            reply.addProperty("mediaKiB",settings.flag("studio.mediaUpload")?Math.min(settings.studioFileKiB(),settings.number("studio.uploadBufferMiB")*1024):0);
        }
        ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.READ,()->{
            StudioAsset image=null;
            Source chunks=null;
            try{
                if(select){
                    var data=StudioAsset.load(root,Json.str(q,"name"));
                    image=data.asset();
                    if(image.video()){
                        if(!video || image.size()>ServerDatabase.settings().number("studio.videoFileMiB")*1048576L)throw new IOException("Video limit");
                    }else if(image.model()){
                        var settings=ServerDatabase.settings();
                        if(!models || image.size()>settings.number("studio.modelFileMiB")*1048576)throw new IOException("Model limit");
                        StudioModel.decode(data.bytes(),limits(settings));
                    }else if(image.size()>max || !modern && image.size()>1024*1024)throw new IOException("Media limit");
                    if(image.size()>256*1024 && !q.has("largeMedia"))throw new IOException("Client update required");
                    if(q.has("hash") && !image.hash().equals(Json.str(q,"hash")))throw new IOException("Image changed");
                    if(modern && q.has("describe"))reply.addProperty("describe",true);
                    else chunks=source(data);
                    reply.add("image",Json.GSON.toJsonTree(image));
                }else{
                    var names=StudioAsset.catalog(root).stream().filter(n->(video || !StudioAsset.video(n)) && (models || !n.endsWith(".glb"))).toList();
                    int start=modern && q.has("offset")?q.get("offset").getAsInt():0;
                    if(start<0 || start>names.size())throw new IOException("Catalog changed");
                    if(start>0)reply.addProperty("offset",start);
                    int end=Math.min(names.size(),start+256);
                    reply.add("catalog",Json.GSON.toJsonTree(names.subList(start,end)));
                    if(modern && end<names.size())reply.addProperty("next",end);
                }
            }catch(Exception failure){
                image=null;
                reply.addProperty("error",true);
                reply.addProperty("reason","mediaMissing");
            }
            var selected=image;
            var parts=chunks;
            p.server.execute(()->{
                if(!ServerStudio.assets(p))return;
                ServerFeatures.send(p,reply);
                if(selected!=null && parts!=null){
                    var key=new StudioDelivery.Key(p.getUUID(),true);
                    var blocks=new Cursor(List.of(parts),q);
                    long[] last={now()};
                    delivery.offer(key,()->StudioPreparation.available(p) && ServerStudio.assets(p) && now()-last[0]<ServerDatabase.settings().number("studio.mediaIdleSeconds")*1000L,
                        ()->p.connection.getConnection().channel().isWritable() && blocks.ready(),()->{
                            blocks.next().send(p,ticket);
                            last[0]=now();
                            return blocks.hasNext();
                        });
                }
            });
        });
    }
}
