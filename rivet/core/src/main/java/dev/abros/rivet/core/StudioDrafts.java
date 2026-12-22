package dev.abros.rivet.core;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Private recovery data is never accepted as a shareable template. Call on an IO worker. */
public record StudioDrafts(Path game,String server,UUID owner){
    private Path folder()throws IOException{
        Path root=game.toRealPath();
        for(String part:List.of("rivet","studio","drafts",UUID.nameUUIDFromBytes(server.getBytes(UTF_8)).toString(),owner.toString())){
            root=root.resolve(part);
            try{Files.createDirectory(root);}catch(FileAlreadyExistsException exists){
                if(!Files.isDirectory(root,NOFOLLOW_LINKS))throw new IOException("Invalid draft folder");
            }
        }
        return root;
    }
    public void remember(UUID id,Set<UUID> members)throws IOException{
        if(members.size()>39)throw new IOException("Audience too large");
        Json.write(folder().resolve(id+".audience"),Map.of("members",members));
    }
    public Set<UUID> audience(UUID id)throws IOException{
        var path=folder().resolve(id+".audience");
        if(!Files.isRegularFile(path,NOFOLLOW_LINKS))return Set.of();
        try(var in=Files.newInputStream(path,NOFOLLOW_LINKS)){
            var bytes=in.readNBytes(4097);
            if(bytes.length>4096)throw new IOException("Audience too large");
            var list=Json.parse(new String(bytes,UTF_8),4096).getAsJsonArray("members");
            if(list==null || list.size()>39)throw new IOException("Invalid audience");
            var result=new HashSet<UUID>();
            for(var item:list)result.add(UUID.fromString(item.getAsString()));
            return Set.copyOf(result);
        }
    }
    public void write(StudioSequence doc)throws IOException{
        if(!doc.owner().equals(owner))throw new IOException("Wrong draft owner");
        Path root=folder(),tmp=Files.createTempFile(root,"draft-",".tmp");
        try{
            Files.writeString(tmp,doc.storage().toString());
            Files.move(tmp,root.resolve(doc.id()+".json"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(tmp);}
    }
    public void remove(UUID id)throws IOException{Files.deleteIfExists(folder().resolve(id+".json"));}
    public List<StudioSequence> list()throws IOException{
        var result=new ArrayList<StudioSequence>();
        try(var files=Files.newDirectoryStream(folder(),"*.json")){
            for(var path:files){
                if(!Files.isRegularFile(path,NOFOLLOW_LINKS))continue;
                try(var in=Files.newInputStream(path,NOFOLLOW_LINKS)){
                    byte[] bytes=in.readNBytes(7401);
                    if(bytes.length>7400)continue;
                    var doc=StudioSequence.decode(Json.parse(new String(bytes,UTF_8),7400));
                    if(doc.owner().equals(owner) && path.getFileName().toString().equals(doc.id()+".json"))result.add(doc);
                }catch(IOException|RuntimeException invalid){/* Preserve malformed files for manual recovery. */}
                if(result.size()==64)break;
            }
        }
        return List.copyOf(result);
    }
}
