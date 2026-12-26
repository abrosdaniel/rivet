package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.neoforged.neoforge.client.event.*;
import net.neoforged.neoforge.common.NeoForge;

public final class StudioCamera {
    private StudioCamera() {}
    public interface View { boolean rivet$studioView(); }
    static void install() {
        dev.abros.rivet.network.StudioTerrainWire.receive=StudioTerrainClient::receive;
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Post e)->StudioTerrainClient.tick());
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.MovementInputUpdateEvent event)->{
            var mc=Minecraft.getInstance();
            if(mc.screen instanceof StudioFlight || current(mc.gameRenderer.getMainCamera())==null)return;
            var input=event.getInput();
            input.forwardImpulse=input.leftImpulse=0;
            input.up=input.down=input.left=input.right=input.jumping=input.shiftKeyDown=false;
        });
        NeoForge.EVENT_BUS.addListener((ViewportEvent.ComputeFov event)->{
            if(!event.usedConfiguredFov())return;
            var pose=current(event.getCamera());
            if(pose!=null)event.setFOV(pose.fov());
        });
        NeoForge.EVENT_BUS.addListener((RenderHandEvent event)->{
            if(StudioWorldEdit.clean() || ClientStudio.imageOnScreen() || current(Minecraft.getInstance().gameRenderer.getMainCamera())!=null)event.setCanceled(true);
        });
    }
    static StudioPath.Pose body() {
        var mc=Minecraft.getInstance();
        var p=mc.player;
        return new StudioPath.Pose(p.getX(),p.getEyeY(),p.getZ(),p.getYRot(),p.getXRot(),0,mc.options.fov().get());
    }
    private static StudioPath.Pose lastPose;
    private static java.util.UUID lastRun;
    private static StudioPath.Clip lastClip;
    private static java.lang.ref.WeakReference<Object> lastLevel=new java.lang.ref.WeakReference<>(null);
    private static int lastPass;
    private static long lastTime;
    public static StudioPath.Pose current(Camera camera) {
        if(StudioWorldEdit.local())return camera==Minecraft.getInstance().gameRenderer.getMainCamera()?StudioWorldEdit.camera():null;
        if(Minecraft.getInstance().screen instanceof StudioFlight flight &&
            camera==Minecraft.getInstance().gameRenderer.getMainCamera())return flight.pose();
        var state=ClientStudio.active();
        var client=Minecraft.getInstance();
        var bench=ClientStudio.visibleWorkbench();
        if(bench!=null && camera==client.gameRenderer.getMainCamera() && state==null){
            var pose=bench.monitorPose();
            return pose!=null && StudioTerrainClient.loaded(pose.x(),pose.z())?pose:null;
        }
        if(state==null || state.scene().camera()==null || state.phase()==StudioRun.Phase.WAITING)return null;
        var path=state.scene().camera();
        var mc=Minecraft.getInstance();
        if(mc.level==null || mc.player==null || !mc.player.isAlive() || mc.getCameraEntity()!=mc.player
            || camera!=mc.gameRenderer.getMainCamera() || !mc.level.dimension().location().toString().equals(path.dimension()))return null;
        long ms=ClientStudio.position(state);
        if(path.at(ms,state.scene().length())==null || ms>=state.scene().length())return null;
        var result=path.sample(ms,state.scene().length(),body());

        // Client chunk availability is authoritative for rendering. Never request chunks from a render callback.
        var clip=path.at(ms,state.scene().length());
        if(!StudioTerrainClient.loaded(result.x(),result.z())){
            return lastLevel.get()==mc.level && state.run().equals(lastRun) && lastPass==state.pass() &&
                clip.equals(lastClip) && ms>=lastTime && StudioTerrainClient.loaded(lastPose.x(),lastPose.z())?lastPose:null;
        }
        if(lastLevel.get()!=mc.level)lastLevel=new java.lang.ref.WeakReference<>(mc.level);
        lastRun=state.run();lastPass=state.pass();lastClip=clip;lastTime=ms;lastPose=result;
        return result;
    }
}
