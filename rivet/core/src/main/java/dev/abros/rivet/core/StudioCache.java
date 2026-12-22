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
    public StudioCache(Path root,String server,UUID player){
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
    public byte[] read(StudioAsset asset){
        try{
            var path=file(directory(false),asset);
            if(!Files.isRegularFile(path,NOFOLLOW_LINKS))return null;
            try(var in=Files.newInputStream(path,NOFOLLOW_LINKS)){
                var bytes=in.readNBytes(asset.size()+1);
                if(bytes.length==asset.size() && asset.hash().equals(Hashes.sha256(bytes)))return bytes;
            }
        }catch(IOException | SecurityException ignored){}
        return null;
    }
    public void save(StudioAsset asset,byte[] bytes){
        if(bytes.length!=asset.size() || !asset.hash().equals(Hashes.sha256(bytes)))return;
        synchronized(StudioCache.class){
            try{
                var dir=directory(true);
                var target=file(dir,asset);
                var temp=Files.createTempFile(dir,"incoming-",".tmp");
                try{
                    Files.write(temp,bytes,NOFOLLOW_LINKS);
                    Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                }finally{Files.deleteIfExists(temp);}
                // 128 entries of at most 256 KiB across all servers and accounts.
                try(var paths=Files.list(dir)){
                    var files=paths.filter(p->p.getFileName().toString().matches("[a-f0-9]{64}-[a-f0-9]{64}\\.bin")
                        && Files.isRegularFile(p,NOFOLLOW_LINKS)).sorted(Comparator.comparingLong(p->p.toFile().lastModified())).toList();
                    for(int i=0;i<files.size()-128;i++)Files.deleteIfExists(files.get(i));
                }
            }catch(IOException | SecurityException ignored){}
        }
    }
}
