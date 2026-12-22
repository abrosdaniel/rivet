package dev.abros.rivet.compattests;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.renderer.entity.player.PlayerRenderer;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import java.util.List;
import java.util.function.Supplier;

/** Standalone upstream control. Deliberately has no references to Rivet production or test classes. */
@EventBusSubscriber(modid="rivet_compat_tests",value=Dist.CLIENT)
public final class UpstreamRenderHarness {
 private static final String ADDRESS=System.getenv("RIVET_UPSTREAM_RENDER_ADDRESS");
 private static boolean connected,done;private static long deadline;private static int stage,ticks,frames;
 private static ResourceLocation texture;private static boolean baseBends,flatBends,meshBends,rotates;
 @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event){
  if(ADDRESS==null||done)return;var mc=Minecraft.getInstance();
  try{
   check(!net.neoforged.fml.ModList.get().isLoaded("rivet"),"Control unexpectedly loaded Rivet");
   if(!connected&&mc.screen instanceof TitleScreen){connected=true;deadline=System.currentTimeMillis()+120000;mc.options.guiScale().set(2);mc.resizeDisplay();ConnectScreen.startConnecting(mc.screen,mc,ServerAddress.parseString(ADDRESS),new ServerData("Upstream control",ADDRESS,ServerData.Type.OTHER),false,null);}
   if(connected&&System.currentTimeMillis()>deadline)throw new IllegalStateException("Upstream control timeout stage="+stage);
   if(mc.player==null)return;
   if(stage==0){
    check(net.neoforged.fml.ModList.get().isLoaded("emotecraft")&&net.neoforged.fml.ModList.get().isLoaded("skinlayers3d"),"Control requires both pinned upstream mods");
    var image=new NativeImage(64,64,false);for(int y=0;y<64;y++)for(int x=0;x<64;x++)image.setPixelRGBA(x,y,((x+y)&3)==0?0xff80e0ee:0xffb17942);
    texture=mc.getTextureManager().register("upstream-render-control",new DynamicTexture(image));
    var skin=new PlayerSkin(texture,null,null,null,PlayerSkin.Model.WIDE,false);
    var info=mc.getConnection().getPlayerInfo(mc.player.getUUID());check(info!=null,"Missing native PlayerInfo");
    var lookup=PlayerInfo.class.getDeclaredField("skinLookup");lookup.setAccessible(true);lookup.set(info,(Supplier<PlayerSkin>)()->skin);
    startEmote(mc);mc.setScreen(new ProbeScreen());stage=1;return;
   }
   if(stage==1&&++ticks>=30&&frames>3){geometry(mc);stage=2;ticks=0;return;}
   if(stage==2&&++ticks>=5){
    var folder=System.getenv("RIVET_UPSTREAM_RENDER_CAPTURES");if(folder!=null){var out=new java.io.File(folder);out.mkdirs();net.minecraft.client.Screenshot.grab(out,"upstream-no-rivet.png",mc.getMainRenderTarget(),ignored->{});}
    System.out.println("RIVET_UPSTREAM_RENDER_OK rivet=false textureWidth=64 mesh=true baseBends="+baseBends+" flatBends="+flatBends+" meshBends="+meshBends+" meshRotates="+rotates+" frames="+frames);done=true;mc.stop();
   }
  }catch(Throwable failure){System.out.println("RIVET_UPSTREAM_RENDER_FAILED stage="+stage);failure.printStackTrace();done=true;mc.stop();}
 }
 @SuppressWarnings({"unchecked","rawtypes"}) private static void startEmote(Minecraft mc)throws Exception{
  var format=type("dev.kosmx.playerAnim.core.data.AnimationFormat");Object builder=type("dev.kosmx.playerAnim.core.data.KeyframeAnimation$AnimationBuilder").getConstructor(format).newInstance(format.getEnumConstants()[0]);
  builder.getClass().getField("endTick").setInt(builder,2000);builder.getClass().getField("stopTick").setInt(builder,2000);Object ease=Enum.valueOf((Class)type("dev.kosmx.playerAnim.core.util.Ease"),"LINEAR");
  for(String name:List.of("rightArm","leftArm","rightLeg","leftLeg")){Object part=builder.getClass().getField(name).get(builder);for(String axis:List.of("bend","bendDirection")){Object state=part.getClass().getField(axis).get(part);state.getClass().getMethod("setEnabled",boolean.class).invoke(state,true);state.getClass().getMethod("addKeyFrame",int.class,float.class,ease.getClass()).invoke(state,0,axis.equals("bend")?1f:0f,ease);}}
  Object animation=builder.getClass().getMethod("build").invoke(builder);type("io.github.kosmx.emotes.executor.emotePlayer.IEmotePlayerEntity").getMethod("emotecraft$playEmote",animation.getClass(),int.class,boolean.class).invoke(mc.player,animation,0,true);
 }
 private static void geometry(Minecraft mc)throws Exception{
  check(texture.equals(mc.player.getSkin().texture()),"Control texture superseded");check(((DynamicTexture)mc.getTextureManager().getTexture(texture)).getPixels().getWidth()==64,"Control width");
  check((boolean)type("io.github.kosmx.emotes.executor.emotePlayer.IEmotePlayerEntity").getMethod("isPlayingEmote").invoke(mc.player),"Emote not playing");
  var model=((PlayerRenderer)mc.getEntityRenderDispatcher().getRenderer(mc.player)).getModel();var arm=model.rightArm;var sleeve=model.rightSleeve;var armPose=arm.storePose();var sleevePose=sleeve.storePose();boolean av=arm.visible,sv=sleeve.visible;
  try{
   arm.resetPose();sleeve.resetPose();arm.visible=sleeve.visible=true;
   var settings=type("dev.tr7zw.skinlayers.accessor.PlayerSettings");check((boolean)type("dev.tr7zw.skinlayers.SkinUtil").getMethod("setup3dLayers",net.minecraft.client.player.AbstractClientPlayer.class,settings,boolean.class).invoke(null,mc.player,mc.player,false),"Control mesh unavailable");
   check(texture.equals(settings.getMethod("getCurrentSkin").invoke(mc.player)),"Control 3D source stale");Object mesh=type("dev.tr7zw.skinlayers.api.PlayerData").getMethod("getRightArmMesh").invoke(mc.player);check(mesh!=null,"Control arm mesh missing");
   bend(arm,0);bend(sleeve,0);var before=vertices(arm);var flat=vertices(sleeve);var volume=vertices(mesh,arm);check(before.count>0&&flat.count>0&&volume.count>0,"Control geometry empty");
   arm.xRot=.7f;rotates=!volume.equals(vertices(mesh,arm));check(rotates,"Control mesh ignored rotation");arm.xRot=0;
   bend(arm,1);bend(sleeve,1);baseBends=!before.equals(vertices(arm));flatBends=!flat.equals(vertices(sleeve));meshBends=!volume.equals(vertices(mesh,arm));check(baseBends&&flatBends,"Control native bend failed");
  }finally{bend(arm,0);bend(sleeve,0);arm.loadPose(armPose);sleeve.loadPose(sleevePose);arm.visible=av;sleeve.visible=sv;}
 }
 private static Class<?> type(String name)throws ClassNotFoundException{return Class.forName(name);}
 private static void bend(ModelPart part,float amount)throws Exception{var helper=type("dev.kosmx.playerAnim.impl.animation.IBendHelper");Object instance=helper.getField("INSTANCE").get(null);helper.getMethod("initBend",ModelPart.class,net.minecraft.core.Direction.class).invoke(instance,part,net.minecraft.core.Direction.DOWN);helper.getMethod("bend",ModelPart.class,float.class,float.class).invoke(instance,part,0f,amount);}
 private static Vertices vertices(ModelPart part){var sink=new Vertices();part.render(new PoseStack(),sink,15728880,0,-1);return sink;}
 private static Vertices vertices(Object mesh,ModelPart part)throws Exception{var api=type("dev.tr7zw.skinlayers.api.Mesh");api.getMethod("copyFrom",ModelPart.class).invoke(mesh,part);var sink=new Vertices();api.getMethod("render",ModelPart.class,PoseStack.class,VertexConsumer.class,int.class,int.class,int.class).invoke(mesh,part,new PoseStack(),sink,15728880,0,-1);return sink;}
 private static final class Vertices implements VertexConsumer{
  long hash=1;int count;
  public VertexConsumer addVertex(float x,float y,float z){count++;for(float v:new float[]{x,y,z})hash=31*hash+Float.floatToIntBits(v);return this;}
  public VertexConsumer setColor(int r,int g,int b,int a){return this;}public VertexConsumer setUv(float u,float v){return this;}public VertexConsumer setUv1(int u,int v){return this;}public VertexConsumer setUv2(int u,int v){return this;}public VertexConsumer setNormal(float x,float y,float z){return this;}
  public boolean equals(Object o){return o instanceof Vertices v&&count==v.count&&hash==v.hash;}public int hashCode(){return Long.hashCode(hash);}
 }
 private static void check(boolean value,String message){if(!value)throw new IllegalStateException(message);}
 private static final class ProbeScreen extends Screen{
  ProbeScreen(){super(Component.literal("Emotecraft + 3D Skin Layers; Rivet absent"));}
  @Override public void render(GuiGraphics g,int mx,int my,float delta){g.fill(0,0,width,height,0xff24292e);g.drawString(font,title,16,16,-1);var p=Minecraft.getInstance().player;if(p!=null){InventoryScreen.renderEntityInInventory(g,width/2f,height*.55f,Math.min(width*.5f,height*.35f),new org.joml.Vector3f(0,p.getBbHeight()/2,0),new org.joml.Quaternionf().rotateZ((float)Math.PI).rotateY(.4f),null,p);frames++;}}
 }
 private UpstreamRenderHarness(){}
}
