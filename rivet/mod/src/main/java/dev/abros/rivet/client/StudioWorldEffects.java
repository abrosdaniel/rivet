package dev.abros.rivet.client;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.abros.rivet.core.StudioEffect;
import dev.abros.rivet.core.StudioFacing;
import dev.abros.rivet.core.StudioMotion;
import dev.abros.rivet.core.StudioProject;
import java.util.ArrayList;
import java.util.Comparator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;

/** Camera-relative translation only. The level renderer supplies the view and projection matrices. */
final class StudioWorldEffects {
    private static final RenderType LAYER=RenderType.create("rivet_studio_effects",DefaultVertexFormat.POSITION_COLOR,
        VertexFormat.Mode.QUADS,65536,false,false,RenderType.CompositeState.builder()
            .setShaderState(RenderStateShard.POSITION_COLOR_SHADER)
            .setTransparencyState(RenderStateShard.TRANSLUCENT_TRANSPARENCY)
            .setDepthTestState(RenderStateShard.LEQUAL_DEPTH_TEST)
            .setCullState(RenderStateShard.NO_CULL)
            .setWriteMaskState(RenderStateShard.COLOR_WRITE)
            .createCompositeState(false));

    private record Plane(StudioEffect.Sample sample,Vec3 relative) {}

    private static StudioProject.Frame current(Minecraft mc){
        if(StudioWorldEdit.local())return StudioWorldEdit.frame();
        var run=ClientStudio.active();
        if(run!=null){
            return run.scene().frame(ClientStudio.position(run),run.pad(),ClientStudio.padTime(run),ClientStudio.paused(run));
        }
        if(mc.screen instanceof StudioFlight flight)return flight.frame();
        var bench=ClientStudio.visibleWorkbench();
        if(bench!=null)return bench.preview().frame(bench.position(),0,0,bench.pausedTime());
        if(mc.screen instanceof StudioScreen screen && screen.editingWorld())return screen.previewFrame();
        return null;
    }

    static void horizon(net.neoforged.neoforge.client.event.ViewportEvent.ComputeFogColor event){
        var mc=Minecraft.getInstance();
        if(mc.level==null || mc.player==null || event.getCamera()!=mc.gameRenderer.getMainCamera() ||
            event.getCamera().getFluidInCamera()!=net.minecraft.world.level.material.FogType.NONE)return;
        var frame=current(mc);
        if(frame==null)return;
        for(var sample:frame.effects()){
            var fx=sample.effect();
            if(fx.type()!=StudioEffect.Type.FOG || fx.binding()==null)continue;
            double blend=sample.strength();
            int rgb=0;
            for(var p:dev.abros.rivet.core.StudioOptics.spec(fx.type()).definition().parameters()){
                double value=fx.binding().value(p,sample.elapsed());
                switch(p.id()){
                    case "horizon","intensity" -> blend*=value/100;
                    case "color" -> rgb=(int)value;
                }
            }
            float a=(float)blend;
            event.setRed(event.getRed()*(1-a)+a*((rgb>>16)&255)/255f);
            event.setGreen(event.getGreen()*(1-a)+a*((rgb>>8)&255)/255f);
            event.setBlue(event.getBlue()*(1-a)+a*(rgb&255)/255f);
        }
    }
    static Matrix4f matrix(StudioEffect fx,StudioMotion.Pose a,int ms,Vec3 v){
        var pose=fx.placement();
        var angles=StudioFacing.resolve(v.x,v.y,v.z,pose.yaw()+a.yaw(),pose.pitch()+a.pitch(),StudioSkyShader.follows(fx,ms));
        return new Matrix4f().translation((float)v.x,(float)v.y,(float)v.z)
            .rotateY((float)Math.toRadians(-angles.yaw()))
            .rotateX((float)Math.toRadians(angles.pitch()))
            .rotateZ((float)Math.toRadians(-pose.roll()-a.angle()))
            .scale((float)(pose.width()*a.width()*a.scale()/2),-(float)(pose.height()*a.height()*a.scale()/2),1);
    }
    static void draw(RenderLevelStageEvent event){
        if(event.getStage()!=RenderLevelStageEvent.Stage.AFTER_PARTICLES)return;
        var mc=Minecraft.getInstance();
        if(mc.level==null || mc.player==null || !mc.player.isAlive())return;
        if(mc.screen instanceof StudioWorldEdit edit)edit.projection(event.getCamera());
        if(mc.screen instanceof StudioWorkbench bench)bench.captureView(event.getCamera());
        var frame=current(mc);
        if(frame==null || frame.effects().isEmpty())return;
        var visible=new ArrayList<Plane>();
        var camera=event.getCamera().getPosition();
        for(var sample:frame.effects()){
            var point=sample.effect().anchor();
            if(point==null || !mc.level.dimension().location().toString().equals(point.dimension()))continue;
            var offset=sample.pose();
            var center=new Vec3(point.x()+offset.x(),point.y()+offset.y(),point.z()+offset.z());
            var relative=center.subtract(camera);
            boolean model=sample.effect().model();
            int range=model?StudioMeshes.distance:384;
            if(relative.lengthSqr()>(double)range*range)continue;
            var pose=sample.effect().placement();
            double radius=Math.hypot(pose.width()*offset.width(),pose.height()*offset.height())*offset.scale();
            if(model)radius*=2;
            if(!event.getFrustum().isVisible(new AABB(center,center).inflate(radius)))continue;
            visible.add(new Plane(sample,relative));
        }
        if(visible.isEmpty())return;
        visible.sort(Comparator.comparingDouble(p->-p.relative().lengthSqr()));
        var buffers=mc.renderBuffers().bufferSource();
        for(var plane:visible){
            var v=plane.relative();
            var pose=plane.sample().effect().placement();
            var a=plane.sample().pose();
            var matrix=matrix(plane.sample().effect(),a,plane.sample().elapsed(),v);
            if(plane.sample().effect().model()){
                matrix.scale(1,-1,(float)(pose.width()*a.width()*a.scale()/2));
                StudioMeshes.submit(plane.sample(),matrix,v.lengthSqr()>StudioMeshes.lodRangeSquared());
                StudioMeshes.flush();
            }else if(StudioSkyShader.supports(plane.sample())){
                var file=plane.sample().effect().binding();
                // Minecraft looks along +Z at yaw zero. Read the film from either side.
                if(file!=null && file.file()!=null && file.file().video() &&
                    v.x*matrix.m20()+v.y*matrix.m21()+v.z*matrix.m22()>0)matrix.scale(-1,1,1);
                StudioSkyShader.draw(matrix,buffers,plane.sample(),0,0,1);
            }else{
                StudioEffects.world(matrix,buffers.getBuffer(LAYER),plane.sample(),mc.options.particles().get());
                buffers.endBatch(LAYER);
            }
        }
        buffers.endBatch(LAYER);
        StudioMeshes.flush();
    }
}
