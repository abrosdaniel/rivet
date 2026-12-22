package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;

/** Prepared on the read lane. Only selected, validated pixels leave the server. */
record StudioImages(Map<StudioAsset,List<String>> chunks) {
    static StudioImages prepare(Path root,List<StudioAsset> manifest)throws IOException{
        var result=new LinkedHashMap<StudioAsset,List<String>>();
        for(var expected:manifest){
            var data=StudioAsset.load(root,expected.name());
            if(!expected.equals(data.asset()))throw new IOException("Image revision changed");
            result.put(expected,encode(data.bytes()));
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
    ArrayDeque<Block> blocks(Set<String> requested){
        var queue=new ArrayDeque<Block>();
        chunks.forEach((image,parts)->{
            if(requested.contains(image.hash()))
                for(int i=0;i<parts.size();i++)queue.add(new Block(image.hash(),i,parts.get(i)));
        });
        return queue;
    }
    static void browse(ServerPlayer p,JsonObject q,JsonObject reply,boolean select){
        var root=p.server.getServerDirectory();
        var ticket=Json.str(q,"request");
        ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.READ,()->{
            StudioAsset image=null;
            List<String> chunks=List.of();
            try{
                if(select){
                    var data=StudioAsset.load(root,Json.str(q,"name"));
                    image=data.asset();
                    if(q.has("hash") && !image.hash().equals(Json.str(q,"hash")))throw new IOException("Image changed");
                    chunks=encode(data.bytes());
                    reply.add("image",Json.GSON.toJsonTree(image));
                }else reply.add("catalog",Json.GSON.toJsonTree(StudioAsset.catalog(root)));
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
                if(selected!=null)for(int i=0;i<parts.size();i++)
                    new Block(selected.hash(),i,parts.get(i)).send(p,ticket);
            });
        });
    }
}
