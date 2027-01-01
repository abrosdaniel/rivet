package dev.abros.rivet.core;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Disposable, content-addressed client data. Only called on workers. */
public final class StudioCache {
    private final Path root;
    private final String scope;
    private final long limit;
    private final int entries;
    public StudioCache(Path root,String server,UUID player){this(root,server,player,256,512);}
    public StudioCache(Path root,String server,UUID player,int mib,int entries){
        this.limit=Math.clamp(mib,0,512)*1048576L;
        this.entries=Math.clamp(entries,1,2048);
        this.root=root;
        scope=Hashes.sha256((server.toLowerCase(Locale.ROOT)+"\n"+player).getBytes(UTF_8));
    }
    private Path directory(boolean create)throws IOException{
        var dir=root.toRealPath();
        for(String name:List.of("rivet","cache","studio-v1")){
            dir=dir.resolve(name);
            if(create && !Files.exists(dir,NOFOLLOW_LINKS))Files.createDirectory(dir);
            if(!Files.isDirectory(dir,NOFOLLOW_LINKS))throw new IOException("Cache unavailable");
        }
        return dir;
    }
    private Path file(Path dir,StudioAsset asset){return dir.resolve(scope+"-"+asset.hash()+".bin");}
    public Path movie(StudioAsset asset)throws IOException{
        if(!asset.video())throw new IOException();
        return directory(true).resolve(scope+"-"+asset.hash()+".movie");
    }
    public byte[] read(StudioAsset asset){
        if(asset.size()>limit)return null;
        try{
            var path=file(directory(false),asset);
            if(!Files.isRegularFile(path,NOFOLLOW_LINKS))return null;
            try(var in=Files.newInputStream(path,NOFOLLOW_LINKS)){
                var bytes=in.readNBytes(Math.toIntExact(asset.size()+1));
                if(bytes.length==asset.size() && asset.hash().equals(Hashes.sha256(bytes))){
                    try{Files.setAttribute(path,"basic:lastModifiedTime",java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()),NOFOLLOW_LINKS);}
                    catch(IOException | SecurityException ignored){}
                    return bytes;
                }
            }
        }catch(IOException | SecurityException ignored){}
        return null;
    }
    public void save(StudioAsset asset,byte[] bytes){
        if(bytes.length>limit || bytes.length!=asset.size() || !asset.hash().equals(Hashes.sha256(bytes)))return;
        synchronized(StudioCache.class){
            try{
                var dir=directory(true);
                long free=Files.getFileStore(dir).getUsableSpace();
                long budget=Math.min(limit,Math.max(0L,free-256L*1048576)/16);
                if(bytes.length>budget)return;
                var target=file(dir,asset);
                var temp=Files.createTempFile(dir,"incoming-",".tmp");
                try{
                    Files.write(temp,bytes,NOFOLLOW_LINKS);
                    Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                }finally{Files.deleteIfExists(temp);}
                // Apply the server preference only to this profile. Keep the global hard cap local.
                try(var paths=Files.list(dir)){
                    var files=paths.filter(p->p.getFileName().toString().matches("[a-f0-9]{64}-[a-f0-9]{64}\\.bin")
                        && Files.isRegularFile(p,NOFOLLOW_LINKS)).sorted(Comparator.comparingLong(p->p.toFile().lastModified())).toList();
                    long used=0,local=0;int count=0,kept=0;
                    for(int i=files.size()-1;i>=0;i--){
                        var path=files.get(i);
                        long size=Files.size(path);
                        boolean own=path.getFileName().toString().startsWith(scope+"-");
                        if((own && (local+size>budget || count>=entries)) || used+size>512L*1048576 || kept>=2048){
                            Files.deleteIfExists(path);continue;
                        }
                        if(own){local+=size;count++;}
                        used+=size;kept++;
                    }
                }
            }catch(IOException | SecurityException ignored){}
        }
    }
}
