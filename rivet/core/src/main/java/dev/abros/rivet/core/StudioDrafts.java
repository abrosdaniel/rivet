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
    /** View preferences reference server IDs only. Never copy or publish media here. */
    public record Bookmarks(List<String> favorites,List<String> recent,Map<String,String> tags,boolean tiles){
        public Bookmarks{
            favorites=List.copyOf(favorites);recent=List.copyOf(recent);tags=Map.copyOf(tags);
            if(favorites.size()>400 || recent.size()>20 || tags.size()>400 ||
                java.util.stream.Stream.of(favorites,recent,tags.keySet(),tags.values())
                    .flatMap(Collection::stream).anyMatch(s->s.length()>100))throw new IllegalArgumentException();
        }
    }
    public Bookmarks bookmarks()throws IOException{
        var path=folder().resolve("materials.prefs");
        if(!Files.isRegularFile(path,NOFOLLOW_LINKS))return new Bookmarks(List.of(),List.of(),Map.of(),false);
        try(var in=Files.newInputStream(path,NOFOLLOW_LINKS)){
            return Json.GSON.fromJson(Json.parse(new String(in.readNBytes(524289),UTF_8),524288),Bookmarks.class);
        }
    }
    public void bookmarks(Bookmarks value)throws IOException{Json.write(folder().resolve("materials.prefs"),value);}
    public void remember(UUID id,Set<UUID> members)throws IOException{
        if(members.size()>20000)throw new IOException("Audience too large");
        Json.write(folder().resolve(id+".audience"),Map.of("members",members));
    }
    public Set<UUID> audience(UUID id)throws IOException{
        var path=folder().resolve(id+".audience");
        if(!Files.isRegularFile(path,NOFOLLOW_LINKS))return Set.of();
        try(var in=Files.newInputStream(path,NOFOLLOW_LINKS)){
            var bytes=in.readNBytes(StudioSequence.DOCUMENT_BYTES+1);
            if(bytes.length>StudioSequence.DOCUMENT_BYTES)throw new IOException("Audience too large");
            var list=Json.parse(new String(bytes,UTF_8),StudioSequence.DOCUMENT_BYTES).getAsJsonArray("members");
            if(list==null)throw new IOException("Invalid audience");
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
                    byte[] bytes=in.readNBytes(StudioSequence.DOCUMENT_BYTES+1);
                    if(bytes.length>StudioSequence.DOCUMENT_BYTES)continue;
                    var doc=StudioSequence.decode(Json.parse(new String(bytes,UTF_8),StudioSequence.DOCUMENT_BYTES));
                    if(doc.owner().equals(owner) && path.getFileName().toString().equals(doc.id()+".json"))result.add(doc);
                }catch(IOException|RuntimeException invalid){/* Preserve malformed files for manual recovery. */}

            }
        }
        return List.copyOf(result);
    }
}
