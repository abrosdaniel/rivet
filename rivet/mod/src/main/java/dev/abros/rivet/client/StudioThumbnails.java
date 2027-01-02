package dev.abros.rivet.client;

import com.mojang.blaze3d.platform.NativeImage;
import dev.abros.rivet.core.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;

/** An editor-only cache. At most one preview decoder, separate from playback. */
final class StudioThumbnails {
    private record Key(StudioAsset file,int ms){}
    private static final LinkedHashMap<Key,ResourceLocation> images=new LinkedHashMap<>(64,.75f,true);
    private static boolean busy;
    private static int generation;
    static void clear(){
        generation++;
        var manager=Minecraft.getInstance().getTextureManager();
        images.values().forEach(manager::release);images.clear();
    }
    static void draw(GuiGraphics g,StudioAsset file,int ms,int x,int y){
        var movie=StudioSkyShader.movie(file);
        if(movie==null)return;
        var key=new Key(file,Math.clamp(ms,0,movie.duration-1)/500*500);
        var id=images.get(key);
        if(id!=null){g.blit(id,x,y,32,18,0,0,64,36,64,36);return;}
        if(busy)return;
        busy=true;
        int session=generation;
        Thread.ofVirtual().name("Rivet timeline thumbnail").start(()->{
            byte[] data=null;
            try{data=movie.thumbnail(key.ms);}
            catch(java.io.IOException e){com.mojang.logging.LogUtils.getLogger().debug("Thumbnail unavailable",e);}
            byte[] pixels=data;
            Minecraft.getInstance().execute(()->{
                busy=false;
                if(session!=generation || pixels==null || StudioSkyShader.movie(file)!=movie)return;
                var png=new NativeImage(64,36,false);
                var buffer=java.nio.ByteBuffer.wrap(pixels).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                for(int i=0;i<64*36;i++)png.setPixelRGBA(i%64,i/64,buffer.getInt());
                var texture=ResourceLocation.fromNamespaceAndPath("rivet","timeline/"+file.hash()+"/"+key.ms);
                MapTextureUpload.install(texture,null,png,t->t.setFilter(true,false));
                images.put(key,texture);
                if(images.size()>128)Minecraft.getInstance().getTextureManager().release(images.pollFirstEntry().getValue());
            });
        });
    }
}
