package dev.abros.rivet.client;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import java.util.*;
import dev.abros.rivet.core.PerformanceMetrics;

/** Resource-pack-aware head portraits, bounded in memory and work. */
final class MapMobIcons {
 private record Icon(ResourceLocation texture,int x,int y,int width,int height,long updated,dev.abros.rivet.core.map.MapMemoryBudget.Lease[] memory){}
 private static final LinkedHashMap<UUID,Icon> CACHE=new LinkedHashMap<>(64,.75f,true);
 private static final LinkedHashMap<UUID,Long> RETRY=new LinkedHashMap<>();
 private static int budget=2;private static long serial,spentNanos;
 private static TextureTarget captureTarget;private static dev.abros.rivet.core.map.MapMemoryBudget.Lease[] captureMemory;
 private static final long FRAME_BUDGET_NANOS=2_000_000;
 static void beginFrame(){budget=2;spentNanos=0;}
 static void clear(){for(var icon:CACHE.values())release(icon);CACHE.clear();RETRY.clear();if(captureTarget!=null||captureMemory!=null)try(var state=new MapPortraitState()){releaseTarget();}}
 private static void release(Icon icon){try{Minecraft.getInstance().getTextureManager().release(icon.texture());}finally{MapDerivedMemory.close(icon.memory());}}
 private static void releaseTarget(){try{if(captureTarget!=null)captureTarget.destroyBuffers();}finally{captureTarget=null;if(captureMemory!=null){MapDerivedMemory.close(captureMemory);captureMemory=null;}}}
 static boolean draw(GuiGraphics g,LivingEntity entity,int x,int y){
  long now=net.minecraft.Util.getMillis();var icon=CACHE.get(entity.getUUID());
  if((icon==null||now-icon.updated()>5000)&&budget>0&&spentNanos<FRAME_BUDGET_NANOS&&now>=RETRY.getOrDefault(entity.getUUID(),0L)&&MapFrameWork.admit(dev.abros.rivet.core.map.MapWorkBudget.Kind.PORTRAIT)){budget--;long started=System.nanoTime();Icon next;try{next=bake(g,entity,now);}finally{long elapsed=System.nanoTime()-started;spentNanos+=elapsed;MapFrameWork.charge(dev.abros.rivet.core.map.MapWorkBudget.Kind.PORTRAIT,elapsed);}if(next!=null){if(icon!=null)release(icon);icon=next;CACHE.put(entity.getUUID(),icon);RETRY.remove(entity.getUUID());while(CACHE.size()>256){var key=CACHE.keySet().iterator().next();release(CACHE.remove(key));}}else{RETRY.put(entity.getUUID(),now+5000);while(RETRY.size()>256)RETRY.remove(RETRY.keySet().iterator().next());}}
  if(icon==null)return false;
  float scale=12f/Math.max(icon.width(),icon.height());g.pose().pushPose();try{g.pose().translate(x-icon.width()*scale/2,y-icon.height()*scale/2,0);g.pose().scale(scale,scale,1);RenderSystem.enableBlend();RenderSystem.defaultBlendFunc();g.blit(icon.texture(),0,0,(float)icon.x(),(float)icon.y(),icon.width(),icon.height(),128,128);}finally{g.pose().popPose();}return true;
 }
 private static Icon bake(GuiGraphics caller,LivingEntity entity,long now){
  long bakeStarted=PerformanceMetrics.start();var mc=Minecraft.getInstance();dev.abros.rivet.core.map.MapMemoryBudget.Lease[] memory=null;boolean published=false;
  try(var state=new MapPortraitState()){
  memory=MapDerivedMemory.reserve(null,65536,65536);if(memory==null)return null;
  caller.flush();
  NativeImage pixels=null;boolean failed=false;
  RenderSystem.backupProjectionMatrix();var model=RenderSystem.getModelViewStack();model.pushMatrix();model.identity();RenderSystem.applyModelViewMatrix();
  try{
   if(captureTarget==null){captureMemory=MapDerivedMemory.reserve(null,131072);if(captureMemory==null)return null;long targetStarted=PerformanceMetrics.start();captureTarget=new TextureTarget(128,128,true,Minecraft.ON_OSX);PerformanceMetrics.end("client.map.radar.target",targetStarted);}
   var target=captureTarget;
   RenderSystem.disableScissor();RenderSystem.setShaderColor(1,1,1,1);RenderSystem.setProjectionMatrix(new Matrix4f().setOrtho(0,128,128,0,1000,21000),VertexSorting.ORTHOGRAPHIC_Z);
   var headParts=MapMobHeads.of(entity);if(headParts==null)return null;
   var poses=new LinkedHashMap<net.minecraft.client.model.geom.ModelPart,net.minecraft.client.model.geom.PartPose>();for(var part:headParts.parts())part.getAllParts().forEach(p->poses.putIfAbsent(p,p.storePose()));
   try{poses.keySet().forEach(net.minecraft.client.model.geom.ModelPart::resetPose);float[] bounds=MapMobHeads.bounds(headParts.parts());if(!Float.isFinite(bounds[0]))return null;
   float size=110f/Math.max(.1f,Math.max(bounds[3]-bounds[0],bounds[4]-bounds[1]));
   for(int attempt=0;attempt<4;attempt++){
    RenderSystem.colorMask(true,true,true,true);RenderSystem.depthMask(true);target.setClearColor(0,0,0,0);target.clear(Minecraft.ON_OSX);target.bindWrite(true);var gui=new GuiGraphics(mc,mc.renderBuffers().bufferSource());gui.pose().translate(64,64,-11000);gui.pose().scale(size,size,-size);if(sideView(entity))gui.pose().mulPose(new Quaternionf().rotationY(.6f));gui.pose().translate(-(bounds[0]+bounds[3])/2,-(bounds[1]+bounds[4])/2,-(bounds[2]+bounds[5])/2);
    com.mojang.blaze3d.platform.Lighting.setupForFlatItems();var buffer=gui.bufferSource().getBuffer(net.minecraft.client.renderer.RenderType.entityCutoutNoCull(headParts.texture()));for(var part:headParts.parts())part.render(gui.pose(),buffer,15728880,net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY);gui.flush();
    long readStarted=PerformanceMetrics.start();pixels=new NativeImage(128,128,false);RenderSystem.bindTexture(target.getColorTextureId());pixels.downloadTexture(0,false);pixels.flipY();PerformanceMetrics.end("client.map.radar.readback",readStarted);long scanStarted=PerformanceMetrics.start();int left=128,top=128,right=-1,bottom=-1;
    for(int py=0;py<128;py++)for(int px=0;px<128;px++)if((pixels.getPixelRGBA(px,py)>>>24)>8){left=Math.min(left,px);top=Math.min(top,py);right=Math.max(right,px);bottom=Math.max(bottom,py);}
    PerformanceMetrics.end("client.map.radar.alpha",scanStarted);if(right<0){pixels.close();pixels=null;return null;}
    if((left<2||top<2||right>125||bottom>125)&&attempt<3){pixels.close();pixels=null;size*=.5f;continue;}
    // Llama/camel model parts combine the face and a long neck in the same cube set.
    if(entity instanceof net.minecraft.world.entity.animal.horse.Llama||entity instanceof net.minecraft.world.entity.animal.camel.Camel){bottom=top+(int)Math.ceil((bottom-top+1)*(entity instanceof net.minecraft.world.entity.animal.camel.Camel?.27f:.46f))-1;left=128;right=-1;for(int py=top;py<=bottom;py++)for(int px=0;px<128;px++)if((pixels.getPixelRGBA(px,py)>>>24)>8){left=Math.min(left,px);right=Math.max(right,px);}if(right<left)return null;}
    var id=ResourceLocation.fromNamespaceAndPath("rivet","map/radar/model_"+(serial++));MapTextureUpload.install(id,null,pixels,value->{});pixels=null;published=true;return new Icon(id,left,top,right-left+1,bottom-top+1,now,memory);
   }
   return null;
   }finally{poses.forEach(net.minecraft.client.model.geom.ModelPart::loadPose);com.mojang.blaze3d.platform.Lighting.setupFor3DItems();}
  }catch(RuntimeException failure){failed=true;com.mojang.logging.LogUtils.getLogger().debug("Unable to draw map portrait for {}",entity.getType());return null;}
  finally{if(pixels!=null)pixels.close();if(failed)releaseTarget();RenderSystem.restoreProjectionMatrix();model.popMatrix();RenderSystem.applyModelViewMatrix();}
  }finally{if(!published&&memory!=null)MapDerivedMemory.close(memory);PerformanceMetrics.end("client.map.radar.bake",bakeStarted);}
 }
 private static boolean sideView(LivingEntity entity){return entity instanceof net.minecraft.world.entity.animal.AbstractFish||entity instanceof net.minecraft.world.entity.animal.horse.AbstractHorse||entity instanceof net.minecraft.world.entity.animal.Dolphin||entity instanceof net.minecraft.world.entity.animal.Parrot||entity instanceof net.minecraft.world.entity.animal.Turtle||entity instanceof net.minecraft.world.entity.animal.frog.Tadpole||entity instanceof net.minecraft.world.entity.animal.armadillo.Armadillo;}
 private MapMobIcons(){}
}
