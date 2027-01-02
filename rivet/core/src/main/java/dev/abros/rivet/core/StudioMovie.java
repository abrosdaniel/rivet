package dev.abros.rivet.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/** The decoder only reads an already verified local file. No playlists, URLs or server options. */
public final class StudioMovie {
    public final int width,height,duration;
    public final boolean audio;
    private final Path file;
    private final List<String> input;
    public StudioMovie(Path executable,Path file,String name)throws IOException,InterruptedException{
        if(!StudioAsset.validName(name) || !StudioAsset.video(name) || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid movie");
        this.file=file;
        String format=switch(name.substring(name.lastIndexOf('.')+1)){
            case "mp4","mov","m4v" -> "mov";
            case "webm","mkv" -> "matroska";
            case "mpg","mpeg" -> "mpeg";
            case "ts" -> "mpegts";
            case "wmv" -> "asf";
            default -> name.substring(name.lastIndexOf('.')+1);
        };
        input=List.of(executable.toAbsolutePath().toString(),"-nostdin","-hide_banner","-nostats","-max_alloc","268435456",
            "-threads","4","-max_pixels","16777216","-protocol_whitelist","file","-f",format);
        var probe=process(0,false,"-map","0:V:0","-frames:v","1","-f","null","-");
        var timeout=CompletableFuture.delayedExecutor(20,TimeUnit.SECONDS);
        timeout.execute(()->{if(probe.isAlive())probe.destroyForcibly();});
        String info;
        try(var stream=probe.getErrorStream()){
            info=new String(stream.readNBytes(131072),java.nio.charset.StandardCharsets.UTF_8);
            if(!probe.waitFor(1,TimeUnit.SECONDS) || probe.exitValue()!=0)throw new IOException("Video probe");
        }finally{if(probe.isAlive())probe.destroyForcibly();}
        int output=info.indexOf("Output #0");
        var size=Pattern.compile("Video:[^\\r\\n]*?\\b(\\d{1,5})x(\\d{1,5})\\b").matcher(info.substring(Math.max(output,0)));
        var length=Pattern.compile("Duration: (\\d+):(\\d+):(\\d+\\.\\d+)").matcher(info);
        if(output<0 || !size.find() || !length.find())throw new IOException("Unknown movie dimensions or duration");
        width=Integer.parseInt(size.group(1));height=Integer.parseInt(size.group(2));
        if(width<1 || height<1 || width>8192 || height>8192 || (long)width*height>StudioAsset.MAX_PIXELS)throw new IOException("Video dimensions");
        double seconds=Double.parseDouble(length.group(1))*3600+Double.parseDouble(length.group(2))*60+Double.parseDouble(length.group(3));
        if(seconds*1000>StudioSequence.MAX_TIME)throw new IOException("Timeline limit");
        duration=Math.max(100,(int)Math.round(seconds*1000));
        audio=info.substring(0,output).contains(" Audio: ");
    }
    private Process process(long ms,boolean quiet,String... args)throws IOException{
        var cmd=new ArrayList<>(input);
        if(ms>0)cmd.addAll(List.of("-ss",java.math.BigDecimal.valueOf(ms,3).toPlainString()));
        cmd.addAll(List.of("-i",file.toAbsolutePath().toString()));
        cmd.addAll(List.of(args));
        var builder=new ProcessBuilder(cmd);
        if(quiet)builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        return builder.start();
    }
    public byte[] thumbnail(int ms)throws IOException{
        var process=process(Math.clamp(ms,0,duration-1),true,"-map","0:V:0","-frames:v","1","-threads","1",
            "-vf","scale=64:36:force_original_aspect_ratio=decrease,pad=64:36:(ow-iw)/2:(oh-ih)/2","-pix_fmt","rgba","-f","rawvideo","pipe:1");
        CompletableFuture.delayedExecutor(8,TimeUnit.SECONDS).execute(()->{if(process.isAlive())process.destroyForcibly();});
        try(var stream=process.getInputStream()){
            var pixels=stream.readNBytes(64*36*4);
            if(pixels.length!=64*36*4)throw new IOException("Incomplete timeline frame");
            return pixels;
        }finally{if(process.isAlive())process.destroyForcibly();}
    }
    public Process frames(int ms)throws IOException{
        return process(ms,false,"-map","0:V:0","-vf","scale="+width+":"+height+",showinfo=checksum=0","-fps_mode","passthrough",
            "-threads","1","-pix_fmt","rgba","-f","rawvideo","pipe:1");
    }
    public Process sound(long ms)throws IOException{
        return process(ms,true,"-map","0:a:0","-ac","2","-ar","48000","-f","s16le","pipe:1");
    }
    public StudioPackage material(StudioAsset asset){
        var def=new StudioPackage.Definition(1,"clip_movie","Video","Rivet",duration,16,Math.clamp(16d*height/width,.1,256),List.of(),"textures/frames.png");
        return new StudioPackage(def,StudioRfx.compile("return tex(p*.5+.5);",List.of(),true),new StudioAsset.Data(asset,null,file),new int[0]);
    }
}
