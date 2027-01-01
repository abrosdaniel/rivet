package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import java.util.*;
import java.io.*;
import java.util.concurrent.*;
import java.util.regex.*;
import net.minecraft.client.renderer.texture.DynamicTexture;

/** Pull decoded frames by PTS. A slow decoder discards stale frames, never advances the show. */
final class StudioMovieFrames {
    final StudioMovie movie;
    private static final Pattern TIME=Pattern.compile("pts_time:([0-9.eE+-]+)");
    private static final Semaphore slots=new Semaphore(8);
    private final Map<UUID,Stream> clips=new LinkedHashMap<>(8,.75f,true);
    private Stream displayed;
    private int uploaded=-1;
    private java.nio.ByteBuffer pixels;
    int frame(){return uploaded;}
    StudioMovieFrames(StudioMovie movie){this.movie=movie;}
    private DynamicTexture texture;
    void sweep(){
        clips.values().removeIf(stream->{
            if(stream.active())return false;
            stream.close();return true;
        });
        if(clips.isEmpty() && texture!=null)close();
    }
    void close(){
        clips.values().forEach(Stream::close);clips.clear();
        if(texture!=null)texture.close();
        texture=null;displayed=null;uploaded=-1;pixels=null;
    }
    private final class Stream {
        volatile int target;
        volatile long used=System.nanoTime();
        volatile boolean closed;
        volatile Process process;
        volatile int pts=-1;
        byte[] current;
        Stream(int ms){
            target=ms;
            Thread.ofVirtual().name("Rivet video").start(this::run);
        }
        void close(){
            closed=true;
            var p=process;
            if(p!=null)p.destroyForcibly();
        }
        boolean active(){return !closed && System.nanoTime()-used<2_000_000_000L;}
        void run(){
            if(!slots.tryAcquire()){closed=true;return;}
            try{
                int length=movie.width*movie.height*4;
                byte[] next=new byte[length];
                while(active()){
                    int start=Math.max(0,target-250);
                    var p=movie.frames(start);
                    process=p;
                    var times=new ArrayBlockingQueue<Integer>(64);
                    var reader=Thread.ofVirtual().name("Rivet timestamps").start(()->{
                        try(var lines=p.errorReader()){
                            for(String line;(line=lines.readLine())!=null;){
                                if(!line.contains("showinfo"))continue;
                                var match=TIME.matcher(line);
                                if(match.find())times.put(start+(int)Math.round(1000*Double.parseDouble(match.group(1))));
                            }
                        }catch(Exception ignored){}
                    });
                    try(var input=p.getInputStream()){
                        int previous=start;
                        while(active()){
                            if(input.readNBytes(next,0,length)!=length){
                                while(active() && target>=previous)Thread.sleep(12);
                                break;
                            }
                            Integer ms=times.poll(2,TimeUnit.SECONDS);
                            if(ms==null)throw new IOException("Missing video timestamp");
                            while(active() && target>=previous && ms>target && current!=null)Thread.sleep(3);
                            if(!active() || target<previous || target-ms>1200)break;
                            previous=ms;
                            synchronized(this){
                                byte[] old=current;current=next;pts=ms;
                                next=old==null?new byte[length]:old;
                            }
                        }
                    }finally{reader.interrupt();p.destroyForcibly();p.waitFor();process=null;}
                }
            }catch(Exception ignored){}
            finally{closed=true;slots.release();}
        }
    }
    boolean select(net.minecraft.client.renderer.ShaderInstance shader,StudioEffect.Sample sample){
        int ms=Math.clamp(sample.elapsed(),0,movie.duration-1);
        var stream=clips.get(sample.clip());
        if(stream==null || stream.closed){
            stream=new Stream(ms);
            clips.put(sample.clip(),stream);
            if(clips.size()>8)clips.remove(clips.keySet().iterator().next()).close();
        }
        stream.target=ms;stream.used=System.nanoTime();
        if(stream.pts<0)return false;
        if(displayed==stream && uploaded==stream.pts)return true;
        if(texture==null){
            texture=new DynamicTexture(movie.width,movie.height,false);
            texture.setFilter(true,false);
            shader.setSampler("MaterialTexture",texture.getId());
        }
        synchronized(stream){
            if(pixels==null)pixels=java.nio.ByteBuffer.allocateDirect(stream.current.length);
            pixels.clear().put(stream.current).flip();
            displayed=stream;uploaded=stream.pts;
        }
        texture.bind();
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_ROW_LENGTH,0);
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_SKIP_ROWS,0);
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_SKIP_PIXELS,0);
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_ALIGNMENT,4);
        org.lwjgl.opengl.GL11.glTexSubImage2D(org.lwjgl.opengl.GL11.GL_TEXTURE_2D,0,0,0,movie.width,movie.height,
            org.lwjgl.opengl.GL11.GL_RGBA,org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE,pixels);
        return true;
    }
}
