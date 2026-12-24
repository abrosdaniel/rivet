package dev.abros.rivet.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.abros.rivet.core.StudioEffect;
import dev.abros.rivet.core.StudioOptics;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import static org.lwjgl.opengl.GL30.*;

/** One shared screen pass. Source frames stay on the GPU. */
final class StudioFilm {
    private static ShaderInstance program;
    private static final Snapshot frame=new Snapshot(),outgoing=new Snapshot();
    private static UUID cut;
    private static int last;
    private static final RenderType LAYER=RenderType.create("rivet_studio_film",DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP,
        VertexFormat.Mode.QUADS,4096,false,false,RenderType.CompositeState.builder()
            .setShaderState(new RenderStateShard.ShaderStateShard(()->program))
            .setTransparencyState(RenderStateShard.TRANSLUCENT_TRANSPARENCY)
            .setDepthTestState(RenderStateShard.LEQUAL_DEPTH_TEST)
            .setCullState(RenderStateShard.NO_CULL)
            .setWriteMaskState(RenderStateShard.COLOR_WRITE).createCompositeState(false));

    static void register(RegisterShadersEvent event){
        program=null;
        try{
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                ResourceLocation.fromNamespaceAndPath("rivet","studio_film"),DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP),
                shader->program=shader);
        }catch(Exception error){
            com.mojang.logging.LogUtils.getLogger().warn("Using Studio geometry fallback",error);
        }
    }

    static void reset(){
        frame.close();outgoing.close();cut=null;
    }

    private static final class Snapshot {
        int snapshot,sw,sh;
        void close(){
            if(snapshot!=0)TextureUtil.releaseTextureId(snapshot);
            snapshot=sw=sh=0;
        }
        boolean capture(){
            var main=Minecraft.getInstance().getMainRenderTarget();
            int w=main.viewWidth,h=main.viewHeight;
            if(w<=0 || h<=0 || glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING)!=main.frameBufferId)return false;
            int read=glGetInteger(GL_READ_FRAMEBUFFER_BINDING),bound=glGetInteger(GL_TEXTURE_BINDING_2D);
            try{
                if(snapshot==0)snapshot=TextureUtil.generateTextureId();
                GlStateManager._bindTexture(snapshot);
                if(w!=sw || h!=sh){
                    TextureUtil.prepareImage(snapshot,w,h);
                    GlStateManager._texParameter(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
                    GlStateManager._texParameter(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
                    GlStateManager._texParameter(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
                    GlStateManager._texParameter(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
                    sw=w;sh=h;
                }
                glBindFramebuffer(GL_READ_FRAMEBUFFER,main.frameBufferId);
                glCopyTexSubImage2D(GL_TEXTURE_2D,0,0,0,0,0,w,h);
                return true;
            }finally{
                GlStateManager._bindTexture(bound);
                glBindFramebuffer(GL_READ_FRAMEBUFFER,read);
            }
        }
    }

    private static int texture(StudioEffect.Sample sample,float progress,int width){
        if(width<48)return 0;
        return switch(sample.effect().type()){
            case DISSOLVE -> {
                // Hold the final outgoing frame, with only one additional texture regardless of show length.
                if(sample.clip()==null)yield 0;
                if(!sample.clip().equals(cut) || sample.elapsed()<last)cut=null;
                last=sample.elapsed();
                if(progress<.5f && outgoing.capture())cut=sample.clip();
                var target=Minecraft.getInstance().getMainRenderTarget();
                yield cut!=null && outgoing.sw==target.viewWidth && outgoing.sh==target.viewHeight?outgoing.snapshot:0;
            }
            case TECHNOLOGICAL_GLITCH,DEFOCUS,GRADE,MONOCHROME,OLD_FILM,BLOOM,SHAKE,SHOCKWAVE,RADIAL_BLUR,
                DISTORTION,CHROMATIC,DAZZLE,RAINDROPS,UNDERWATER,BLACKOUT,DIZZY,NOSTALGIA,VHS,HALLUCINATION,
                PORTAL,BLUR_CUT,PIXELATE -> frame.capture()?frame.snapshot:-1;
            default -> 0;
        };
    }

    static boolean draw(GuiGraphics g,StudioEffect.Sample sample,float x,float y,int width,int height){
        var fx=sample.effect();
        var spec=StudioOptics.spec(fx.type());
        if(program==null)return spec.code()>10;
        float intensity=sample.strength();
        int rgb=0xffffff,index=0;
        float[] controls=new float[4];
        double turns=sample.cycles(1.0/6);
        for(var p:spec.definition().parameters()){
            double value=fx.binding()==null?p.value():fx.binding().value(p,sample.elapsed());
            switch(p.id()){
                case "intensity" -> intensity*=(float)(value/100);
                case "color" -> rgb=(int)value;
                default -> {
                    controls[index++]=(float)value;
                    if(p.id().equals("speed")){
                        var binding=fx.binding();
                        if(binding==null || binding.keys().isEmpty())turns=sample.cycles(value/6);
                        else{
                            double distance=binding.traveled(p,sample.elapsed());
                            if(sample.period()<=0)turns=distance/6000;
                            else{
                                double start=binding.traveled(p,sample.origin());
                                double total=binding.traveled(p,sample.origin()+sample.period())-start;
                                turns=total<=0?0:(distance-start)/total*Math.max(1,Math.round(total/6000));
                            }
                        }
                    }
                }
            }
        }
        if(intensity<=0)return true;
        g.flush();
        float progress=sample.progress();
        int source=texture(sample,progress,width);
        // An incompatible render target cannot be sampled. Keep the world visible in that case.
        if(source<0)return true;
        program.setSampler("FrameTexture",source);
        program.safeGetUniform("HasFrame").set(source==0?0f:1f);
        program.safeGetUniform("Effect").set((float)spec.code());
        program.safeGetUniform("Aspect").set(width/(float)Math.max(1,height));
        program.safeGetUniform("Progress").set(progress);
        program.safeGetUniform("Control").set(controls[0],controls[1],controls[2],controls[3]);
        program.safeGetUniform("Region").set((x-width*.5f)/g.guiWidth(),(y-height*.5f)/g.guiHeight(),
            width/(float)g.guiWidth(),height/(float)g.guiHeight());
        var matrix=g.pose().last().pose();
        var mesh=g.bufferSource().getBuffer(LAYER);
        float w=width*sample.effect().size()/200f,h=height*sample.effect().size()/200f;
        int color=Math.round(intensity*255)<<24|rgb;
        int tick=(int)((turns-Math.floor(turns))*6000);
        mesh.addVertex(matrix,x-w,y-h,0).setColor(color).setUv(0,0).setUv2(tick,0);
        mesh.addVertex(matrix,x-w,y+h,0).setColor(color).setUv(0,1).setUv2(tick,0);
        mesh.addVertex(matrix,x+w,y+h,0).setColor(color).setUv(1,1).setUv2(tick,0);
        mesh.addVertex(matrix,x+w,y-h,0).setColor(color).setUv(1,0).setUv2(tick,0);
        g.flush();
        return true;
    }
}
