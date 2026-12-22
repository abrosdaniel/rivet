package dev.abros.rivet.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.*;
import java.util.zip.CRC32;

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
            if(!before.equals(sample(g)))throw new IllegalStateException("Glyph pixels changed after eviction/reload");
            if(pass==0){UiTextMetrics.close();sizes(true);}
        }
        System.out.println("RIVET_UI_TEXT_CACHE_OK eviction=true reload=true styledMetrics=true supplementary=true nativeFallback=true");
    }
    private static void sizes(boolean empty){
        try{for(String name:new String[]{"advances","supported","glyphs"}){var field=UiTextMetrics.class.getDeclaredField(name);field.setAccessible(true);int size=((java.util.Map<?,?>)field.get(null)).size();if(size>4096||empty&&size!=0)throw new IllegalStateException("Unbounded/stale glyph cache "+name);}}
        catch(ReflectiveOperationException failure){throw new IllegalStateException(failure);}
    }
    static String sample(GuiGraphics g){
        String[] lines={"oreshek228_ @abrosdaniel Не в сети", "iiii WWWW 3000 — Игроки", "abc АБВ Ёё 0123456789", "Жирный курсив: AV fi x\u0301", "Outside font: \uD83D\uDE01 \uD801\uDC00", "Native uniform provider"};
        Style[] styles={Style.EMPTY,Style.EMPTY.withBold(true),Style.EMPTY.withItalic(true),Style.EMPTY.withBold(true).withItalic(true),Style.EMPTY,Style.EMPTY.withFont(net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("minecraft","uniform"))};
        g.fill(8,8,312,88,0xff000000);g.flush();
        UiCanvas.scoped(g,()->{for(int i=0;i<lines.length;i++){
            var text=Component.literal(lines[i]).withStyle(styles[i]);
            Ui.text(g,UiFont.get(),text,12,12+i*12,0xffffffff,false);
        }});g.flush();
        int scale=(int)Minecraft.getInstance().getWindow().getGuiScale();
        var pixels=org.lwjgl.system.MemoryUtil.memAlloc(304*80*scale*scale*4);
        try{org.lwjgl.opengl.GL33C.glReadPixels(8*scale,Minecraft.getInstance().getMainRenderTarget().height-88*scale,304*scale,80*scale,org.lwjgl.opengl.GL33C.GL_RGBA,org.lwjgl.opengl.GL33C.GL_UNSIGNED_BYTE,pixels);var crc=new CRC32();crc.update(pixels);return Long.toHexString(crc.getValue());}
        finally{org.lwjgl.system.MemoryUtil.memFree(pixels);}
    }
}
