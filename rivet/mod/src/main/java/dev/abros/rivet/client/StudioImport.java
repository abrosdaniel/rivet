package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import javax.sound.sampled.*;
import net.minecraft.client.sounds.JOrbisAudioStream;

/** Convert local files on a worker. Validate GLB or convert images and audio before transfer. */
record StudioImport(String name,byte[] bytes,String details,Path source,long size,String hash) {
    StudioImport(String name,byte[] bytes,String details){this(name,bytes,details,null,bytes.length,name.endsWith(".rivetpack")?Hashes.sha256(bytes):null);}
    private static final int LIMIT=StudioAsset.MAX_BYTES;
    private static final List<String> formats=java.util.stream.Stream.concat(
        java.util.stream.Stream.of("png","jpg","jpeg","webp","wav","ogg","glb","rivetpack"),StudioVideo.formats().stream()).toList();
    static boolean video(String name){return StudioVideo.formats().contains(extension(name));}
    static boolean accepts(String name){return formats.contains(extension(name));}
    private static String extension(String name){return name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);}
    static Path choose(String label){
        try(var stack=org.lwjgl.system.MemoryStack.stackPush()){
            var patterns=stack.mallocPointer(formats.size()+2);
            for(String format:formats)patterns.put(stack.UTF8("*."+format));
            patterns.put(stack.UTF8("*.json")).put(stack.UTF8("*.rivetstudio")).flip();
            var file=org.lwjgl.util.tinyfd.TinyFileDialogs.tinyfd_openFileDialog(label,null,patterns,"Studio",false);
            return file==null?null:Path.of(file);
        }
    }
    private static String warnings(StudioPack.Summary summary){
        if(summary.warnings().isEmpty())return "";
        return "\n! "+summary.warnings().getFirst()+(summary.warnings().size()>1?" +"+(summary.warnings().size()-1):"")
            +" · "+Client.text("studio.unusedParam");
    }
    static StudioImport pack(String base,byte[] raw,int max)throws IOException{
        if(raw.length>max)throw new IOException("Pack too large");
        var info=StudioPack.inspect(raw);
        return new StudioImport(base.substring(0,Math.min(50,base.length()))+".rivetpack",raw,
            info.name()+" · "+info.files()+" · "+((info.bytes()+1023)/1024)+" KiB"+warnings(info));
    }
    static StudioImport read(Path path,int kib)throws Exception{return read(path,kib,2097152);}
    static StudioImport read(Path path,int kib,int pixels)throws Exception{
        return read(path,kib,pixels,null);
    }
    static StudioImport read(Path path,int kib,int pixels,Path root)throws Exception{
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new IOException();
        String file=path.getFileName().toString(),ext=extension(file);
        String base=file.substring(0,file.lastIndexOf('.')).strip().replaceAll("[^\\p{L}0-9 _-]","_");
        if(base.isEmpty() || base.length()>60 || !accepts(file))throw new IOException();
        if(StudioVideo.formats().contains(ext) || ext.equals("rivetpack")){
            long size=Files.size(path);
            if(size<33 || size>kib*1024L)throw new IOException();
            String details;
            if(ext.equals("rivetpack")){
                var summary=StudioPack.inspect(path);
                details=summary.name()+" · "+summary.files()+warnings(summary);
            }else{
                var movie=new StudioMovie(StudioCodec.find(root),path,base+"."+ext);
                details=StudioDesk.time(movie.duration)+" · "+movie.width+"×"+movie.height;
            }
            return new StudioImport(base+"."+ext,null,details,path,size,Hashes.sha256(path));
        }
        byte[] raw;
        try(var in=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){raw=in.readNBytes(LIMIT+1);}
        if(raw.length>LIMIT)throw new IOException();
        int max=Math.min(StudioAsset.MAX_BYTES,kib*1024);
        if(ext.equals("glb")){
            if(raw.length>max)throw new IOException("Model too large");
            var model=StudioModel.decode(raw,StudioModel.HARD);
            return new StudioImport(base+".glb",raw,"GLB · "+model.triangles+" △ · "+model.animations.size()+" ▶");
        }
        if(ext.equals("ogg") || ext.equals("wav"))return sound(base,raw,ext,max);
        if(ext.equals("png"))raw=dev.abros.rivet.core.skins.PngPixels.pixelsOnly(raw);
        if(ext.equals("webp")){
            try(var data=io.github.humbleui.skija.Data.makeFromBytes(raw);
                var codec=io.github.humbleui.skija.Codec.makeFromData(data)){
                dimensions(codec.getImageInfo().getWidth(),codec.getImageInfo().getHeight());
                if(codec.getFrameCount()>1)throw new IOException();
                try(var image=io.github.humbleui.skija.Image.makeFromEncoded(raw);
                    var png=image.encodeToData(io.github.humbleui.skija.EncodedImageFormat.PNG)){
                    raw=png.getBytes();
                }
            }catch(LinkageError unavailable){throw new IOException("WebP decoder not available",unavailable);}
        }
        try(var stream=new javax.imageio.stream.MemoryCacheImageInputStream(new ByteArrayInputStream(raw))){
            var reader=ImageIO.getImageReadersByFormatName(ext.startsWith("jp")?"jpeg":"png").next();
            BufferedImage original;
            try{
                reader.setInput(stream,true,true);
                dimensions(reader.getWidth(0),reader.getHeight(0));
                original=reader.read(0);
            }finally{reader.dispose();}
            int w=original.getWidth(),h=original.getHeight();
            double scale=Math.min(1,Math.min((pixels<=2097152?2048d:8192d)/Math.max(w,h),Math.sqrt((double)pixels/w/h)));
            for(int i=0;i<24;i++,scale*=.8){
                int x=Math.max(1,(int)(w*scale)),y=Math.max(1,(int)(h*scale));
                var scaled=new BufferedImage(x,y,BufferedImage.TYPE_INT_ARGB);
                var g=scaled.createGraphics();
                try{
                    g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.drawImage(original,0,0,x,y,null);
                }finally{g.dispose();}
                var out=new ByteArrayOutputStream();
                ImageIO.write(scaled,"png",out);
                if(out.size()<=max)return new StudioImport(base+".png",out.toByteArray(),w+"×"+h+" → "+x+"×"+y);
            }
        }
        throw new IOException();
    }
    private static void dimensions(int w,int h)throws IOException{
        if(w<=0 || h<=0 || w>8192 || h>8192 || (long)w*h>16777216)throw new IOException();
    }
    private static StudioImport sound(String base,byte[] raw,String ext,int max)throws Exception{
        AudioFormat f;
        byte[] samples;
        if(ext.equals("ogg")){
            try(var audio=new JOrbisAudioStream(new ByteArrayInputStream(raw))){
                f=audio.getFormat();
                ByteBuffer b=audio.read(LIMIT+1);
                samples=new byte[b.remaining()];b.get(samples);
            }
        }else try(var audio=AudioSystem.getAudioInputStream(new ByteArrayInputStream(raw))){
            var source=audio.getFormat();
            if(source.getChannels()<1 || source.getChannels()>2 || source.getSampleRate()>96000)throw new IOException();
            f=new AudioFormat(source.getSampleRate(),16,source.getChannels(),true,false);
            try(var pcm=AudioSystem.getAudioInputStream(f,audio)){samples=pcm.readNBytes(LIMIT+1);}
        }
        int channels=f.getChannels(),rate=(int)f.getSampleRate();
        if(channels<1 || channels>2 || rate<8000 || rate>96000 || samples.length>=LIMIT+1)throw new IOException();
        int frames=samples.length/(channels*2);
        if(frames<rate/10)throw new IOException();
        int hz=(int)Math.min(Math.min(rate,48000),(long)((max-44)/2)*rate/frames);
        if(hz<8000)throw new IOException();
        int count=(int)((long)frames*hz/rate);
        var src=ByteBuffer.wrap(samples).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        var out=ByteBuffer.allocate(44+count*2).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(0x46464952).putInt(36+count*2).putInt(0x45564157).putInt(0x20746d66).putInt(16)
            .putShort((short)1).putShort((short)1).putInt(hz).putInt(hz*2).putShort((short)2)
            .putShort((short)16).putInt(0x61746164).putInt(count*2);
        int start=0;
        for(int i=1;i<=count;i++){
            int end=(int)((long)i*frames/count)*channels,sum=0;
            for(int j=start;j<end;j++)sum+=src.get(j);
            out.putShort((short)(sum/(end-start)));start=end;
        }
        StudioPcm.sampleRate(out.array());
        return new StudioImport(base+".wav",out.array(),hz+" Hz · "+StudioDesk.time((int)(count*1000L/hz)));
    }
}
