package dev.abros.rivet.client;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.abros.rivet.core.StudioEffect;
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

    static void draw(RenderLevelStageEvent event){
        if(event.getStage()!=RenderLevelStageEvent.Stage.AFTER_PARTICLES)return;
        var mc=Minecraft.getInstance();
        if(mc.level==null || mc.player==null || !mc.player.isAlive())return;
        if(mc.screen instanceof StudioWorldEdit edit)edit.projection(event.getCamera());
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
            var matrix=new Matrix4f().translation((float)v.x,(float)v.y,(float)v.z)
                .rotateY((float)Math.toRadians(-pose.yaw()-a.yaw()))
                .rotateX((float)Math.toRadians(pose.pitch()+a.pitch()))
                .rotateZ((float)Math.toRadians(-pose.roll()-a.angle()))
                .scale((float)(pose.width()*a.width()*a.scale()/2),-(float)(pose.height()*a.height()*a.scale()/2),1);
            if(plane.sample().effect().model()){
                matrix.scale(1,-1,(float)(pose.width()*a.width()*a.scale()/2));
                StudioMeshes.submit(plane.sample(),matrix,v.lengthSqr()>StudioMeshes.lodRangeSquared());
            }else if(StudioSkyShader.supports(plane.sample())){
                StudioSkyShader.draw(matrix,buffers.getBuffer(StudioSkyShader.LAYER),plane.sample(),0,0,1);
                buffers.endBatch(StudioSkyShader.LAYER);
            }else StudioEffects.world(matrix,buffers.getBuffer(LAYER),plane.sample(),mc.options.particles().get());
        }
        buffers.endBatch(LAYER);
        buffers.endBatch(StudioSkyShader.LAYER);
        StudioMeshes.flush();
    }
}
