package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.util.*;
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
    private int offset;

    private StudioUploads(String name,UUID token,int length){
        this.name=name;this.token=token;bytes=new byte[length];
    }

    static void accept(ServerPlayer p,JsonObject q,JsonObject reply,BooleanSupplier allowed){
        var settings=ServerDatabase.settings();
        int kib=Json.str(q,"name").endsWith(".glb")?settings.number("studio.modelFileMiB")*1024:settings.studioFileKiB(),files=settings.studioLibraryFiles();
        try{
            long now=System.nanoTime();
            active.values().removeIf(u->now>u.expires);
            int length=q.get("length").getAsInt(),at=q.get("offset").getAsInt();
            var token=UUID.fromString(Json.str(q,"upload"));
            String name=Json.str(q,"name");
            if(!settings.flag("studio.mediaUpload") || length<33 || length>kib*1024 || name.length()>64)
                throw new IllegalArgumentException();
            var part=Base64.getDecoder().decode(Json.str(q,"bytes"));
            if(at<0 || at>=length || part.length!=Math.min(5400,length-at))throw new IllegalArgumentException();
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
}
