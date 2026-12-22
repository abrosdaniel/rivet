package dev.abros.rivet.core;

import dev.abros.rivet.core.skins.PngPixels;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;

/** Immutable identity of a media file. Only the server resolves a file name. */
public record StudioAsset(String name,String hash,int size,int width,int height,Integer rate) {
    public StudioAsset(String name,String hash,int size,int width,int height){this(name,hash,size,width,height,null);}
    // A reserved identifier outside the server filename alphabet keeps user files independent.
    public static final String CHIME="@rivet-chime-v1.wav";
    public boolean program(){return StudioPackage.isFile(name);}
    public boolean audio(){return rate!=null;}
    public static final int MAX_BYTES=256*1024, MAX_FILES=8, TOTAL_BYTES=1024*1024, MAX_PIXELS=4*1024*1024;
    public static final int PART=16384;
    public StudioAsset {
        Hashes.check(hash);
        if(!(StudioPackage.isFile(name) || CHIME.equals(name) || validName(name)) || size<33 || size>MAX_BYTES)throw new IllegalArgumentException("Invalid media");
        if(StudioPackage.isFile(name)){
            if(rate!=null || width!=0 || height!=0)throw new IllegalArgumentException();
        }else if(rate!=null){
            if(!name.endsWith(".wav") || rate<8000 || rate>48000 || width!=0 || height!=0 || (size&1)!=0 || size<44+rate/5)
                throw new IllegalArgumentException("Invalid audio");
        }else if(!name.endsWith(".png") || width<1 || height<1 || width>2048 || height>2048 || (long)width*height>2097152)
            throw new IllegalArgumentException("Invalid image");
    }
    private static boolean validName(String name){
        return name!=null && name.matches("[\\p{L}0-9_-][\\p{L}0-9 _-]{0,59}\\.(png|wav)");
    }
    private static Path directory(Path root)throws IOException{
        var dir=root.toRealPath();
        for(String part:List.of("rivet","studio","media")){
            dir=dir.resolve(part);
            if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new IOException("Missing media directory");
        }
        return dir;
    }
    public static List<String> catalog(Path root)throws IOException{
        try(var stream=Files.list(directory(root))){
            return stream.filter(p->validName(p.getFileName().toString()) && Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))
                .limit(128).map(p->p.getFileName().toString()).sorted().toList();
        }
    }
    public record Data(StudioAsset asset,byte[] bytes){}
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
        try(var stream=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){
            var input=stream.readNBytes(MAX_BYTES+1);
            if(input.length>MAX_BYTES)throw new IOException("Oversized image");
            if(name.endsWith(".wav"))return audioData(name,input);
            byte[] png=PngPixels.pixelsOnly(input);
            var header=ByteBuffer.wrap(png);
            var image=new StudioAsset(name,Hashes.sha256(png),png.length,header.getInt(16),header.getInt(20));
            return new Data(image,png);
        }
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
            bytes+=image.size;pixels+=image.width*image.height;
            if(images.size()>MAX_FILES || bytes>TOTAL_BYTES || pixels>MAX_PIXELS)throw new IllegalArgumentException("Media budget exceeded");
        }
        return List.copyOf(images.values());
    }
}
