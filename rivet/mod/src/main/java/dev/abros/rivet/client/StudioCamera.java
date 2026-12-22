package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.neoforged.neoforge.client.event.*;
import net.neoforged.neoforge.common.NeoForge;

public final class StudioCamera {
    private StudioCamera() {}
    static void install() {
        NeoForge.EVENT_BUS.addListener((ViewportEvent.ComputeFov event)->{
            if(!event.usedConfiguredFov())return;
            var pose=current(event.getCamera());
            if(pose!=null)event.setFOV(pose.fov());
        });
        NeoForge.EVENT_BUS.addListener((RenderHandEvent event)->{
            if(ClientStudio.imageOnScreen() || current(Minecraft.getInstance().gameRenderer.getMainCamera())!=null)event.setCanceled(true);
        });
    }
    static StudioPath.Pose body() {
        var mc=Minecraft.getInstance();
        var p=mc.player;
        return new StudioPath.Pose(p.getX(),p.getEyeY(),p.getZ(),p.getYRot(),p.getXRot(),0,mc.options.fov().get());
    }
    public static StudioPath.Pose current(Camera camera) {
        if(Minecraft.getInstance().screen instanceof StudioFlight flight &&
            camera==Minecraft.getInstance().gameRenderer.getMainCamera())return flight.pose();
        var state=ClientStudio.active();
        if(state==null || state.scene().camera()==null || state.phase()==StudioRun.Phase.WAITING)return null;
        var path=state.scene().camera();
        var mc=Minecraft.getInstance();
        if(mc.level==null || mc.player==null || !mc.player.isAlive() || mc.getCameraEntity()!=mc.player
            || camera!=mc.gameRenderer.getMainCamera() || !mc.level.dimension().location().toString().equals(path.dimension()))return null;
        long ms=ClientStudio.position(state);
        if(ms<path.shots().getFirst().ms() || ms>=state.scene().length())return null;
        var result=path.sample(ms,state.scene().length(),body());
        var pos=BlockPos.containing(result.x(),result.y(),result.z());
        // Client chunk availability is authoritative for rendering. Never request chunks from a render callback.
        if(!mc.level.hasChunkAt(pos))return null;
        return result;
    }
}
