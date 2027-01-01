package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;
import javax.imageio.ImageIO;
import static java.nio.charset.StandardCharsets.UTF_8;

/** PNG sprite sheets are independent of original video playback. */
final class StudioVideo {
    private static final int W=160,H=90,MAX=120;
    private final BufferedImage sheet=new BufferedImage(1440,1440,BufferedImage.TYPE_INT_ARGB);
    private int count;
    private void add(BufferedImage image)throws IOException{
        if(image==null || count>=MAX)throw new IOException("Invalid frame count");
        var g=sheet.createGraphics();
        try{
            double scale=Math.min((double)W/image.getWidth(),(double)H/image.getHeight());
            int w=Math.max(1,(int)Math.round(scale*image.getWidth())),h=Math.max(1,(int)Math.round(scale*image.getHeight()));
            g.drawImage(image,count%9*W+(W-w)/2,count/9*H+(H-h)/2,w,h,null);
            count++;
        }finally{g.dispose();}
    }
    static StudioImport sequence(List<Path> paths,int max)throws Exception{
        if(paths.size()>MAX)throw new IOException("Too many frames");
        var video=new StudioVideo();
        long bytes=0;
        for(var path:paths.stream().sorted().toList()){
            if(!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".png") ||
                (bytes+=Files.size(path))>StudioAsset.MAX_BYTES)throw new IOException("Expected PNG sequence");
            var frame=StudioImport.read(path,10240);
            video.add(ImageIO.read(new ByteArrayInputStream(frame.bytes())));
        }
        return video.pack(paths.stream().sorted().findFirst().orElseThrow().getFileName().toString().replaceFirst("[0-9]*[.][pP][nN][gG]$",""),max);
    }
    static final class MissingCodec extends IOException{}
    static Set<String> formats(){return StudioAsset.FORMATS;}
    private static void write(ZipOutputStream zip,String path,byte[] bytes)throws IOException{
        zip.putNextEntry(new ZipEntry(path));zip.write(bytes);zip.closeEntry();
    }
    private StudioImport pack(String title,int max)throws IOException{
        var png=new ByteArrayOutputStream();
        ImageIO.write(sheet,"png",png);
        byte[] texture=png.toByteArray();
        String id="clip_"+Hashes.sha256(texture).substring(0,16);
        String label=title.strip().replaceAll("[^\\p{L}0-9 _-]","_");
        if(label.isEmpty())label=id;
        label=label.substring(0,Math.min(label.length(),40));
        var meta=new StudioPackage.Definition(1,id,label,"Rivet Studio",count*100,16,9,List.of(),"textures/frames.png");
        String code="""
            float f=mod(floor(time*10+.0001),%d);
            vec2 cell=vec2(mod(f,9),floor(f/9));
            vec2 uv=cell*vec2(160,90)+vec2(.5)+(p*.5+.5)*vec2(159,89);
            return tex(uv/1440);
            """.formatted(count);
        var out=new ByteArrayOutputStream();
        try(var zip=new ZipOutputStream(out)){
            write(zip,"pack.json",Json.GSON.toJson(Map.of("format",1,"name",label)).getBytes(UTF_8));
            String path="materials/"+id+"/";
            write(zip,path+"material.json",Json.GSON.toJson(meta).getBytes(UTF_8));
            write(zip,path+"effect.rfx",code.getBytes(UTF_8));
            write(zip,path+"textures/frames.png",texture);
        }
        return StudioImport.pack(label,out.toByteArray(),max);
    }
}
