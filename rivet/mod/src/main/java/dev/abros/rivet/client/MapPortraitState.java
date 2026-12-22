package dev.abros.rivet.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import net.minecraft.client.renderer.ShaderInstance;
import static org.lwjgl.opengl.GL33C.*;

/** State changed by the vanilla entity-cutout portrait pass, including Minecraft's state caches. */
final class MapPortraitState implements AutoCloseable {
    private final int draw=glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),read=glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
    private final int active=glGetInteger(GL_ACTIVE_TEXTURE),program=glGetInteger(GL_CURRENT_PROGRAM);
    private final int vao=glGetInteger(GL_VERTEX_ARRAY_BINDING),array=glGetInteger(GL_ARRAY_BUFFER_BINDING);
    private final int depthFunction=glGetInteger(GL_DEPTH_FUNC);
    private final boolean depth=glIsEnabled(GL_DEPTH_TEST),depthWrite=glGetBoolean(GL_DEPTH_WRITEMASK);
    private final boolean blend=glIsEnabled(GL_BLEND),cull=glIsEnabled(GL_CULL_FACE),scissor=glIsEnabled(GL_SCISSOR_TEST);
    private final int src=glGetInteger(GL_BLEND_SRC_RGB),dst=glGetInteger(GL_BLEND_DST_RGB);
    private final int srcAlpha=glGetInteger(GL_BLEND_SRC_ALPHA),dstAlpha=glGetInteger(GL_BLEND_DST_ALPHA);
    private final int[] viewport=new int[4],clip=new int[4],bindings=new int[3],shaderTextures=new int[3];
    private final int[] storeKeys={GL_PACK_ALIGNMENT,GL_PACK_ROW_LENGTH,GL_PACK_SKIP_PIXELS,GL_PACK_SKIP_ROWS,
        GL_UNPACK_ALIGNMENT,GL_UNPACK_ROW_LENGTH,GL_UNPACK_SKIP_PIXELS,GL_UNPACK_SKIP_ROWS};
    private final int[] stores=new int[storeKeys.length];
    private final float[] color=RenderSystem.getShaderColor().clone(),clear=new float[4];
    private final boolean[] colorWrite=new boolean[4];
    private final double clearDepth=glGetDouble(GL_DEPTH_CLEAR_VALUE);
    private final ShaderInstance shader=RenderSystem.getShader();

    MapPortraitState(){
        glGetIntegerv(GL_VIEWPORT,viewport);glGetIntegerv(GL_SCISSOR_BOX,clip);glGetFloatv(GL_COLOR_CLEAR_VALUE,clear);
        try(var stack=org.lwjgl.system.MemoryStack.stackPush()){
            var mask=stack.malloc(4);glGetBooleanv(GL_COLOR_WRITEMASK,mask);
            for(int i=0;i<4;i++)colorWrite[i]=mask.get(i)!=0;
        }
        for(int i=0;i<bindings.length;i++){
            GlStateManager._activeTexture(GL_TEXTURE0+i);bindings[i]=glGetInteger(GL_TEXTURE_BINDING_2D);
            shaderTextures[i]=RenderSystem.getShaderTexture(i);
        }
        GlStateManager._activeTexture(active);
        for(int i=0;i<stores.length;i++)stores[i]=glGetInteger(storeKeys[i]);
    }
    @Override public void close(){
        // clear() invalidates ShaderInstance.lastProgramId before restoring the GL binding;
        // the next draw must not skip its program bind based on the portrait's shader cache.
        var current=RenderSystem.getShader();if(current!=null)current.clear();
        RenderSystem.setShader(()->shader);glUseProgram(program);BufferUploader.invalidate();
        glBindVertexArray(vao);glBindBuffer(GL_ARRAY_BUFFER,array);
        for(int i=0;i<bindings.length;i++){
            GlStateManager._activeTexture(GL_TEXTURE0+i);GlStateManager._bindTexture(bindings[i]);
            RenderSystem.setShaderTexture(i,shaderTextures[i]);
        }
        GlStateManager._activeTexture(active);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER,draw);glBindFramebuffer(GL_READ_FRAMEBUFFER,read);
        RenderSystem.viewport(viewport[0],viewport[1],viewport[2],viewport[3]);
        if(scissor)RenderSystem.enableScissor(clip[0],clip[1],clip[2],clip[3]);else RenderSystem.disableScissor();
        GlStateManager._depthFunc(depthFunction);GlStateManager._depthMask(depthWrite);
        if(depth)GlStateManager._enableDepthTest();else GlStateManager._disableDepthTest();
        GlStateManager._blendFuncSeparate(src,dst,srcAlpha,dstAlpha);
        if(blend)GlStateManager._enableBlend();else GlStateManager._disableBlend();
        if(cull)GlStateManager._enableCull();else GlStateManager._disableCull();
        for(int i=0;i<stores.length;i++)GlStateManager._pixelStore(storeKeys[i],stores[i]);
        RenderSystem.setShaderColor(color[0],color[1],color[2],color[3]);
        RenderSystem.clearColor(clear[0],clear[1],clear[2],clear[3]);
        RenderSystem.clearDepth(clearDepth);GlStateManager._colorMask(colorWrite[0],colorWrite[1],colorWrite[2],colorWrite[3]);
    }
}
