package dev.abros.rivet.core.skins;

import java.awt.image.BufferedImage;
import java.io.*;
import java.util.Arrays;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PngPixelsTest {
    private static byte[] png()throws IOException{
        var output=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(64,64,BufferedImage.TYPE_INT_ARGB),"PNG",output);
        return output.toByteArray();
    }
    private static byte[] chunk(String type,byte[] body)throws IOException{
        var bytes=new ByteArrayOutputStream();var output=new DataOutputStream(bytes);
        byte[] name=type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        output.writeInt(body.length);output.write(name);output.write(body);
        var crc=new CRC32();crc.update(name);crc.update(body);output.writeInt((int)crc.getValue());
        return bytes.toByteArray();
    }
    private static byte[] insert(byte[] input,int at,byte[] extra)throws IOException{
        var bytes=new ByteArrayOutputStream();bytes.write(input,0,at);bytes.write(extra);bytes.write(input,at,input.length-at);return bytes.toByteArray();
    }
    @Test void borrowsAlreadyCleanBytesAndStripsMetadataWithoutDecoding()throws Exception{
        byte[] original=png();assertSame(original,PngPixels.pixelsOnly(original));
        byte[] metadata=chunk("iCCP",new byte[]{'p',0,0,1,2,3}); // Intentionally invalid compression: never hand it to a decoder.
        assertArrayEquals(original,PngPixels.pixelsOnly(insert(original,33,metadata)));
        assertArrayEquals(original,PngPixels.pixelsOnly(insert(original,original.length-12,chunk("tEXt",new byte[]{'x',0,'y'}))));
    }
    @Test void rejectsCrcAnimationAndUnknownCriticalChunks()throws Exception{
        byte[] original=png(),broken=original.clone();broken[29]^=1;
        assertThrows(IOException.class,()->PngPixels.pixelsOnly(broken));
        assertThrows(IOException.class,()->PngPixels.pixelsOnly(insert(original,33,chunk("acTL",new byte[8]))));
        assertThrows(IOException.class,()->PngPixels.pixelsOnly(insert(original,33,chunk("ABCD",new byte[0]))));
    }
    @Test void rejectsSecondHeaderTrailingDataAndTruncation()throws Exception{
        byte[] original=png();
        assertThrows(IOException.class,()->PngPixels.pixelsOnly(insert(original,33,Arrays.copyOfRange(original,8,33))));
        assertThrows(IOException.class,()->PngPixels.pixelsOnly(Arrays.copyOf(original,original.length+1)));
        assertThrows(IOException.class,()->PngPixels.pixelsOnly(Arrays.copyOf(original,original.length-1)));
        assertThrows(IOException.class,()->PngPixels.pixelsOnly(new byte[33]));
    }
    @Test void nativeRgbaInflationAcceptsOnlyExactScanlineBytes()throws Exception{
        byte[] original=png();assertDoesNotThrow(()->PngPixels.verifyRgbaInflation(PngPixels.pixelsOnly(original),64,64));
        int expected=(64*4+1)*64;
        for(int length:new int[]{expected-1,expected+1,8*1024*1024}){
            var compressed=new ByteArrayOutputStream();
            try(var output=new java.util.zip.DeflaterOutputStream(compressed)){byte[] zeros=new byte[8192];for(int remaining=length;remaining>0;remaining-=Math.min(remaining,zeros.length))output.write(zeros,0,Math.min(remaining,zeros.length));}
            var bytes=new ByteArrayOutputStream();bytes.write(original,0,33);bytes.write(chunk("IDAT",compressed.toByteArray()));bytes.write(chunk("IEND",new byte[0]));
            byte[] malicious=PngPixels.pixelsOnly(bytes.toByteArray());
            assertThrows(IOException.class,()->PngPixels.verifyRgbaInflation(malicious,64,64));
        }
    }
}
