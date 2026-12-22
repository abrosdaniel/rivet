package dev.abros.rivet.client;

import com.mojang.blaze3d.platform.NativeImage;
import dev.abros.rivet.core.skins.SkinTransfers;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ScreenEvent;

/** Real decoder/texture manager plus rejection and reconnect ownership, without a production profile. */
@EventBusSubscriber(modid="rivet",value=Dist.CLIENT)
public final class SkinPipelineHarness {
    private static int step,generation;private static long deadline;
    private static CompletableFuture<ResourceLocation> skin,cape,wings,bad;
    private static CompletableFuture<ResourceLocation> legacy;
    private static final Map<Integer,CompletableFuture<ResourceLocation>> sizes=new LinkedHashMap<>();
    private static final List<CompletableFuture<ResourceLocation>> burst=new ArrayList<>();
    private static SkinTransfers transfers;
    private static SkinTexturePipeline pipeline;
    private static byte[] skinPng;
    private static int uploads;
    private static CompletableFuture<Void> pixelParity;
    private static CompletableFuture<ResourceLocation> fairB;
    private static final List<String> fairOrder=new ArrayList<>();

    @SubscribeEvent public static void render(ScreenEvent.Render.Post event){
        if(System.getenv("RIVET_SKIN_PIPELINE")==null||step==99)return;
        var mc=Minecraft.getInstance();
        try{
            if(step==0){
                if(!(mc.screen instanceof TitleScreen))return;
                deadline=System.currentTimeMillis()+90000;
                pixelParity=CompletableFuture.runAsync(SkinPipelineHarness::verifyDecodedPixels);
                skinPng=png(false,false);
                skin=SkinClient.preview(skinPng);cape=SkinClient.capePreview(png(true,false));wings=SkinClient.capePreview(png(true,true));
                bad=SkinClient.preview(new byte[33]);
                legacy=SkinClient.preview(png(1024,false,false,true));
                for(int size:new int[]{64,128,256,512})sizes.put(size,SkinClient.preview(png(size,false,false,false)));
                check(!skin.isDone(),"Preview decoded/uploaded synchronously on the render thread");
                step=1;return;
            }
            check(System.currentTimeMillis()<deadline,"Skin pipeline timeout at "+step);
            if(step==1){
                if(!skin.isDone()||!cape.isDone()||!wings.isDone()||!bad.isDone()||!legacy.isDone()||!pixelParity.isDone()||sizes.values().stream().anyMatch(f->!f.isDone()))return;
                pixelParity.join();
                var skinId=skin.join();var capeId=cape.join();var wingsId=wings.join();
                check(bad.isCompletedExceptionally(),"Malformed PNG accepted");
                var skinPixels=pixels(skinId);check(skinPixels.getWidth()==1024&&skinPixels.getHeight()==1024,"HD skin was downsampled");
                check(pixels(capeId).getHeight()==512,"HD cape dimensions changed");
                check(SkinClient.elytraTexture(capeId,null).equals(ResourceLocation.withDefaultNamespace("textures/entity/elytra.png")),"Empty wing area removed vanilla elytra");
                check(SkinClient.elytraTexture(wingsId,null)==null,"Textured HD wing area ignored");
                check((skinPixels.getPixelRGBA(8*16,8*16)>>>24)==255,"Base skin alpha not normalized");
                check((skinPixels.getPixelRGBA(40*16,8*16)>>>24)==0,"Transparent outer layer lost");
                for(var entry:sizes.entrySet())check(pixels(entry.getValue().join()).getWidth()==entry.getKey(),"Skin resolution changed: "+entry.getKey());
                check(pixels(legacy.join()).getHeight()==1024,"Legacy HD skin was not expanded");
                mc.setScreen(new PreviewScreen(skinId));
                transfers=new SkinTransfers(32L*1024*1024,64,8*1024*1024);
                pipeline=new SkinTexturePipeline(transfers,()->generation,decoded->{uploads++;return null;});
                for(int i=0;i<64;i++){
                    var lease=transfers.reserve("burst-"+i,skinPng.length);System.arraycopy(skinPng,0,lease.bytes(),0,skinPng.length);
                    burst.add(pipeline.decode(lease,null,false,generation,null));
                }
                check(burst.stream().anyMatch(CompletableFuture::isCancelled),"Bounded worker queue did not reject excess work");
                step=2;return;
            }
            if(step==2){
                check(transfers.reservedBytes()<=32L*1024*1024,"Compressed admission exceeded");
                check(pipeline.decodedBytes()<=SkinTexturePipeline.DECODED_LIMIT,"Decoded admission exceeded");
                if(pipeline.decodedBytes()<1024L*1024*4)return;
                // Do not upload: a reconnect must release completed and in-progress HD allocations.
                generation++;pipeline.reset();step=3;return;
            }
            if(step==4){
                if(pipeline.decodedBytes()<SkinTexturePipeline.DECODED_LIMIT)return;
                step=5;
            }
            pipeline.pump();
            if(step==5){
                if(!fairB.isDone())return;
                fairB.join();check(fairOrder.indexOf("b")<=2,"One owner starved another owner's HD upload: "+fairOrder);
                check(burst.stream().anyMatch(f->!f.isDone()),"Fairness test did not retain other pending work");
                generation++;pipeline.reset();step=6;return;
            }
            if(pipeline.decodedBytes()!=0||transfers.reservedBytes()!=0||burst.stream().anyMatch(f->!f.isDone()))return;
            if(step==3){
                check(uploads==0,"Old connection uploaded stale images");verifyFace(event.getGuiGraphics());
                pipeline.close();burst.clear();
                pipeline=new SkinTexturePipeline(transfers,()->generation,decoded->{uploads++;return null;});
                var budgetField=SkinTexturePipeline.class.getDeclaredField("decodedBudget");budgetField.setAccessible(true);
                var held=((SkinDecodeBudget)budgetField.get(pipeline)).reserve(SkinTexturePipeline.DECODED_LIMIT);
                for(int i=0;i<16;i++){
                    var lease=transfers.reserve("a","fair-a-"+i,skinPng.length);System.arraycopy(skinPng,0,lease.bytes(),0,skinPng.length);
                    var job=pipeline.decode(lease,null,false,generation,null);job.thenRun(()->fairOrder.add("a"));burst.add(job);
                }
                var lease=transfers.reserve("b","fair-b",skinPng.length);System.arraycopy(skinPng,0,lease.bytes(),0,skinPng.length);
                fairB=pipeline.decode(lease,null,false,generation,null);fairB.thenRun(()->fairOrder.add("b"));burst.add(fairB);
                held.close();step=4;return;
            }
            check(pipeline.queued()==0,"Inflight admission retained after upload/reset");
            var incoming=SkinClient.class.getDeclaredField("incoming");incoming.setAccessible(true);
            check(((SkinTransfers)incoming.get(null)).reservedBytes()==0,"Preview PNG lease retained after decode");
            var real=SkinClient.class.getDeclaredField("pipeline");real.setAccessible(true);
            check(((SkinTexturePipeline)real.get(null)).decodedBytes()==0,"Uploaded preview retained decode admission");
            System.out.println("RIVET_SKIN_PIPELINE_OK: async 64/128/256/512/1024 + legacy skin/cape preview and actual face, full-pixel RGBA/indexed/gray/16-bit parity, alpha/elytra, malformed PNG, queue rejection, reconnect cleanup, byte caps, fair decode/upload owner order="+fairOrder);
            pipeline.close();step=99;mc.stop();
        }catch(Throwable failure){System.out.println("RIVET_SKIN_PIPELINE_FAILED step="+step);failure.printStackTrace();if(pipeline!=null)pipeline.close();step=99;mc.stop();}
    }

    private static NativeImage pixels(ResourceLocation id){var texture=Minecraft.getInstance().getTextureManager().getTexture(id);check(texture instanceof DynamicTexture,"Preview bypassed texture manager");return ((DynamicTexture)texture).getPixels();}
    private static void check(boolean value,String message){if(!value)throw new IllegalStateException(message);}
    private static void verifyDecodedPixels(){
        try{
            for(int width:new int[]{64,128,256,512,1024}){
                comparePixels(width,width,false,java.awt.image.BufferedImage.TYPE_INT_ARGB);
                comparePixels(width,width/2,false,java.awt.image.BufferedImage.TYPE_INT_ARGB);
                comparePixels(width,width/2,true,java.awt.image.BufferedImage.TYPE_INT_ARGB);
            }
            for(int type:new int[]{java.awt.image.BufferedImage.TYPE_INT_RGB,java.awt.image.BufferedImage.TYPE_BYTE_INDEXED,
                    java.awt.image.BufferedImage.TYPE_BYTE_GRAY,java.awt.image.BufferedImage.TYPE_USHORT_GRAY}){
                comparePixels(64,64,false,type);comparePixels(64,32,false,type);comparePixels(64,32,true,type);
            }
            byte[] corrupt=png(64,false,false,false);corrupt[29]^=1;
            try(var ignored=SkinTextureDecoder.decode(corrupt,false,64,64)){throw new IllegalStateException("Native decoder accepted a bad PNG CRC");}
            catch(java.io.IOException expected){}
            System.out.println("RIVET_SKIN_PIXELS_OK: 27 full-image skin/cape/legacy and colour-format comparisons, corrupted CRC rejected");
        }catch(Exception failure){throw new CompletionException(failure);}
    }
    private static void comparePixels(int width,int height,boolean cape,int type)throws Exception{
        var source=new java.awt.image.BufferedImage(width,height,type);
        for(int y=0;y<height;y++)for(int x=0;x<width;x++){
            int alpha=switch((x+y)%3){case 0->0;case 1->0x80;default->0xff;};
            source.setRGB(x,y,alpha<<24|((x*31+y*7)&255)<<16|((x*11+y*29)&255)<<8|((x*43+y*13)&255));
        }
        var bytes=new java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(source,"PNG",bytes);byte[] png=bytes.toByteArray();
        byte[] normalized=cape?dev.abros.rivet.core.skins.CapeImage.normalize(png,8*1024*1024):dev.abros.rivet.core.skins.SkinImage.normalize(png,8*1024*1024);
        var expected=javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(normalized));
        try(var actual=SkinTextureDecoder.decode(png,cape,width,height)){
            check(actual.getWidth()==expected.getWidth()&&actual.getHeight()==expected.getHeight(),"Pixel parity dimensions differ");
            for(int y=0;y<actual.getHeight();y++)for(int x=0;x<actual.getWidth();x++){
                int rgba=actual.getPixelRGBA(x,y),argb=(rgba&0xff00ff00)|((rgba&255)<<16)|((rgba>>>16)&255);
                if(argb!=expected.getRGB(x,y))throw new IllegalStateException("Pixel parity at "+width+"x"+height+" cape="+cape+" type="+type+" x="+x+" y="+y);
            }
        }
    }
    private static byte[] png(boolean cape,boolean wings)throws Exception{return png(1024,cape,wings,false);}
    private static byte[] png(int w,boolean cape,boolean wings,boolean legacy)throws Exception{
        int h=cape||legacy?w/2:w,k=w/64;var image=new java.awt.image.BufferedImage(w,h,java.awt.image.BufferedImage.TYPE_INT_ARGB);
        for(int y=0;y<h;y++)for(int x=0;x<w;x++){
            int color=0xff2266aa;
            if(cape&&x>=22*k&&x<46*k&&y<22*k)color=wings?0xffaabb33:0;
            if(!cape&&x>=32*k&&y<16*k)color=0;
            image.setRGB(x,y,color);
        }
        var bytes=new java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(image,"PNG",bytes);return bytes.toByteArray();
    }
    private static void verifyFace(GuiGraphics g){
        g.flush();var mc=Minecraft.getInstance();double scale=mc.getWindow().getGuiScale();
        try(var stack=org.lwjgl.system.MemoryStack.stackPush()){
            var pixel=stack.malloc(4);org.lwjgl.opengl.GL33C.glReadPixels((int)(40*scale),mc.getMainRenderTarget().height-1-(int)(40*scale),1,1,org.lwjgl.opengl.GL33C.GL_RGBA,org.lwjgl.opengl.GL33C.GL_UNSIGNED_BYTE,pixel);
            check(Math.abs(Byte.toUnsignedInt(pixel.get(0))-0x22)<3&&Math.abs(Byte.toUnsignedInt(pixel.get(1))-0x66)<3&&Math.abs(Byte.toUnsignedInt(pixel.get(2))-0xaa)<3,"Actual HD face renderer did not use the decoded skin");
        }
    }
    private static final class PreviewScreen extends Screen implements RivetUiScreen {
        final ResourceLocation skin;
        PreviewScreen(ResourceLocation skin){super(Component.literal("Skin pipeline fixture"));this.skin=skin;}
        @Override public void render(GuiGraphics g,int mx,int my,float partial){g.fill(0,0,width,height,0xff222222);PlayerFaceRenderer.draw(g,new PlayerSkin(skin,null,null,null,PlayerSkin.Model.WIDE,false),20,20,64);}
    }
}
