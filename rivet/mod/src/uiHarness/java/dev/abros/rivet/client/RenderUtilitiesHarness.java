package dev.abros.rivet.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Actual Freecam camera + server-only Elite hologram packets around a Rivet UI flow. */
@EventBusSubscriber(modid="rivet",value=Dist.CLIENT)
public final class RenderUtilitiesHarness {
    private static final String BEFORE="RIVET_HOLOGRAM_BEFORE",AFTER="RIVET_HOLOGRAM_AFTER";
    private static boolean connecting,done,wasFlying;
    private static int stage,ticks,checks,vanillaWidth;
    private static long deadline;
    private static Class<?> freecam;
    private static Vec3 body;

    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post ignored){
        String address=System.getenv("RIVET_RENDER_UTILITIES_ADDRESS");
        if(address==null||done)return;
        var mc=Minecraft.getInstance();
        try{
            if(deadline==0)deadline=System.currentTimeMillis()+120000;
            check(System.currentTimeMillis()<deadline,"Render utilities deadline at stage "+stage);
            if(!connecting&&mc.screen instanceof TitleScreen){
                connecting=true;ConnectScreen.startConnecting(mc.screen,mc,ServerAddress.parseString(address),
                    new ServerData("Render utilities",address,ServerData.Type.OTHER),false,null);return;
            }
            if(mc.player==null||!SocialClient.available())return;
            switch(stage){
                case 0->{
                    freecam=Class.forName("net.xolt.freecam.Freecam");
                    check(net.neoforged.fml.ModList.get().isLoaded("freecam"),"Pinned Freecam is absent");
                    check(!enabled(),"Freecam unexpectedly active on entry");
                    wasFlying=mc.player.getAbilities().flying;mc.player.getAbilities().flying=true;mc.player.onUpdateAbilities();
                    mc.player.setYRot(0);mc.player.setXRot(0);
                    vanillaWidth=mc.font.width("Minecraft RIVET_012 Пример");
                    mc.player.connection.sendCommand("eliteholograms createat facing rivet_q17 "+mc.player.getX()+" "+(mc.player.getY()+1.6)+" "+(mc.player.getZ()+5)+" "+BEFORE);
                    stage++;ticks=0;
                }
                case 1->{
                    if(find(BEFORE)==null||++ticks<15)return;
                    capture("hologram-before.png");body=mc.player.position();
                    freecam.getMethod("toggle").invoke(null);check(enabled(),"Freecam did not enable");
                    var camera=(Entity)freecam.getMethod("getFreeCamera").invoke(null);
                    check(camera!=null&&camera!=mc.player,"Freecam did not create its own camera entity");
                    camera.setPos(body.x+3,body.y+1,body.z);stage++;ticks=0;
                }
                case 2->{
                    if(++ticks<10)return;
                    check(enabled(),"Freecam disabled during camera movement");
                    check(mc.player.position().distanceTo(body)<.15,"Freecam moved the actual player body");
                    check(mc.gameRenderer.getMainCamera().getPosition().distanceTo(mc.player.getEyePosition())>1,"Actual render camera did not move");
                    mc.setScreen(new ServerMenuScreen(null,"help"));stage++;ticks=0;
                }
                case 3->{
                    if(++ticks<15)return;
                    check(mc.screen instanceof ServerMenuScreen,"Rivet help screen was not retained");
                    UiGeometryHarness.verify(mc.screen);
                    check(enabled()&&find(BEFORE)!=null,"Rivet UI lost Freecam/hologram state");
                    capture("freecam-rivet-ui.png");mc.screen.onClose();mc.setScreen(null);
                    freecam.getMethod("toggle").invoke(null);
                    mc.player.connection.sendCommand("eliteholograms setline rivet_q17 0 "+AFTER);stage++;ticks=0;
                }
                case 4->{
                    if(find(AFTER)==null||++ticks<10)return;
                    check(!enabled(),"Freecam did not disable");
                    check(mc.gameRenderer.getMainCamera().getPosition().distanceTo(mc.player.getEyePosition())<.5,"Render camera did not return to the player");
                    check(mc.font.width("Minecraft RIVET_012 Пример")==vanillaWidth,"Rivet leaked its font into native labels");
                    capture("hologram-updated.png");mc.player.connection.sendCommand("eliteholograms delete rivet_q17");stage++;ticks=0;
                }
                case 5->{
                    if(find(BEFORE)!=null||find(AFTER)!=null||++ticks<10)return;
                    check(org.lwjgl.opengl.GL11.glGetError()==org.lwjgl.opengl.GL11.GL_NO_ERROR,"GL state error after joint rendering");
                    mc.player.getAbilities().flying=wasFlying;mc.player.onUpdateAbilities();
                    System.out.println("RIVET_RENDER_UTILITIES_OK checks="+checks+" Freecam actual camera/body/UI/restore + Elite create/update/delete native entities + font/GL scope");
                    done=true;mc.stop();
                }
                default->throw new IllegalStateException("Unknown stage");
            }
        }catch(Throwable failure){
            System.out.println("RIVET_RENDER_UTILITIES_FAILED stage="+stage);failure.printStackTrace();done=true;mc.stop();
        }
    }

    private static boolean enabled()throws Exception{return (boolean)freecam.getMethod("isEnabled").invoke(null);}
    private static Entity find(String value){
        var mc=Minecraft.getInstance();if(mc.level==null)return null;
        for(Entity entity:mc.level.entitiesForRendering()){
            if(entity instanceof Display.TextDisplay display&&display.textRenderState()!=null&&display.textRenderState().text().getString().contains(value))return entity;
            if(entity.getCustomName()!=null&&entity.getCustomName().getString().contains(value))return entity;
        }
        return null;
    }
    private static void capture(String name){
        String path=System.getenv("RIVET_RENDER_CAPTURES");
        if(path!=null)UiCaptureHarness.grab(new java.io.File(path),name,Minecraft.getInstance().getMainRenderTarget(),ignored->{});
    }
    private static void check(boolean value,String message){checks++;if(!value)throw new IllegalStateException(message);}
    private RenderUtilitiesHarness(){}
}
