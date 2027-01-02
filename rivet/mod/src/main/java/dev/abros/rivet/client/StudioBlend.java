package dev.abros.rivet.client;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.vertex.*;
import dev.abros.rivet.core.StudioMotion.Blend;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.*;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import static org.lwjgl.opengl.GL30.*;

/** One reusable transparent layer and one background copy, independent of track count. */
final class StudioBlend {
    private static ShaderInstance program;
    private static TextureTarget layer;
    private static final StudioFilm.Snapshot background=new StudioFilm.Snapshot();
    private static int read,draw;
    private static final RenderType PASS=RenderType.create("rivet_studio_blend",DefaultVertexFormat.POSITION_COLOR,
        VertexFormat.Mode.QUADS,256,false,false,RenderType.CompositeState.builder()
            .setShaderState(new RenderStateShard.ShaderStateShard(()->program))
            .setDepthTestState(RenderStateShard.NO_DEPTH_TEST).setCullState(RenderStateShard.NO_CULL)
            .setWriteMaskState(RenderStateShard.COLOR_WRITE).createCompositeState(false));
    static void register(RegisterShadersEvent event){
        program=null;
        try{
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                ResourceLocation.fromNamespaceAndPath("rivet","studio_blend"),DefaultVertexFormat.POSITION_COLOR),s->program=s);
        }catch(Exception e){com.mojang.logging.LogUtils.getLogger().warn("Studio blend unavailable",e);}
    }
    static void reset(){
        background.close();
        if(layer!=null)layer.destroyBuffers();
        layer=null;
    }
    static boolean begin(GuiGraphics g,Blend mode){
        if(mode==null || mode==Blend.NORMAL || program==null)return false;
        g.flush();
        if(!background.capture())return false;
        read=glGetInteger(GL_READ_FRAMEBUFFER_BINDING);draw=glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        boolean ready=false;
        try{
            if(layer==null)layer=new TextureTarget(background.sw,background.sh,false,Minecraft.ON_OSX);
            else if(layer.width!=background.sw || layer.height!=background.sh)layer.resize(background.sw,background.sh,Minecraft.ON_OSX);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,layer.frameBufferId);
            glClearBufferfv(GL_COLOR,0,new float[4]);
            ready=true;return true;
        }finally{if(!ready)restore();}
    }
    private static void restore(){
        glBindFramebuffer(GL_READ_FRAMEBUFFER,read);glBindFramebuffer(GL_DRAW_FRAMEBUFFER,draw);
    }
    static void finish(GuiGraphics g,Blend mode){
        restore();
        program.setSampler("Base",background.snapshot);
        program.setSampler("Layer",layer.getColorTextureId());
        program.safeGetUniform("Mode").set((float)mode.ordinal());
        var m=g.pose().last().pose();
        var out=g.bufferSource().getBuffer(PASS);
        int w=g.guiWidth(),h=g.guiHeight();
        out.addVertex(m,0,0,0).setColor(-1);
        out.addVertex(m,0,h,0).setColor(-1);
        out.addVertex(m,w,h,0).setColor(-1);
        out.addVertex(m,w,0,0).setColor(-1);
        g.flush();
    }
}
