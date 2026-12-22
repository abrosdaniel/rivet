package dev.abros.rivet.client;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.*;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.GameRenderer;
import dev.abros.rivet.core.NativeLayout;
import dev.abros.rivet.core.map.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import java.util.*;

/** A bounded HUD view of the same explored tiles and personal markers as the world map. */
final class Minimap {
 static final KeyMapping EXPAND=new KeyMapping("key.rivet.minimapExpand",org.lwjgl.glfw.GLFW.GLFW_KEY_Z,"key.categories.rivet");
 static NativeLayout.Box bounds=new NativeLayout.Box(0,0,0,0);
 private static final ResourceLocation TEXTURE=ResourceLocation.fromNamespaceAndPath("rivet","map/minimap");
 private static dev.abros.rivet.core.map.MapMemoryBudget.Lease[] textureMemory;
 private static DynamicTexture texture;private static int imageSide;private static long nextUpdate,drawn,terrainSignature=Long.MIN_VALUE;
 private static boolean composing;private static volatile long generation;
 record Area(int x,int z,int side,int step,String dimension,int band){
  int sample(int[] pixels,int wx,int wz){
   int px=Math.floorDiv(wx-x,step),pz=Math.floorDiv(wz-z,step);
   return px<0||pz<0||px>=side||pz>=side?0:pixels[pz*side+px];
  }
 }
 private static int[] displayedColors;
 private static long displayedStyle;
 private record Prepared(NativeImage image,int[] colors,MapMemoryBudget.Lease[] memory,Area area,long signature,long owner,long style,int fallback) implements AutoCloseable {
  @Override public void close(){try{image.close();}finally{MapDerivedMemory.close(memory);}}
 }
 private static Prepared prepared;
 // Geometry belongs to the uploaded pixels, never to an in-flight composition.
 private static Area displayed;
 private static MinimapProjection projection;private static final MinimapMotion motion=new MinimapMotion();
 private static int textureBand=MapLayer.SURFACE;private static int textureSide,textureX,textureZ,pixelStep;private static String textureDimension="";private static final Map<UUID,double[]> hits=new LinkedHashMap<>();
 static void invalidate(){nextUpdate=0;}
 static void reset(){generation++;composing=false;if(prepared!=null){prepared.close();prepared=null;}if(texture!=null)Minecraft.getInstance().getTextureManager().release(TEXTURE);texture=null;if(textureMemory!=null){MapDerivedMemory.close(textureMemory);textureMemory=null;}displayed=null;displayedColors=null;imageSide=0;projection=null;motion.reset();textureSide=0;textureDimension="";nextUpdate=drawn=0;terrainSignature=Long.MIN_VALUE;hits.clear();bounds=new NativeLayout.Box(0,0,0,0);EXPAND.setDown(false);}
 static boolean visible(){var mc=Minecraft.getInstance();return MapSettings.INSTANCE.enabled&&WorldMapClient.ready()&&mc.player!=null&&!mc.options.hideGui&&(!mc.getDebugOverlay().showDebugScreen()||HudSettings.INSTANCE.debug)&&(mc.screen==null||mc.screen instanceof ChatScreen||mc.screen instanceof HudInteractionScreen);}
 static void draw(GuiGraphics g,boolean preview){long timing=dev.abros.rivet.core.PerformanceMetrics.start();try{UiCanvas.scoped(g,()->drawContents(g,preview));}finally{dev.abros.rivet.core.PerformanceMetrics.end("client.minimap.draw",timing);}}
 private static void drawContents(GuiGraphics g,boolean preview){
  hits.clear();if(!preview&&!visible()){bounds=new NativeLayout.Box(0,0,0,0);return;}
  var mc=Minecraft.getInstance();var s=MapSettings.INSTANCE;var captions=captions();int wanted=(int)Math.round(s.size*(!preview&&EXPAND.isDown()?1.6:1));
  int side=Math.max(32,Math.min(wanted,Math.min(HudViewport.width(g)-16,HudViewport.height(g)-40-captions.size()*11)));var hud=MapSettings.INSTANCE.hud;
  bounds=HudPlacement.fit(HudViewport.width(g),HudViewport.height(g),side,side+(captions.isEmpty()?0:captions.size()*11+6),hud.mapAnchorX,hud.mapAnchorY,hud.mapOffsetX,hud.mapOffsetY);side=bounds.width();
  float partial=mc.getTimer().getGameTimeDeltaPartialTick(true);var position=mc.player==null?net.minecraft.world.phys.Vec3.ZERO:mc.player.getPosition(partial);
  double cx=position.x,cz=position.z;float yaw=mc.player==null?0:mc.player.getViewYRot(partial);long now=net.minecraft.Util.getMillis();
  double speed=mc.player==null||preview?0:Math.hypot(mc.player.getX()-mc.player.xo,mc.player.getZ()-mc.player.zo);
  double base=s.zoom*(mc.level!=null&&MapCaves.layer(mc.level.dimension().location().toString()).cave()?MapCaves.options().zoom():1);double zoom=motion.update(base,speed,now,AccessibilityScreen.animations());projection=new MinimapProjection(cx,cz,zoom,yaw,s.rotate);
  imageSide=side;String dimension=mc.level==null?"minecraft:overworld":mc.level.dimension().location().toString();
  int span=(int)Math.ceil(side/zoom*1.42)+64;int step=1<<MapDetail.level(zoom,HudViewport.scale());int maxSide=MapDerivedMemory.minimapSide();while(step*maxSide<span)step*=2;int pixels=64;while(pixels<maxSide&&pixels*step<span)pixels*=2;
  boolean resized=textureSide!=pixels||pixelStep!=step;
  textureSide=pixels;pixelStep=step;
  double margin=side/zoom*.71;
  int band=MapCaves.layer(dimension).band();boolean moved=band!=textureBand||resized||!dimension.equals(textureDimension)||cx-margin<textureX||cz-margin<textureZ||cx+margin>=textureX+textureSide*pixelStep||cz+margin>=textureZ+textureSide*pixelStep;
  if(moved){textureX=(int)Math.floor(cx/pixelStep)*pixelStep-textureSide*pixelStep/2;textureZ=(int)Math.floor(cz/pixelStep)*pixelStep-textureSide*pixelStep/2;textureDimension=dimension;textureBand=band;terrainSignature=Long.MIN_VALUE;}
  uploadPrepared();
  if(moved||now>=nextUpdate){update();nextUpdate=now+100;}
  int x=bounds.x(),y=bounds.y();if(!s.round)UiHudSurface.shadow(g,x,y,side,side,s.opacity);surface(g,x,y,side,s.round,s.opacity);
  if(WorldMapClient.ready()&&mc.level!=null){int radius=side/2-2;
   MapTerritories.minimap(g,projection,dimension,x,y,side,s.round);
   MapIntegrationLayers.minimap(g,projection,dimension,x,y,side,s.round);
   long markerTiming=dev.abros.rivet.core.PerformanceMetrics.start();
   try{var counts=new LinkedHashMap<Long,Integer>();nearestMarkers(cx,cz,dimension,base).forEach(m->{double px=projection.screenX(m.x()+.5,m.z()+.5),py=projection.screenY(m.x()+.5,m.z()+.5);{var pinned=MinimapProjection.pin(px,py,radius,s.round);px=pinned[0];py=pinned[1];double mx=x+imageSide/2d+px,my=y+imageSide/2d+py;counts.merge((Math.round(mx)<<32)|(Math.round(my)&0xffffffffL),1,Integer::sum);g.pose().pushPose();g.pose().translate(mx,my,0);g.pose().scale(MapRenderSettings.INSTANCE.markerScale,MapRenderSettings.INSTANCE.markerScale,1);UiKit.rounded(g,-7,-7,14,14,3,UiKit.surface());UiKit.ring(g,-7,-7,14,14,3,m.color());if(m.icon().equals("none"))MapGlyphs.initial(g,m.name(),0,0,12,m.color());else MapGlyphs.marker(g,m.icon(),-6,-6,12);g.pose().popPose();hits.put(m.id(),new double[]{mx,my});}});
    counts.forEach((point,count)->{
     if(count>1)g.drawCenteredString(UiFont.get(),Integer.toString(count),(int)(point>>32)+4,point.intValue()-8,UiKit.text());
    });
   }finally{dev.abros.rivet.core.PerformanceMetrics.end("client.minimap.markers",markerTiming);}
   var target=DirectionCue.target();if(MapLayers.visible(MapLayers.Layer.ROUTE,true)&&MapSettings.INSTANCE.hud.directionMap&&target!=null&&target.dimension().equals(dimension)){double px=projection.screenX(target.x()+.5,target.z()+.5),py=projection.screenY(target.x()+.5,target.z()+.5);var pinned=MinimapProjection.pin(px,py,radius,s.round);px=pinned[0];py=pinned[1];UiIcons.draw(g,MapGlyphs.icon("navigate"),x+side/2+(int)Math.round(px)-6,y+side/2+(int)Math.round(py)-6,UiKit.accent());}
  }
  MapRadar.minimap(g,projection,x,y,side,s.round);
  MapSharedOverlay.minimap(g,projection,x,y,side,s.round);
  MapPlayerArrow.minimap(g,x+side/2,y+side/2,s.rotate?-180:yaw,side);
  float compassScale=Math.clamp(side/160f,.5f,1.25f);
  for(int i=0;i<4;i++){
   String letter=Client.tr("map.compass."+List.of("north","east","south","west").get(i)).getString();
   double wx=cx+(i==1?1:i==3?-1:0),wz=cz+(i==2?1:i==0?-1:0);
   double inset=2+Math.max(UiFont.get().width(letter),UiFont.get().lineHeight)*compassScale/2;
   var compass=MinimapProjection.compass(projection.screenX(wx,wz),projection.screenY(wx,wz),side/2d-inset,s.round);
   g.pose().pushPose();g.pose().translate(x+side/2d+compass[0],y+side/2d+compass[1],0);g.pose().scale(compassScale,compassScale,1);
   UiCanvas.text(g,UiFont.get(),letter,-UiFont.get().width(letter)/2,-4,0xfff4f4f4,true);g.pose().popPose();
  }
  if(preview&&!WorldMapClient.ready())g.drawCenteredString(UiFont.get(),Client.text("map.minimap"),x+side/2,y+side/2+16,UiKit.text());
  if(!captions.isEmpty()){g.pose().pushPose();g.pose().translate(x,y+side+2,0);UiHudSurface.panel(g,side,captions.size()*11+4,s.opacity);for(int n=0;n<captions.size();n++){String text=captions.get(n);float factor=Math.min(1,(side-8f)/Math.max(1,UiFont.get().width(text)));g.pose().pushPose();g.pose().translate(side/2f,3+n*11,0);g.pose().scale(factor,factor,1);UiCanvas.text(g,UiFont.get(),text,-UiFont.get().width(text)/2,0,UiKit.text(),false);g.pose().popPose();}g.pose().popPose();}
  drawn=now;
 }
 static List<MapMarker> nearestMarkers(double cx,double cz,String dimension,double zoom){long began=dev.abros.rivet.core.PerformanceMetrics.start();try{var s=MapSettings.INSTANCE;if(WorldMapClient.displayedMarkers().isEmpty()||zoom<MapRenderSettings.INSTANCE.markerMinZoom)return List.of();var visibility=WorldMapClient.markerVisibility(true);return NearestSelection.select(WorldMapClient.displayedMarkers(),64,m->m.dimension().equals(dimension)&&visibility.test(m)&&(!m.death()||s.deathMinimap),m->Math.hypot(m.x()-cx,m.z()-cz));}finally{dev.abros.rivet.core.PerformanceMetrics.end("client.minimap.select",began);}}
 static List<String> captions(){var out=new ArrayList<String>();var s=MapSettings.INSTANCE;var mc=Minecraft.getInstance();if(s.coordinates){out.add(dev.abros.rivet.network.DimensionLabels.name(mc.level==null?"minecraft:overworld":mc.level.dimension().location().toString()).getString()+" · "+(mc.player==null?"0, 64, 0":mc.player.getBlockX()+", "+mc.player.getBlockY()+", "+mc.player.getBlockZ()));}if(MapCaves.options().showTop()&&mc.level!=null&&MapCaves.layer(mc.level.dimension().location().toString()).cave())out.add(MapCaves.label(mc.level.dimension().location().toString()));if(s.biome)out.add(mc.level==null||mc.player==null?Client.text("ui.biome_885e508c"):mc.level.getBiome(mc.player.blockPosition()).unwrapKey().map(k->Component.translatable("biome."+k.location().getNamespace()+"."+k.location().getPath().replace('/','.')).getString()).orElse(Client.text("ui.biome_885e508c")));if(s.time){long minutes=mc.level==null?720:Math.floorMod(mc.level.getDayTime()+6000,24000)*1440/24000;out.add(String.format(Locale.ROOT,"%02d:%02d",minutes/60,minutes%60));}if(s.weather)out.add(mc.level==null||!mc.level.isRaining()?Client.text("ui.clear_ad1732f5"):mc.level.isThundering()?Client.text("ui.thunderstorm_3bec9ce3"):Client.text("ui.rain_aad03f21"));return out;}
 /** Frame geometry moves continuously; this world-aligned colour cache refreshes independently. */
 private static void surface(GuiGraphics g,int x,int y,int side,boolean round,float opacity){
  g.flush();RenderSystem.enableBlend();RenderSystem.defaultBlendFunc();RenderSystem.setShaderColor(1,1,1,opacity);
  RenderSystem.setShader(GameRenderer::getPositionColorShader);var matrix=g.pose().last().pose();
  var border=Tesselator.getInstance().begin(VertexFormat.Mode.TRIANGLE_FAN,DefaultVertexFormat.POSITION_COLOR);
  border.addVertex(matrix,x+side/2f,y+side/2f,0).setColor(UiKit.border());
  int segments=round?96:4;double radius=side/2d;
  for(int n=0;n<=segments;n++){var edge=edge(n,segments,radius,round);border.addVertex(matrix,(float)(x+radius+edge[0]),(float)(y+radius+edge[1]),0).setColor(UiKit.border());}
  BufferUploader.drawWithShader(border.buildOrThrow());
  if(texture==null||displayed==null||(!displayed.dimension().equals(textureDimension)||displayed.band()!=textureBand)){RenderSystem.setShaderColor(1,1,1,1);RenderSystem.disableBlend();return;}
  RenderSystem.setShaderTexture(0,TEXTURE);RenderSystem.setShader(GameRenderer::getPositionTexShader);
  var terrain=Tesselator.getInstance().begin(VertexFormat.Mode.TRIANGLE_FAN,DefaultVertexFormat.POSITION_TEX);
  vertex(terrain,matrix,x+radius,y+radius,0,0);
  for(int n=0;n<=segments;n++){var edge=edge(n,segments,radius-1.5,round);vertex(terrain,matrix,x+radius+edge[0],y+radius+edge[1],edge[0],edge[1]);}
  BufferUploader.drawWithShader(terrain.buildOrThrow());RenderSystem.setShaderColor(1,1,1,1);RenderSystem.disableBlend();
 }
 private static double[] edge(int n,int segments,double r,boolean round){if(round){double angle=-2*Math.PI*n/segments;return new double[]{Math.cos(angle)*r,Math.sin(angle)*r};}return switch(n%4){case 0->new double[]{-r,-r};case 1->new double[]{-r,r};case 2->new double[]{r,r};default->new double[]{r,-r};};}
 private static void vertex(BufferBuilder builder,org.joml.Matrix4f matrix,double x,double y,double dx,double dy){builder.addVertex(matrix,(float)x,(float)y,0).setUv((float)((projection.worldX(dx,dy)-displayed.x())/(displayed.side()*displayed.step())),(float)((projection.worldZ(dx,dy)-displayed.z())/(displayed.side()*displayed.step())));}
 private static void update(){
  if(composing||prepared!=null)return;
  var images=new HashMap<WorldMapClient.TileKey,MapTerrainCache.Image>();boolean retained=false;
  try{
  int detail=Math.min(4,Integer.numberOfTrailingZeros(pixelStep)),side=16>>detail;
  long signature=Objects.hash(UiKit.surface(),textureX,textureZ,textureSide,pixelStep,textureDimension,textureBand);
  if(WorldMapClient.ready()){
   var view=new MapViewport();view.center(textureX+textureSide*pixelStep/2d,textureZ+textureSide*pixelStep/2d);
   for(var key:WorldMapClient.visibleTiles(new MapLayer(textureDimension,textureBand),view,textureSide*pixelStep,textureSide*pixelStep)){
    var image=MapTerrainCache.image(key,detail);if(image!=null){images.put(key,image.retain());signature+=31L*key.hashCode()+image.revision();}
   }
  }
  if(images.isEmpty()&&displayed!=null&&displayed.dimension().equals(textureDimension)&&displayed.band()==textureBand&&displayed.x()==textureX&&displayed.z()==textureZ&&displayed.step()==pixelStep&&displayed.side()==textureSide)return;
  if(signature==terrainSignature&&new Area(textureX,textureZ,textureSide,pixelStep,textureDimension,textureBand).equals(displayed))return;
  int startX=textureX,startZ=textureZ,size=textureSide,step=pixelStep,fallback=UiKit.surface();String dimension=textureDimension;int band=textureBand;
  var memory=MapDerivedMemory.reserve(null,4L*size*size,4L*size*size,4L*size*size);if(memory==null)return;
  long targetSignature=signature,owner=generation,styleEpoch=MapTerrainCache.styleEpoch();composing=true;
  // Workers only sample immutable CPU data. A reset can release the GPU texture at any time.
  var previous=displayed;
  int[] prior=previous!=null&&previous.band()==band&&previous.dimension().equals(dimension)&&displayedStyle==styleEpoch?displayedColors:null;
  var lease=prior==null?null:textureMemory[2].retain();
  Runnable cancelled=()->{if(lease!=null)lease.close();MapDerivedMemory.close(memory);MapTerrainCache.closeImages(images.values());if(owner==generation){composing=false;nextUpdate=0;}};
  java.util.function.BooleanSupplier current=()->owner==generation&&styleEpoch==MapTerrainCache.styleEpoch();
  if(!MapTerrainCache.derived(current,()->{
   var image=new NativeImage(size,size,false);
   boolean posted=false;
   try{
   var colors=new int[size*size];
   for(int py=0;py<size;py++){
    if(!current.getAsBoolean()){Minecraft.getInstance().execute(cancelled);return;}
    int lastChunk=Integer.MIN_VALUE;MapTerrainCache.Image terrain=null;
    for(int px=0;px<size;px++){
    int wx=startX+px*step,wz=startZ+py*step;
    if(lastChunk!=(wx>>4)){lastChunk=wx>>4;terrain=images.get(new WorldMapClient.TileKey(dimension,lastChunk,wz>>4,band));}
    int color=terrain==null?0:terrain.levels()[detail][(Math.floorMod(wz,16)>>detail)*side+(Math.floorMod(wx,16)>>detail)];
    if(terrain==null&&prior!=null)color=previous.sample(prior,wx,wz);
    colors[py*size+px]=color;
    if(color==0)color=fallback;image.setPixelRGBA(px,py,color&0xff00ff00|(color&255)<<16|(color>>>16&255));
   }
   }
   Minecraft.getInstance().execute(()->{
    if(owner!=generation){image.close();MapDerivedMemory.close(memory);return;}composing=false;
    if(size!=textureSide||step!=pixelStep||styleEpoch!=MapTerrainCache.styleEpoch()||textureBand!=band||!textureDimension.equals(dimension)||fallback!=UiKit.surface()){image.close();MapDerivedMemory.close(memory);nextUpdate=0;return;}
    // Completion owns only one pending image; GPU work joins the visible map's frame budget.
    if(prepared!=null)prepared.close();
    prepared=new Prepared(image,colors,memory,new Area(startX,startZ,size,step,dimension,band),targetSignature,owner,styleEpoch,fallback);
   });posted=true;
   }finally{if(lease!=null)lease.close();MapTerrainCache.closeImages(images.values());if(!posted){image.close();MapDerivedMemory.close(memory);}}
  },cancelled)){cancelled.run();}else retained=true;
  }finally{if(!retained)MapTerrainCache.closeImages(images.values());}
 }
 private static void uploadPrepared(){
  var ready=prepared;if(ready==null)return;
  if(ready.area().side()!=textureSide||ready.area().step()!=pixelStep||ready.owner()!=generation||ready.style()!=MapTerrainCache.styleEpoch()||ready.area().band()!=textureBand||!ready.area().dimension().equals(textureDimension)||ready.fallback()!=UiKit.surface()){
   prepared=null;ready.close();nextUpdate=0;return;
  }
  if(!MapTerrainCache.uploadAllowed())return;
  prepared=null;long started=dev.abros.rivet.core.PerformanceMetrics.start();
  try{
   // Publish pixels and placement together. An older position remains useful while moving.
   texture=MapTextureUpload.install(TEXTURE,texture!=null&&displayed.side()==ready.area().side()?texture:null,ready.image(),Minimap::configure);
   if(textureMemory!=null)MapDerivedMemory.close(textureMemory);textureMemory=ready.memory();
   displayed=ready.area();displayedColors=ready.colors();displayedStyle=ready.style();terrainSignature=ready.signature();nextUpdate=0;
  }catch(RuntimeException|Error failure){MapDerivedMemory.close(ready.memory());reset();throw failure;}
  finally{MapTerrainCache.uploaded();dev.abros.rivet.core.PerformanceMetrics.end("client.minimap.upload",started);}
 }
 private static void configure(DynamicTexture value){value.setFilter(false,false);value.bind();/* Preserve sharp enlarged blocks, filter only subpixel terrain during rotation. */com.mojang.blaze3d.platform.GlStateManager._texParameter(3553,10241,9729);com.mojang.blaze3d.platform.GlStateManager._texParameter(3553,10242,33071);com.mojang.blaze3d.platform.GlStateManager._texParameter(3553,10243,33071);}
 static boolean contains(double x,double y){return bounds.width()>0&&net.minecraft.Util.getMillis()-drawn<250&&MinimapProjection.contains(x-bounds.x()-imageSide/2d,y-bounds.y()-imageSide/2d,imageSide/2d,MapSettings.INSTANCE.round);}
 static boolean click(double x,double y,Screen parent){
  if(!visible()||net.minecraft.Util.getMillis()-drawn>=250)return false;
  double radius=8*MapRenderSettings.INSTANCE.markerScale;
  var under=WorldMapClient.displayedMarkers().stream().filter(m->{
   var v=hits.get(m.id());return v!=null&&Math.abs(v[0]-x)<=radius&&Math.abs(v[1]-y)<=radius;
  }).sorted(Comparator.comparingDouble(m->{var v=hits.get(m.id());return Math.hypot(v[0]-x,v[1]-y);})).toList();
  if(under.isEmpty()){
   if(MapSharedOverlay.clickMinimap(parent,x,y))return true;
   if(!contains(x,y))return false;
  }
  var map=new WorldMapScreen(parent);Minecraft.getInstance().setScreen(map);map.chooseMarker(under);return true;
 }
 static boolean scroll(double x,double y,double delta){if(!visible()||!contains(x,y))return false;var s=MapSettings.INSTANCE;s.zoom=HudSettings.clamp((float)(s.zoom*Math.pow(1.25,Math.clamp(delta,-4,4))),.25f,4);s.save();invalidate();return true;}
 private Minimap(){}
}
