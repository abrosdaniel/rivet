package dev.abros.rivet.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Portable library. Only declared Studio file types can leave the private staging tree. */
public final class StudioPack {
    private StudioPack(){}
    public record Summary(String name,int files,long bytes,List<String> warnings){
        public Summary(String name,int files,long bytes){this(name,files,bytes,List.of());}
    }
    public static final long MAX_ARCHIVE=StudioAsset.MAX_VIDEO+StudioAsset.MAX_BYTES;
    public record Limits(int mediaKiB,int modelKiB,int videoKiB,int files,long bytes,int pixels,StudioModel.Limits models,long videos){}
    private interface Sink {void write(String path,byte[] content)throws IOException;}
    public static Summary inspect(byte[] data)throws IOException{
        if(data.length>StudioAsset.MAX_BYTES || data.length<22)throw new IOException();
        var end=java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int tail=data.length-22;
        if(end.getInt(tail)!=0x06054b50 || end.getInt(tail+4)!=0 || end.getShort(tail+20)!=0 ||
            Integer.toUnsignedLong(end.getInt(tail+12))+Integer.toUnsignedLong(end.getInt(tail+16))!=tail)
            throw new IOException("Invalid ZIP directory");
        try(var in=new ByteArrayInputStream(data)){return unpack(in,null,null,(p,b)->{});}
    }
    public static Summary inspect(Path path)throws IOException{
        validate(path);
        try(var in=Files.newInputStream(path,NOFOLLOW_LINKS)){return unpack(in,null,null,(p,b)->{});}
    }
    private static void validate(Path path)throws IOException{
        long size=Files.size(path);
        if(size<22 || size>MAX_ARCHIVE)throw new IOException("Pack size");
        var tail=java.nio.ByteBuffer.wrap(StudioFileWindow.read(path,size-22,size,22)).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if(tail.getInt()!=0x06054b50 || tail.getInt()!=0 || tail.getShort(20)!=0 ||
            Short.toUnsignedInt(tail.getShort(10))>128 || Integer.toUnsignedLong(tail.getInt(12))>1048576)
            throw new IOException("Invalid ZIP directory");
        try(var zip=new ZipFile(path.toFile())){
            if(zip.size()!=Short.toUnsignedInt(tail.getShort(10)))throw new IOException("ZIP count");
        }
    }
    private static Summary unpack(InputStream in,Path assets,Limits limits,Sink sink)throws IOException{
        long movies=0;
        String title=null;
        long total=0;
        var seen=new HashSet<String>();
        var manifests=new TreeMap<String,byte[]>();
        var programs=new TreeMap<String,byte[]>();
        int count=0;
        try(var zip=new ZipInputStream(new BufferedInputStream(in))){
            ZipEntry e;
            while((e=zip.getNextEntry())!=null){
                String path=e.getName();
                if(path.length()>128 || !seen.add(path.toLowerCase(Locale.ROOT)) || seen.size()>128)throw new IOException("Duplicate or too many entries");
                if(e.isDirectory()){
                    if(!path.matches("media/|materials/([a-z][a-z0-9_-]{0,31}/(textures/)?)?") || zip.read()!=-1)throw new IOException("Invalid directory");
                    continue;
                }
                int limit;
                if(path.equals("pack.json"))limit=4096;
                else if(path.startsWith("media/") && StudioAsset.validName(path.substring(6))){
                    if(!StudioAsset.video(path))limit=StudioAsset.MAX_BYTES;
                    else{
                        if(++count>64)throw new IOException("Too many files");
                        long max=limits==null?StudioAsset.MAX_VIDEO:Math.min(StudioAsset.MAX_VIDEO,limits.videoKiB*1024L);
                        long size=0;
                        try(var out=assets==null?OutputStream.nullOutputStream():Files.newOutputStream(assets.resolve(path.substring(6)),StandardOpenOption.CREATE_NEW,NOFOLLOW_LINKS)){
                            byte[] buffer=new byte[65536];
                            for(int n;(n=zip.read(buffer))!=-1;){
                                if((size+=n)>max || (movies+=n)>StudioAsset.MAX_VIDEO)throw new IOException("Video quota");
                                out.write(buffer,0,n);
                            }
                        }
                        if(size<33)throw new IOException("Short video");
                        continue;
                    }
                }
                else if(path.matches("materials/[\\p{L}0-9_-][\\p{L}0-9 _-]{0,40}\\.json"))limit=StudioSequence.DOCUMENT_BYTES;
                else if(path.matches("materials/[a-z][a-z0-9_-]{0,31}/(material\\.json|effect\\.rfx|textures/[a-z0-9_-]{1,32}\\.png)"))
                    limit=path.endsWith(".png")?StudioAsset.MAX_BYTES:path.endsWith(".rfx")?8192:4096;
                else throw new IOException("Unexpected path");
                limit=(int)Math.min(limit,StudioAsset.MAX_BYTES-total);
                byte[] content=zip.readNBytes(limit+1);
                if(content.length==0 || content.length>limit)throw new IOException("Invalid entry size");
                total+=content.length;
                if(path.equals("pack.json")){
                    var meta=Json.parse(UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(content)).toString(),4096);
                    if(!meta.keySet().equals(Set.of("format","name")) || !meta.get("format").toString().equals("1"))throw new IOException("Unsupported pack");
                    title=Json.str(meta,"name");
                    if(title.isBlank() || !title.matches("[^\\p{Cntrl}§]{1,48}"))throw new IOException("Invalid pack name");
                }else{
                    if(++count>64)throw new IOException("Too many files");
                    if(path.endsWith("/material.json"))manifests.put(path.split("/")[1],content);
                    if(path.endsWith("/effect.rfx"))programs.put(path.split("/")[1],content);
                    sink.write(path,content);
                }
            }
        }
        if(title==null || count==0)throw new IOException("Empty pack");
        var warnings=new ArrayList<String>();
        if(!manifests.keySet().equals(programs.keySet()))throw new IOException("Missing material.json or effect.rfx");
        for(var entry:manifests.entrySet()){
            var id=entry.getKey();
            try{
                var result=StudioPackage.inspectSource(entry.getValue(),programs.get(id));
                for(var field:result.unused())warnings.add(id+"."+field);
            }catch(RuntimeException invalid){throw new IOException("Invalid Studio material "+id,invalid);}
        }
        return new Summary(title,count,total+movies,List.copyOf(warnings));
    }

    public static Summary install(Path root,byte[] data,Limits limits,boolean commands)throws IOException{
        if(data.length>StudioAsset.MAX_BYTES)throw new IOException();
        var path=Files.createTempFile(root,".studio-",".zip");
        try{Files.write(path,data);return install(root,path,limits,commands);}
        finally{Files.deleteIfExists(path);}
    }
    public static Summary install(Path root,Path source,Limits limits,boolean commands)throws IOException{
        validate(source);
        var materials=StudioMaterial.directory(root);
        var media=StudioAsset.directory(root,true);
        var temp=Files.createTempDirectory(materials.getParent(),".incoming-");
        try{
            var staged=StudioMaterial.directory(temp);
            var assets=StudioAsset.directory(temp,true);
            var summary=unpack(Files.newInputStream(source,NOFOLLOW_LINKS),assets,limits,(path,bytes)->{
                if(path.startsWith("media/")){
                    StudioAsset.install(temp,path.substring(6),bytes,path.endsWith(".glb")?limits.modelKiB:limits.mediaKiB,
                        limits.files,limits.bytes,limits.pixels,limits.models);
                }else{
                    var file=staged.resolve(path.substring(10));
                    Files.createDirectories(file.getParent());
                    Files.write(file,bytes,StandardOpenOption.CREATE_NEW,NOFOLLOW_LINKS);
                }
            });
            var moves=new LinkedHashMap<Path,Path>();
            for(String file:StudioAsset.catalog(temp))moves.put(assets.resolve(file),media.resolve(file));
            try(var entries=Files.list(staged)){
                for(var folder:entries.filter(p->Files.isDirectory(p,NOFOLLOW_LINKS)).toList()){
                    var id=folder.getFileName().toString();
                    var pack=StudioPackage.disk(temp,new StudioPackage.Entry(id,"").file());
                    if(pack.pixels()!=null && pack.pixels().length>limits.pixels || pack.data().asset().size()>limits.mediaKiB*1024)throw new IOException("Effect too large");
                    try(var paths=Files.walk(folder)){
                        if(paths.filter(Files::isRegularFile).count()!=(pack.definition().texture()==null?2:3))throw new IOException("Unexpected files");
                    }
                    moves.put(folder,materials.resolve(id));
                }
            }
            for(String file:StudioMaterial.files(temp)){
                var composition=StudioMaterial.read(temp,file);
                for(var cue:composition.layers()){
                    if(cue.command()!=null && !commands)throw new SecurityException();
                    if(cue.effect()!=null && cue.effect().binding()!=null && cue.effect().binding().file()!=null){
                        var ref=cue.effect().binding().file();
                        if(!StudioAsset.load(temp,ref.name()).asset().equals(ref))throw new IOException("Missing dependency");
                    }
                }
                moves.put(staged.resolve(file),materials.resolve(file));
            }
            synchronized(StudioAsset.class){
                synchronized(StudioMaterial.class){
                    publish(moves,media,materials,summary,limits);
                }
            }
            return summary;
        }finally{
            try(var tree=Files.walk(temp)){
                for(var path:tree.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
            }
        }
    }
    public static synchronized void original(Path root,String name,Path path,Limits limits)throws IOException{
        if(!StudioAsset.validName(name) || !StudioAsset.video(name) || Files.size(path)>limits.videoKiB*1024L)throw new IOException();
        var media=StudioAsset.directory(root,true);
        synchronized(StudioAsset.class){
            synchronized(StudioMaterial.class){
                long size=Files.size(path);
                long count=1;
                try(var entries=Files.list(media)){
                    for(var file:entries.toList())if(Files.isRegularFile(file,NOFOLLOW_LINKS)){
                        count++;
                        if(StudioAsset.video(file.getFileName().toString()))size+=Files.size(file);
                    }
                }
                if(count>limits.files || size>limits.videos)throw new IOException("Video quota");
                Files.move(path,media.resolve(name));
            }
        }
    }
    private static void publish(Map<Path,Path> moves,Path media,Path materials,Summary summary,Limits limits)throws IOException{
        long videos=0;
        for(var path:moves.keySet())if(StudioAsset.video(path.getFileName().toString()))videos+=Files.size(path);
        long bytes=summary.bytes-videos;
        long count=summary.files;
        for(var dir:List.of(media,materials)){
            try(var tree=Files.walk(dir,4)){
                var it=tree.iterator();
                while(it.hasNext()){
                    var p=it.next();
                    if(Files.isRegularFile(p,NOFOLLOW_LINKS)){if(StudioAsset.video(p.getFileName().toString()))videos+=Files.size(p);else bytes+=Files.size(p);count++;}
                }
            }
        }
        if(videos>limits.videos || bytes>limits.bytes || count>limits.files)throw new IOException("Library quota");
        for(var dest:moves.values())if(Files.exists(dest,NOFOLLOW_LINKS))throw new FileAlreadyExistsException(dest.getFileName().toString());
        var done=new ArrayDeque<Map.Entry<Path,Path>>();
        try{
            for(var move:moves.entrySet()){
                Files.move(move.getKey(),move.getValue());
                done.push(move);
            }
        }catch(IOException failure){
            for(var move:done)try{Files.move(move.getValue(),move.getKey());}catch(IOException rollback){failure.addSuppressed(rollback);}
            throw failure;
        }
    }
}
