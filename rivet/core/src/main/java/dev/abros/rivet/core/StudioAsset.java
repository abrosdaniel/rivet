package dev.abros.rivet.core;

import dev.abros.rivet.core.skins.PngPixels;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;

/** Immutable identity of a media file. Only the server resolves a file name. */
public record StudioAsset(String name,String hash,long size,int width,int height,Integer rate) {
    public StudioAsset(String name,String hash,long size,int width,int height){this(name,hash,size,width,height,null);}
    // A reserved identifier outside the server filename alphabet keeps user files independent.
    public static final String CHIME="@rivet-chime-v1.wav";
    public static final long MAX_VIDEO=16L<<30;
    public static final Set<String> FORMATS=Set.of("mov","mp4","m4v","mkv","webm","avi","gif","flv","mpg","mpeg","ts","wmv");
    public static boolean video(String name){return name!=null && name.contains(".") && FORMATS.contains(name.substring(name.lastIndexOf('.')+1));}
    public boolean video(){return video(name);}
    public long memoryBytes(){return video()?0:size;}
    public boolean model(){return name.endsWith(".glb");}
    public boolean program(){return StudioPackage.isFile(name);}
    public boolean audio(){return rate!=null;}
    public static final int MAX_BYTES=64*1024*1024, MAX_FILES=64, TOTAL_BYTES=256*1024*1024, MAX_PIXELS=16*1024*1024;
    public static final int PART=16384;
    public StudioAsset {
        Hashes.check(hash);
        if(!(StudioPackage.isFile(name) || CHIME.equals(name) || validName(name)) || size<33 || size>(video(name)?MAX_VIDEO:MAX_BYTES))throw new IllegalArgumentException("Invalid media");
        if(StudioPackage.isFile(name) || name.endsWith(".glb") || video(name)){
            if(rate!=null || width!=0 || height!=0)throw new IllegalArgumentException();
        }else if(rate!=null){
            if(!name.endsWith(".wav") || rate<8000 || rate>48000 || width!=0 || height!=0 || (size&1)!=0 || size<44+rate/5)
                throw new IllegalArgumentException("Invalid audio");
        }else if(!name.endsWith(".png") || width<1 || height<1 || width>8192 || height>8192 || (long)width*height>MAX_PIXELS)
            throw new IllegalArgumentException("Invalid image");
    }
    public static boolean validName(String name){
        return name!=null && name.matches("[\\p{L}0-9_-][\\p{L}0-9 _-]{0,59}\\.[a-z0-9]{2,4}") && (video(name) || name.matches(".*\\.(png|wav|glb)"));
    }
    private static Path directory(Path root)throws IOException{return directory(root,false);}
    static Path directory(Path root,boolean create)throws IOException{
        var dir=root.toRealPath();
        for(String part:List.of("rivet","studio","media")){
            dir=dir.resolve(part);
            if(create && Files.notExists(dir,LinkOption.NOFOLLOW_LINKS))Files.createDirectory(dir);
            if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new IOException("Missing media directory");
        }
        return dir;
    }
    public static List<String> catalog(Path root)throws IOException{
        try(var stream=Files.list(directory(root,true))){
            return stream.filter(p->validName(p.getFileName().toString()) && Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))
                .map(p->p.getFileName().toString()).sorted().limit(4096).toList();
        }
    }
    public record Data(StudioAsset asset,byte[] bytes,Path path){
        public Data(StudioAsset asset,byte[] bytes){this(asset,bytes,null);}
    }
    public static Data load(Path root,String name)throws IOException{
        if(StudioPackage.isFile(name))return StudioPackage.disk(root,name).data();
        if(CHIME.equals(name)){
            try(var stream=StudioAsset.class.getResourceAsStream("/rivet/studio/chime-v1.wav")){
                if(stream==null)throw new IOException("Missing bundled chime");
                return audioData(name,stream.readNBytes(MAX_BYTES+1));
            }
        }
        if(!validName(name))throw new IOException("Invalid media name");
        var path=directory(root).resolve(name);
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new IOException("Missing image");
        if(video(name)){
            long length=Files.size(path);
            if(length<33 || length>MAX_VIDEO)throw new IOException("Video size");
            return new Data(new StudioAsset(name,Hashes.sha256(path),length,0,0),null,path);
        }
        try(var stream=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){
            var input=stream.readNBytes(MAX_BYTES+1);
            if(input.length>MAX_BYTES)throw new IOException("Oversized image");
            if(name.endsWith(".glb"))return new Data(new StudioAsset(name,Hashes.sha256(input),input.length,0,0),input);
            if(name.endsWith(".wav"))return audioData(name,input);
            byte[] png=PngPixels.pixelsOnly(input);
            var header=ByteBuffer.wrap(png);
            var image=new StudioAsset(name,Hashes.sha256(png),png.length,header.getInt(16),header.getInt(20));
            return new Data(image,png);
        }
    }
    /** Validate and publish only complete files. Existing names are never replaced. */
    public static void install(Path root,String name,byte[] input,int kib,int files)throws IOException{
        install(root,name,input,kib,files,Long.MAX_VALUE);
    }
    public static synchronized void install(Path root,String name,byte[] input,int kib,int files,long libraryBytes)throws IOException{
        install(root,name,input,kib,files,libraryBytes,MAX_PIXELS);
    }
    public static synchronized void install(Path root,String name,byte[] input,int kib,int files,long libraryBytes,int pixels)throws IOException{
        install(root,name,input,kib,files,libraryBytes,pixels,StudioModel.HARD);
    }
    public static synchronized void install(Path root,String name,byte[] input,int kib,int files,long libraryBytes,int pixels,StudioModel.Limits limits)throws IOException{
        if(!validName(name) || input.length<33 || input.length>Math.min(kib*1024,MAX_BYTES))throw new IOException("Invalid upload");
        if(video(name))throw new IOException("Use file upload");
        else if(name.endsWith(".glb"))StudioModel.decode(input,limits);
        else if(name.endsWith(".wav"))audioData(name,input);
        else{
            input=PngPixels.pixelsOnly(input);
            var b=ByteBuffer.wrap(input);
            if(input.length<24 || (long)b.getInt(16)*b.getInt(20)>pixels)throw new IOException("Image limit");
            new StudioAsset(name,Hashes.sha256(input),input.length,b.getInt(16),b.getInt(20)).decode(input);
        }
        var dir=directory(root,true);
        var target=dir.resolve(name);
        if(Files.exists(target,LinkOption.NOFOLLOW_LINKS))throw new FileAlreadyExistsException(name);
        long size=input.length;
        int count=0;
        if(size>libraryBytes)throw new IOException("Media limit");
        try(var stream=Files.newDirectoryStream(dir)){
            for(var file:stream){
                if(!validName(file.getFileName().toString()) || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))continue;
                if(++count>=Math.min(files,4096))throw new IOException("Media limit");
                if(video(file.getFileName().toString()))continue;
                if(Files.size(file)>libraryBytes-size)throw new IOException("Media limit");
                size+=Files.size(file);
            }
        }
        var tmp=Files.createTempFile(dir,".studio-",".part");
        try{
            Files.write(tmp,input,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
            Files.move(tmp,target);
        }finally{Files.deleteIfExists(tmp);}
    }
    private static Data audioData(String name,byte[] input)throws IOException{
        int rate=StudioPcm.sampleRate(input);
        return new Data(new StudioAsset(name,Hashes.sha256(input),input.length,0,0,rate),input);
    }
    public int[] decode(byte[] png)throws IOException{
        if(png.length!=size || !hash.equals(Hashes.sha256(png)))throw new IOException("Image changed");
        var clean=PngPixels.pixelsOnly(png);
        var header=ByteBuffer.wrap(clean);
        if(header.getInt(16)!=width || header.getInt(20)!=height)throw new IOException("Image size mismatch");
        try(var input=new javax.imageio.stream.MemoryCacheImageInputStream(new ByteArrayInputStream(clean))){
            var reader=ImageIO.getImageReadersByFormatName("png").next();
            try{
                reader.setInput(input,true,true);
                var decoded=reader.read(0);
                return decoded.getRGB(0,0,width,height,null,0,width);
            }finally{reader.dispose();}
        }
    }
    public static List<StudioAsset> manifest(List<StudioProject.Scene> scenes){
        var images=new LinkedHashMap<String,StudioAsset>();
        int bytes=0,pixels=0;
        for(var scene:scenes)for(var cue:scene.cues()){
            var image=cue.resource();
            if(image==null || Boolean.TRUE.equals(cue.disabled()))continue;
            var prior=images.putIfAbsent(image.hash,image);
            if(prior!=null){
                if(!prior.equals(image))throw new IllegalArgumentException("Conflicting image metadata");
                continue;
            }
            bytes+=image.memoryBytes();pixels+=image.width*image.height;
            if(images.size()>MAX_FILES || bytes>TOTAL_BYTES || pixels>MAX_PIXELS)throw new IllegalArgumentException("Media budget exceeded");
        }
        return List.copyOf(images.values());
    }
}
