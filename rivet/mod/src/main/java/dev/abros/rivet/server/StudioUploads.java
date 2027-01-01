package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.util.*;
import java.nio.file.*;
import java.io.*;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ServerPlayer;

/** Ordered, acknowledged parts under the menu packet size. Accessed only on the server thread. */
final class StudioUploads {
    static void clear(){active.clear();}
    private static final Map<ServerPlayer,StudioUploads> active=new WeakHashMap<>();
    private final String name;
    private final UUID token;
    private final byte[] bytes;
    private long expires;
    private long offset,length;
    private String hash;
    private boolean writing;
    private int buffered;
    private Path file;

    private StudioUploads(String name,UUID token,int length){
        this.name=name;this.token=token;bytes=new byte[length];
    }

    static void accept(ServerPlayer p,JsonObject q,JsonObject reply,BooleanSupplier allowed){
        var settings=ServerDatabase.settings();
        String filename=Json.str(q,"name");
        int kib=filename.endsWith(".glb")?settings.number("studio.modelFileMiB")*1024:settings.studioFileKiB(),files=settings.studioLibraryFiles();
        try{
            long now=System.nanoTime();
            active.values().removeIf(u->now>u.expires);
            if(StudioAsset.video(filename) || filename.endsWith(".rivetpack")){
                disk(p,q,reply,allowed,settings,filename,now);
                return;
            }
            int length=q.get("length").getAsInt(),at=q.get("offset").getAsInt();
            var token=UUID.fromString(Json.str(q,"upload"));
            String name=Json.str(q,"name");
            if(!settings.flag("studio.mediaUpload") || length<33 || length>kib*1024 || name.length()>64)
                throw new IllegalArgumentException();
            var part=Base64.getDecoder().decode(Json.str(q,"bytes"));
            if(at<0 || at>=length || part.length!=Math.min(ServerIntegration.supports(p,"studio-pack")?StudioAsset.PART:5400,length-at))throw new IllegalArgumentException();
            if(at==0){
                long reserved=active.entrySet().stream().filter(e->e.getKey()!=p).mapToLong(e->e.getValue().bytes.length).sum();
                if(reserved+length>settings.number("studio.uploadBufferMiB")*1048576L || active.size()>=settings.number("studio.maxConcurrentUploads") && !active.containsKey(p))throw new IllegalArgumentException();
                active.put(p,new StudioUploads(name,token,length));
            }
            var u=active.get(p);
            if(u==null || !u.token.equals(token) || u.offset!=at || u.bytes.length!=length || !u.name.equals(name))
                throw new IllegalArgumentException();
            u.expires=now+settings.number("studio.mediaIdleSeconds")*1_000_000_000L;
            System.arraycopy(part,0,u.bytes,at,part.length);
            u.offset+=part.length;
            if(u.offset<length){reply.addProperty("next",u.offset);ServerFeatures.send(p,reply);return;}
            active.remove(p);
            var server=p.server;
            var root=server.getServerDirectory();
            ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.WRITE,()->{
                try{
                    if(!server.submit(allowed::getAsBoolean).get(2,java.util.concurrent.TimeUnit.SECONDS))throw new SecurityException();
                    StudioAsset.install(root,name,u.bytes,kib,files,settings.number("studio.maxLibraryMiB")*1048576L,settings.number("studio.maxImagePixels"),StudioImages.limits(settings));
                }catch(Exception e){
                    reply.addProperty("error",true);
                    reply.addProperty("reason",e instanceof java.nio.file.FileAlreadyExistsException?"exists":"uploadFailed");
                }
                server.execute(()->{if(!p.hasDisconnected())ServerFeatures.send(p,reply);});
            });
        }catch(RuntimeException invalid){
            active.remove(p);reply.addProperty("error",true);reply.addProperty("reason","uploadFailed");
            ServerFeatures.send(p,reply);
        }
    }

    private static void disk(ServerPlayer p,JsonObject q,JsonObject reply,BooleanSupplier allowed,ServerSettings settings,String name,long now){
        var token=UUID.fromString(Json.str(q,"upload"));
        long length=q.get("length").getAsLong(),at=q.get("offset").getAsLong();
        String hash=Json.str(q,"sha");
        Hashes.check(hash);
        boolean pack=name.endsWith(".rivetpack");
        long max=settings.number("studio.videoFileMiB")*1048576L;
        if(!settings.flag("studio.mediaUpload") || (!pack && !StudioAsset.validName(name)) || name.length()>70 ||
            length<33 || length>(pack?StudioPack.MAX_ARCHIVE:max) || at<0 || at>=length)throw new IllegalArgumentException();
        var part=Base64.getDecoder().decode(Json.str(q,"bytes"));
        boolean opening=at==0 && part.length==0;
        var id=p.getUUID();
        if(opening){
            if(active.size()>=settings.number("studio.maxConcurrentUploads") && !active.containsKey(p) ||
                active.entrySet().stream().anyMatch(e->e.getKey().getUUID().equals(id) && e.getValue().writing))throw new IllegalArgumentException();
            var u=new StudioUploads(name,token,StudioFileWindow.WINDOW);
            u.hash=hash;u.length=length;
            active.put(p,u);
        }
        var u=active.get(p);
        if(u==null || !u.token.equals(token) || u.writing || !hash.equals(u.hash) || !name.equals(u.name) ||
            u.length!=length || at!=u.offset+u.buffered)throw new IllegalArgumentException();
        u.expires=now+settings.number("studio.mediaIdleSeconds")*1_000_000_000L;
        if(!opening){
            if(part.length!=Math.min(StudioFileWindow.WINDOW,length-at))throw new IllegalArgumentException();
            System.arraycopy(part,0,u.bytes,u.buffered,part.length);
            u.buffered+=part.length;
            if(u.buffered<u.bytes.length && u.offset+u.buffered<length)return;
        }
        u.writing=true;u.expires=now+300_000_000_000L;
        var server=p.server;
        var root=server.getServerDirectory();
        ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.WRITE,()->{
            try{
                if(opening){
                    // One partial upload per author. Reopening the same hash resumes it.
                    StudioAsset.catalog(root);
                    var dir=root.toRealPath().resolve("rivet/studio");
                    String prefix=".upload-"+id+"-";
                    u.file=dir.resolve(prefix+hash);
                    try(var files=Files.newDirectoryStream(dir,prefix+"*.part")){
                        for(var path:files)if(!path.equals(StudioFileWindow.partial(u.file)))Files.deleteIfExists(path);
                    }
                    u.offset=StudioFileWindow.resume(u.file,length);
                    reply.addProperty("resume",u.offset);
                }else{
                    StudioFileWindow.append(u.file,u.offset,u.buffered==u.bytes.length?u.bytes:Arrays.copyOf(u.bytes,u.buffered),length,hash);
                    u.offset+=u.buffered;u.buffered=0;
                    if(u.offset<length)reply.addProperty("next",u.offset);
                    else try{
                        var limits=new StudioPack.Limits(settings.studioFileKiB(),settings.number("studio.modelFileMiB")*1024,
                            settings.number("studio.videoFileMiB")*1024,settings.studioLibraryFiles(),settings.number("studio.maxLibraryMiB")*1048576L,
                            settings.number("studio.maxImagePixels"),StudioImages.limits(settings),settings.number("studio.videoLibraryMiB")*1048576L);
                        if(!server.submit(allowed::getAsBoolean).get(2,java.util.concurrent.TimeUnit.SECONDS))throw new SecurityException();
                        if(pack)StudioPack.install(root,u.file,limits,server.submit(()->ServerStudio.canExecute(p)).get(2,java.util.concurrent.TimeUnit.SECONDS));
                        else StudioPack.original(root,name,u.file,limits);
                    }finally{Files.deleteIfExists(u.file);}
                }
            }catch(Exception e){
                reply.addProperty("error",true);
                reply.addProperty("reason",e instanceof FileAlreadyExistsException?"exists":"uploadFailed");
            }
            server.execute(()->{
                if(active.get(p)!=u)return;
                u.writing=false;
                if(reply.has("error") || u.offset==length || p.hasDisconnected())active.remove(p);
                if(!p.hasDisconnected())ServerFeatures.send(p,reply);
            });
        });
    }
}
