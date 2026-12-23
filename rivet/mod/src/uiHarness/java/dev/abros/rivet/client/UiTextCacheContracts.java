package dev.abros.rivet.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.*;
import java.util.zip.CRC32;
import com.mojang.blaze3d.systems.RenderSystem;
import static org.lwjgl.opengl.GL33C.*;

/** Pixel signature shared by before/after runs, including native glyph fallbacks. */
final class UiTextCacheContracts {
    static void verify(GuiGraphics g){
        int[] points={'i','W','Ж','я',' ',0x301,0x200b,0x10400,0x1f601,0x10ffff};
        float[][] widths=new float[points.length][4];boolean[] supported=new boolean[points.length];
        for(int i=0;i<points.length;i++){supported[i]=UiTextMetrics.supports(points[i]);for(int style=0;style<4;style++)widths[i][style]=UiTextMetrics.advance(points[i],(style&1)!=0,(style&2)!=0);}
        if(supported[supported.length-1])throw new IllegalStateException("Fixture requires an unsupported noncharacter");
        if(UiTextMetrics.advance(0x200b,false,false)!=0)throw new IllegalStateException("Zero-width space changed advance");
        String before=sample(g);
        // Overflow each bounded cache, including supplementary codepoints and all styles.
        for(int point=0x10000;point<0x11400;point++){UiTextMetrics.supports(point);UiTextMetrics.glyph(point);UiTextMetrics.advance(point,(point&1)!=0,(point&2)!=0);}
        sizes(false);
        for(int pass=0;pass<2;pass++){
            for(int i=0;i<points.length;i++){
                if(UiTextMetrics.supports(points[i])!=supported[i])throw new IllegalStateException("Glyph support changed after eviction/reload");
                for(int style=0;style<4;style++)if(Float.floatToIntBits(widths[i][style])!=Float.floatToIntBits(UiTextMetrics.advance(points[i],(style&1)!=0,(style&2)!=0)))throw new IllegalStateException("Styled advance changed after eviction/reload");
            }
            String after = sample(g);
            if(!before.equals(after))throw new IllegalStateException("Glyph pixels changed after "
                    + (pass == 0 ? "eviction" : "reload") + ": " + before + " -> " + after);
            if(pass==0){UiTextMetrics.close();sizes(true);}
        }
        System.out.println("RIVET_UI_TEXT_CACHE_OK eviction=true reload=true styledMetrics=true supplementary=true nativeFallback=true");
    }
    private static void sizes(boolean empty){
        try{for(String name:new String[]{"advances","supported","glyphs"}){var field=UiTextMetrics.class.getDeclaredField(name);field.setAccessible(true);int size=((java.util.Map<?,?>)field.get(null)).size();if(size>4096||empty&&size!=0)throw new IllegalStateException("Unbounded/stale glyph cache "+name);}}
        catch(ReflectiveOperationException failure){throw new IllegalStateException(failure);}
    }
    static String sample(GuiGraphics g){
        // Title-screen fade, previously drawn controls and native glyph depth must
        // not become part of the before/after comparison.
        UiCanvas.flush(g);
        g.flush();
        var mc = Minecraft.getInstance();
        int scale = (int) mc.getWindow().getGuiScale();
        float[] tint = RenderSystem.getShaderColor().clone();
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        boolean depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
        int[] box = new int[4];
        glGetIntegerv(GL_SCISSOR_BOX, box);
        try {
            glEnable(GL_SCISSOR_TEST);
            glScissor(8*scale, mc.getMainRenderTarget().height-88*scale, 304*scale, 80*scale);
            glDepthMask(true);
            glClearBufferfv(GL_COLOR, 0, new float[]{0,0,0,1});
            glClearBufferfv(GL_DEPTH, 0, new float[]{1,0,0,0});
        } finally {
            glDepthMask(depthMask);
            glScissor(box[0], box[1], box[2], box[3]);
            if (!scissor) glDisable(GL_SCISSOR_TEST);
        }
        try {
            RenderSystem.setShaderColor(1,1,1,1);
            return drawSample(g, scale);
        } finally {
            RenderSystem.setShaderColor(tint[0],tint[1],tint[2],tint[3]);
        }
    }
    private static String drawSample(GuiGraphics g, int scale){
        String[] lines={"oreshek228_ @abrosdaniel Не в сети", "iiii WWWW 3000 — Игроки", "abc АБВ Ёё 0123456789", "Жирный курсив: AV fi x\u0301", "Outside font: \uD83D\uDE01 \uD801\uDC00", "Native uniform provider"};
        Style[] styles={Style.EMPTY,Style.EMPTY.withBold(true),Style.EMPTY.withItalic(true),Style.EMPTY.withBold(true).withItalic(true),Style.EMPTY,Style.EMPTY.withFont(net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("minecraft","uniform"))};
        UiCanvas.scoped(g,()->{for(int i=0;i<lines.length;i++){
            var text=Component.literal(lines[i]).withStyle(styles[i]);
            Ui.text(g,UiFont.get(),text,12,12+i*12,0xffffffff,false);
        }});g.flush();
        var pixels=org.lwjgl.system.MemoryUtil.memAlloc(304*80*scale*scale*4);
        try{org.lwjgl.opengl.GL33C.glReadPixels(8*scale,Minecraft.getInstance().getMainRenderTarget().height-88*scale,304*scale,80*scale,org.lwjgl.opengl.GL33C.GL_RGBA,org.lwjgl.opengl.GL33C.GL_UNSIGNED_BYTE,pixels);if(glGetError()!=GL_NO_ERROR)throw new IllegalStateException("Cannot capture glyph sample");
            var crc=new CRC32();crc.update(pixels);return Long.toHexString(crc.getValue());}
        finally{org.lwjgl.system.MemoryUtil.memFree(pixels);}
    }
}
