package dev.abros.rivet.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.entity.player.PlayerRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import java.lang.reflect.*;
import java.util.*;

/** Pinned optional-mod consumer probe. Reports unsupported upstream geometry rather than claiming compatibility. */
@EventBusSubscriber(modid="rivet",value=Dist.CLIENT)
public final class RenderAdaptersHarness {
 private static final String ADDRESS=System.getenv("RIVET_RENDER_ADAPTER_ADDRESS");
 private static final String CASE=Objects.requireNonNullElse(System.getenv("RIVET_RENDER_ADAPTER_CASE"),"normal");
 private static boolean connected,done;private static long deadline;private static int stage,ticks;
 private static String expectedHash;private static ResourceLocation texture;
 private static boolean emote,skin3d,meshAvailable,layerBends,flatBends,baseBends,rotates;private static int frames;
 private static String transformer="absent";
 @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event){
  if(ADDRESS==null||done)return;var mc=Minecraft.getInstance();
  try{
   if(!connected&&mc.screen instanceof TitleScreen){connected=true;deadline=System.currentTimeMillis()+120000;mc.options.guiScale().set(2);mc.resizeDisplay();ConnectScreen.startConnecting(mc.screen,mc,ServerAddress.parseString(ADDRESS),new ServerData("Render adapters",ADDRESS,ServerData.Type.OTHER),false,null);}
   if(connected&&System.currentTimeMillis()>deadline)throw new IllegalStateException("Renderer adapter timeout stage="+stage);
   if(mc.player==null||!SkinClient.available()||!SkinClient.library.has("profile"))return;
   if(stage==0){
    emote=net.neoforged.fml.ModList.get().isLoaded("emotecraft");skin3d=net.neoforged.fml.ModList.get().isLoaded("skinlayers3d");
    check(emote!=CASE.equals("no-emote"),"Emotecraft fixture presence");check(skin3d!=CASE.equals("no-3d"),"3D Skin Layers fixture presence");
    byte[] data=png(CASE.equals("hd")?1024:64);expectedHash=dev.abros.rivet.core.Hashes.sha256(dev.abros.rivet.core.skins.SkinImage.normalize(data,8*1024*1024));SkinClient.upload("Renderer "+CASE,false,data);stage=1;return;
   }
   if(stage==1){if(SkinClient.busy||!mc.player.getSkin().texture().getPath().endsWith(expectedHash))return;texture=mc.player.getSkin().texture();check(dev.abros.rivet.core.Json.str(SkinClient.library.getAsJsonObject("profile"),"hash").equals(expectedHash),"Server did not persist fixture skin");
    if(emote)startEmote(mc);mc.setScreen(new ProbeScreen());stage=2;return;
   }
   if(stage==2&&++ticks>=30&&frames>3){
    if(emote)check((boolean)type("io.github.kosmx.emotes.executor.emotePlayer.IEmotePlayerEntity").getMethod("isPlayingEmote").invoke(mc.player),"Real Emotecraft animation is inactive");
    geometry(mc);stage=3;ticks=0;return;
   }
   if(stage==3&&++ticks>=10){
    var folder=System.getenv("RIVET_RENDER_ADAPTER_SCREENSHOTS");if(folder!=null){var out=new java.io.File(folder);out.mkdirs();UiCaptureHarness.grab(out,"renderer-"+CASE+".png",mc.getMainRenderTarget(),ignored->{});}
    System.out.println("RIVET_RENDER_ADAPTER_OK case="+CASE+" emote="+emote+" skin3d="+skin3d+" mesh="+meshAvailable+" baseBends="+baseBends+" flatBends="+flatBends+" meshBends="+layerBends+" meshRotates="+rotates+" transformer="+transformer+" frames="+frames);
    cleanup(mc);done=true;mc.stop();
   }
  }catch(Throwable failure){System.out.println("RIVET_RENDER_ADAPTER_FAILED case="+CASE+" stage="+stage);failure.printStackTrace();try{cleanup(mc);}catch(Exception ignored){}done=true;mc.stop();}
 }
 private static void cleanup(Minecraft mc)throws Exception{if(emote&&mc.player!=null)type("io.github.kosmx.emotes.executor.emotePlayer.IEmotePlayerEntity").getMethod("stopEmote").invoke(mc.player);}
 private static Class<?> type(String name)throws ClassNotFoundException{return Class.forName(name);}
 @SuppressWarnings({"unchecked","rawtypes"})
 private static void startEmote(Minecraft mc)throws Exception{
  var format=type("dev.kosmx.playerAnim.core.data.AnimationFormat");Object builder=type("dev.kosmx.playerAnim.core.data.KeyframeAnimation$AnimationBuilder").getConstructor(format).newInstance(format.getEnumConstants()[0]);
  builder.getClass().getField("endTick").setInt(builder,2000);builder.getClass().getField("stopTick").setInt(builder,2000);
  Object ease=Enum.valueOf((Class)type("dev.kosmx.playerAnim.core.util.Ease"),"LINEAR");
  for(String partName:List.of("rightArm","leftArm","rightLeg","leftLeg")){
   Object part=builder.getClass().getField(partName).get(builder);
   for(String axis:List.of("bend","bendDirection")){Object state=part.getClass().getField(axis).get(part);state.getClass().getMethod("setEnabled",boolean.class).invoke(state,true);state.getClass().getMethod("addKeyFrame",int.class,float.class,ease.getClass()).invoke(state,0,axis.equals("bend")?1f:0f,ease);}
  }
  Object animation=builder.getClass().getMethod("build").invoke(builder);
  type("io.github.kosmx.emotes.executor.emotePlayer.IEmotePlayerEntity").getMethod("emotecraft$playEmote",animation.getClass(),int.class,boolean.class).invoke(mc.player,animation,0,true);
 }
 private static void geometry(Minecraft mc)throws Exception{
  check(mc.player.getSkin().texture().equals(texture),"Fixture skin was superseded before geometry");
  var nativeTexture=mc.getTextureManager().getTexture(texture);check(nativeTexture instanceof net.minecraft.client.renderer.texture.DynamicTexture,"Fixture is not a Rivet DynamicTexture");
  int width=((net.minecraft.client.renderer.texture.DynamicTexture)nativeTexture).getPixels().getWidth();check(width==(CASE.equals("hd")?1024:64),"Wrong fixture resolution: "+width);
  var model=((PlayerRenderer)mc.getEntityRenderDispatcher().getRenderer(mc.player)).getModel();var arm=model.rightArm;var sleeve=model.rightSleeve;
  var armPose=arm.storePose();var sleevePose=sleeve.storePose();boolean oldArm=arm.visible,oldSleeve=sleeve.visible;Object mesh=null;
  try{
   arm.resetPose();sleeve.resetPose();arm.visible=sleeve.visible=true;
   if(skin3d){
    var settings=type("dev.tr7zw.skinlayers.accessor.PlayerSettings");
    meshAvailable=(boolean)type("dev.tr7zw.skinlayers.SkinUtil").getMethod("setup3dLayers",net.minecraft.client.player.AbstractClientPlayer.class,settings,boolean.class).invoke(null,mc.player,mc.player,false);
    // 1.11.4 intentionally supports 64x64 only. HD must retain native layers.
    Object currentSkin=settings.getMethod("getCurrentSkin").invoke(mc.player);check(texture.equals(currentSkin),"3D layer uses stale skin source: "+currentSkin);
    System.out.println("RIVET_RENDER_TEXTURE case="+CASE+" width="+width+" mesh="+meshAvailable+" current="+currentSkin);
    check(meshAvailable!=CASE.equals("hd"),"Unexpected 3D mesh support for texture size");
    if(meshAvailable)mesh=type("dev.tr7zw.skinlayers.api.PlayerData").getMethod("getRightArmMesh").invoke(mc.player);
    Object provider=type("dev.tr7zw.skinlayers.api.SkinLayersAPI").getMethod("getMeshTransformerProvider").invoke(null);transformer=provider.getClass().getName();
   }
   if(emote){bend(arm,0);bend(sleeve,0);}
   var baseBefore=vertices(arm);var flatBefore=vertices(sleeve);var meshBefore=mesh==null?null:vertices(mesh,arm);
   check(baseBefore.count>0&&flatBefore.count>0,"Native arm/layer geometry missing");
   if(mesh!=null){check(meshBefore.count>0,"3D mesh geometry missing");float rotation=arm.xRot;arm.xRot=.7f;var rotated=vertices(mesh,arm);rotates=!rotated.equals(meshBefore);check(rotates,"3D layer ignored ordinary part rotation");arm.xRot=rotation;}
   if(emote){
    bend(arm,1);bend(sleeve,1);baseBends=!baseBefore.equals(vertices(arm));flatBends=!flatBefore.equals(vertices(sleeve));
    check(baseBends&&flatBends,"Emotecraft/Bendy did not bend native geometry");
    if(mesh!=null)layerBends=!meshBefore.equals(vertices(mesh,arm));
   }
  }finally{if(emote){bend(arm,0);bend(sleeve,0);}arm.loadPose(armPose);sleeve.loadPose(sleevePose);arm.visible=oldArm;sleeve.visible=oldSleeve;}
 }
 private static void bend(ModelPart part,float amount)throws Exception{var helper=type("dev.kosmx.playerAnim.impl.animation.IBendHelper");Object instance=helper.getField("INSTANCE").get(null);helper.getMethod("initBend",ModelPart.class,net.minecraft.core.Direction.class).invoke(instance,part,net.minecraft.core.Direction.DOWN);helper.getMethod("bend",ModelPart.class,float.class,float.class).invoke(instance,part,0f,amount);}
 private static Vertices vertices(ModelPart part){var sink=new Vertices();part.render(new PoseStack(),sink,15728880,0,-1);return sink;}
 private static Vertices vertices(Object mesh,ModelPart part)throws Exception{var api=type("dev.tr7zw.skinlayers.api.Mesh");api.getMethod("copyFrom",ModelPart.class).invoke(mesh,part);var sink=new Vertices();api.getMethod("render",ModelPart.class,PoseStack.class,VertexConsumer.class,int.class,int.class,int.class).invoke(mesh,part,new PoseStack(),sink,15728880,0,-1);return sink;}
 private static final class Vertices implements VertexConsumer{
  private long hash=1;private int count;
  @Override public VertexConsumer addVertex(float x,float y,float z){count++;for(float v:new float[]{x,y,z})hash=31*hash+Float.floatToIntBits(v);return this;}
  @Override public VertexConsumer setColor(int r,int g,int b,int a){return this;}
  @Override public VertexConsumer setUv(float u,float v){return this;}
  @Override public VertexConsumer setUv1(int u,int v){return this;}
  @Override public VertexConsumer setUv2(int u,int v){return this;}
  @Override public VertexConsumer setNormal(float x,float y,float z){return this;}
  @Override public boolean equals(Object other){return other instanceof Vertices v&&count==v.count&&hash==v.hash;}
  @Override public int hashCode(){return Long.hashCode(hash);}
 }
 private static byte[] png(int size)throws Exception{var image=new java.awt.image.BufferedImage(size,size,java.awt.image.BufferedImage.TYPE_INT_ARGB);for(int y=0;y<size;y++)for(int x=0;x<size;x++){int u=x*64/size,v=y*64/size;image.setRGB(x,y,((u+v)&3)==0?0xffeee080:0xff4279b1);}var out=new java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(image,"PNG",out);return out.toByteArray();}
 private static void check(boolean value,String message){if(!value)throw new IllegalStateException(message);}
 private static final class ProbeScreen extends Screen implements RivetUiScreen{
  ProbeScreen(){super(Component.literal("Renderer adapters: "+CASE));}
  @Override public void render(GuiGraphics g,int mx,int my,float delta){g.fill(0,0,width,height,0xff24292e);g.drawString(font,title,16,16,-1);g.drawString(font,"Rivet / Emotecraft / 3D Skin Layers",16,34,0xffbed8ef);var p=Minecraft.getInstance().player;if(p!=null){InventoryScreen.renderEntityInInventory(g,width/2f,height*.55f,Math.min(width*.5f,height*.35f),new org.joml.Vector3f(0,p.getBbHeight()/2,0),new org.joml.Quaternionf().rotateZ((float)Math.PI).rotateY(.4f),null,p);frames++;}}
 }
 private RenderAdaptersHarness(){}
}
