package dev.abros.rivet.client;

import com.mojang.blaze3d.platform.NativeImage;
import dev.abros.rivet.core.skins.*;
import java.io.IOException;

/** CPU-only pixel preparation. Canonical server RGBA PNGs are decoded exactly once. */
final class SkinTextureDecoder {
    static NativeImage decode(byte[] png,boolean cape,int width,int height)throws IOException {
        byte[] pixels=PngPixels.pixelsOnly(png);
        // ImageIO defines the existing colour conversion for indexed/gray/16-bit uploads.
        // Keep that path for noncanonical files; the server publishes 8-bit RGBA PNGs.
        if(pixels[24]!=8||pixels[25]!=6||pixels[26]!=0||pixels[27]!=0||pixels[28]!=0){
            byte[] normalized=cape?CapeImage.normalize(pixels,8*1024*1024):SkinImage.normalize(pixels,8*1024*1024);
            return read(normalized);
        }
        PngPixels.verifyRgbaInflation(pixels,width,height);
        NativeImage image=read(pixels);
        try {
            if(image.getWidth()!=width||image.getHeight()!=height)throw new IOException("Unexpected decoded skin dimensions");
            if(!cape){
                if(height!=width){
                    var square=new NativeImage(width,width,true);
                    try{square.copyFrom(image);}catch(RuntimeException|LinkageError failure){square.close();throw failure;}
                    image.close();image=square;
                }
                var destination=image;
                SkinLayout.normalize(width,height,new SkinLayout.Pixels(){
                    public int get(int x,int y){return destination.getPixelRGBA(x,y);}
                    public void set(int x,int y,int value){destination.setPixelRGBA(x,y,value);}
                });
            }
            return image;
        }catch(IOException|RuntimeException|LinkageError failure){image.close();throw failure;}
    }

    private static NativeImage read(byte[] png)throws IOException {
        var buffer=org.lwjgl.system.MemoryUtil.memAlloc(png.length);
        try{buffer.put(png).flip();return NativeImage.read(NativeImage.Format.RGBA,buffer);}
        finally{org.lwjgl.system.MemoryUtil.memFree(buffer);}
    }
    private SkinTextureDecoder(){}
}
