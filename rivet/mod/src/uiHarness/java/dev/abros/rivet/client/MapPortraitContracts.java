package dev.abros.rivet.client;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.model.geom.*;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import static org.lwjgl.opengl.GL33C.*;

/** Deliberately nondefault state catches GL-cache leaks hidden by a normal white GUI. */
final class MapPortraitContracts {
    private record Part(PartPose pose,boolean visible,boolean skip){}
    static void verify(GuiGraphics g)throws Exception{
        var mc=Minecraft.getInstance();g.flush();
        var goat=EntityType.GOAT.create(mc.level);if(goat==null)throw new IllegalStateException("No goat fixture");
        var head=MapMobHeads.of(goat);if(head==null)throw new IllegalStateException("No goat head");
        var originals=new LinkedHashMap<ModelPart,Part>();
        head.parts().forEach(p->p.getAllParts().forEach(part->originals.put(part,new Part(part.storePose(),part.visible,part.skipDraw))));
        var horn=head.parts().getFirst().getChild("left_horn");
        var method=MapMobIcons.class.getDeclaredMethod("bake",GuiGraphics.class,LivingEntity.class,long.class);method.setAccessible(true);
        var targetField=MapMobIcons.class.getDeclaredField("captureTarget");targetField.setAccessible(true);
        var textures=new ArrayList<ResourceLocation>();
        try(var restore=new MapPortraitState()){
            var readTarget=new TextureTarget(32,32,true,Minecraft.ON_OSX);
            try{
                mc.getMainRenderTarget().bindWrite(false);glBindFramebuffer(GL_READ_FRAMEBUFFER,readTarget.frameBufferId);
                RenderSystem.viewport(3,5,511,512);RenderSystem.enableScissor(7,9,111,113);
                RenderSystem.disableDepthTest();RenderSystem.depthMask(false);RenderSystem.disableBlend();RenderSystem.disableCull();
                GlStateManager._blendFuncSeparate(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA,GL_ONE,GL_ZERO);
                RenderSystem.setShaderColor(.6f,.7f,.8f,.9f);GlStateManager._pixelStore(GL_PACK_ALIGNMENT,8);GlStateManager._pixelStore(GL_UNPACK_ALIGNMENT,8);
                GlStateManager._activeTexture(GL_TEXTURE1);GlStateManager._bindTexture(mc.getMainRenderTarget().getColorTextureId());
                var expected=state();
                horn.visible=false;horn.x+=3;
                Object first=method.invoke(null,g,goat,net.minecraft.Util.getMillis());
                if(first==null)throw new IllegalStateException("Missing variant portrait");
                textures.add(texture(first));
                if(!expected.equals(state()))throw new IllegalStateException("Portrait changed GL state: before="+expected+" after="+state());
                if(horn.visible||horn.x!=originals.get(horn).pose().x+3)throw new IllegalStateException("Portrait changed model pose/visibility");
                // A raw glEnable restoration would leave Minecraft's cached scissor flag false.
                RenderSystem.disableScissor();if(glIsEnabled(GL_SCISSOR_TEST))throw new IllegalStateException("Scissor state cache leaked");
                RenderSystem.enableScissor(7,9,111,113);
                Object retained=targetField.get(null);horn.visible=true;
                Object second=method.invoke(null,g,goat,net.minecraft.Util.getMillis());
                if(second==null||retained!=targetField.get(null))throw new IllegalStateException("Portrait target was not reused");
                textures.add(texture(second));
                if(hash(textures.getFirst())==hash(textures.getLast()))throw new IllegalStateException("Different horn visibility produced identical portraits");
                if(!expected.equals(state()))throw new IllegalStateException("Second portrait changed GL state");
                int targetId=((TextureTarget)retained).frameBufferId;MapMobIcons.clear();
                if(targetField.get(null)!=null||glIsFramebuffer(targetId))throw new IllegalStateException("Portrait target survived clear");
                if(!expected.equals(state()))throw new IllegalStateException("Clear changed GL state");
            }finally{readTarget.destroyBuffers();}
        }finally{
            originals.forEach((part,saved)->{part.loadPose(saved.pose());part.visible=saved.visible();part.skipDraw=saved.skip();});
            textures.forEach(id->mc.getTextureManager().release(id));
        }
        System.out.println("RIVET_MAP_PORTRAIT_STATE_OK variants=true scissorCache=true reuse=true cleanup=true");
    }
    private static ResourceLocation texture(Object icon)throws Exception{var method=icon.getClass().getDeclaredMethod("texture");method.setAccessible(true);return (ResourceLocation)method.invoke(icon);}
    private static long hash(ResourceLocation id){
        var pixels=((DynamicTexture)Minecraft.getInstance().getTextureManager().getTexture(id)).getPixels();var crc=new java.util.zip.CRC32();
        for(int y=0;y<pixels.getHeight();y++)for(int x=0;x<pixels.getWidth();x++){int p=pixels.getPixelRGBA(x,y);for(int n=0;n<32;n+=8)crc.update(p>>>n&255);}
        return crc.getValue();
    }
    private static List<Object> state(){
        var state=new ArrayList<Object>();
        for(int key:new int[]{GL_DRAW_FRAMEBUFFER_BINDING,GL_READ_FRAMEBUFFER_BINDING,GL_ACTIVE_TEXTURE,GL_CURRENT_PROGRAM,
            GL_DEPTH_FUNC,GL_BLEND_SRC_RGB,GL_BLEND_DST_RGB,GL_BLEND_SRC_ALPHA,GL_BLEND_DST_ALPHA,GL_PACK_ALIGNMENT,GL_UNPACK_ALIGNMENT})state.add(glGetInteger(key));
        for(int key:new int[]{GL_BLEND,GL_DEPTH_TEST,GL_CULL_FACE,GL_SCISSOR_TEST})state.add(glIsEnabled(key));
        state.add(glGetBoolean(GL_DEPTH_WRITEMASK));
        for(int key:new int[]{GL_VIEWPORT,GL_SCISSOR_BOX}){int[] values=new int[4];glGetIntegerv(key,values);for(int value:values)state.add(value);}
        for(float color:RenderSystem.getShaderColor())state.add(color);
        state.add(glGetInteger(GL_TEXTURE_BINDING_2D));state.add(RenderSystem.getShader());return state;
    }
    private MapPortraitContracts(){}
}
