package dev.abros.rivet.client;

import io.github.humbleui.skija.*;
import it.unimi.dsi.fastutil.ints.*;
import java.util.*;

/** CPU-only metrics use the same face, size and style as the Skia renderer. */
final class UiTextMetrics {
    private static Typeface face;
    private static Font font;
    private static final int CACHE_LIMIT=4096;
    private static final Int2FloatLinkedOpenHashMap advances=new Int2FloatLinkedOpenHashMap(256);
    private static final Int2ByteLinkedOpenHashMap supported=new Int2ByteLinkedOpenHashMap(256);
    private static final Int2ObjectLinkedOpenHashMap<String> glyphs=new Int2ObjectLinkedOpenHashMap<>(256);
    static {advances.defaultReturnValue(Float.NaN);}
    private static Font font(){
        if(font==null){
            SkiaNative.load();
            try(var in=UiTextMetrics.class.getResourceAsStream("/assets/rivet/font/notosans.ttf")){
                if(in==null)throw new java.io.IOException("Missing Rivet UI font");
                try(var data=Data.makeFromBytes(in.readAllBytes())){face=Objects.requireNonNull(FontMgr.getDefault().makeFromData(data),"Invalid Rivet UI font");}
                font=new Font(face,10);
                font.setSubpixel(true).setEdging(FontEdging.ANTI_ALIAS);
            }catch(java.io.IOException e){throw new IllegalStateException("Cannot load Rivet font metrics",e);}
        }
        return font;
    }
    static boolean supports(int point){
        byte cached=supported.getAndMoveToLast(point);if(cached!=0)return cached==1;
        if(UiRenderMetrics.ENABLED)UiRenderMetrics.supportQueries++;
        boolean value=font().getUTF32Glyph(point)!=0;supported.putAndMoveToLast(point,(byte)(value?1:-1));
        if(supported.size()>CACHE_LIMIT)supported.removeFirstByte();return value;
    }
    static String glyph(int point){
        String cached=glyphs.getAndMoveToLast(point);if(cached!=null)return cached;
        if(UiRenderMetrics.ENABLED)UiRenderMetrics.glyphStrings++;
        String value=new String(Character.toChars(point));glyphs.putAndMoveToLast(point,value);
        if(glyphs.size()>CACHE_LIMIT)glyphs.removeFirst();return value;
    }
    static float advance(int point,boolean bold,boolean italic){
        int key=(point<<2)|(bold?1:0)|(italic?2:0);float cached=advances.getAndMoveToLast(key);if(!Float.isNaN(cached))return cached;
        if(UiRenderMetrics.ENABLED)UiRenderMetrics.advanceLoads++;
        float value=font().setEmboldened(bold).setSkewX(italic?-.2f:0).measureTextWidth(glyph(point));advances.putAndMoveToLast(key,value);
        if(advances.size()>CACHE_LIMIT)advances.removeFirstFloat();return value;
    }
    static void close(){
        advances.clear();supported.clear();glyphs.clear();var oldFont=font;var oldFace=face;font=null;face=null;
        try{if(oldFont!=null)oldFont.close();}finally{if(oldFace!=null)oldFace.close();}
    }
}
