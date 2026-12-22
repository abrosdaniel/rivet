package dev.abros.rivet.core.skins;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.DataFormatException;
import javax.imageio.ImageIO;

/** Do not pass compressed profiles/text or animation extensions to the image decoder. */
public final class PngPixels {
 private static final Set<Integer> PIXELS=Set.of(0x49484452,0x504c5445,0x74524e53,0x49444154,0x49454e44);
 static BufferedImage read(byte[] input)throws IOException{return ImageIO.read(new ByteArrayInputStream(pixelsOnly(input)));}
 /** Validate every chunk before a decoder sees it. The result may borrow the unchanged input. */
 public static byte[] pixelsOnly(byte[] input)throws IOException{
  if(input==null||input.length<33||ByteBuffer.wrap(input,0,8).getLong()!=0x89504e470d0a1a0aL)throw invalid();
  ByteArrayOutputStream clean=null;boolean end=false,header=false,pixels=false,pixelsEnded=false,palette=false,transparency=false;
  for(int at=8;at<input.length;){
   if(input.length-at<12)throw invalid();int size=ByteBuffer.wrap(input,at,4).getInt();if(size<0||size>input.length-at-12)throw invalid();int type=ByteBuffer.wrap(input,at+4,4).getInt();
   var crc=new CRC32();crc.update(input,at+4,size+4);if((int)crc.getValue()!=ByteBuffer.wrap(input,at+8+size,4).getInt())throw invalid();
   if(type==0x6163544c||!PIXELS.contains(type)&&(input[at+4]&32)==0)throw invalid();
   switch(type){
    case 0x49484452->{if(header||at!=8||size!=13)throw invalid();header=true;}
    case 0x504c5445->{if(!header||palette||pixels||size==0||size>768||size%3!=0)throw invalid();palette=true;}
    case 0x74524e53->{if(!header||transparency||pixels)throw invalid();transparency=true;}
    case 0x49444154->{if(!header||pixelsEnded)throw invalid();pixels=true;}
    case 0x49454e44->{if(!pixels)throw invalid();}
    default->{if(pixels)pixelsEnded=true;}
   }
   if(PIXELS.contains(type)){if(clean!=null)clean.write(input,at,size+12);}
   else if(clean==null){clean=new ByteArrayOutputStream(input.length);clean.write(input,0,at);}
   at+=size+12;if(type==0x49454e44){if(size!=0||at!=input.length)throw invalid();end=true;break;}
  }
  if(!end)throw invalid();return clean==null?input:clean.toByteArray();
 }
 /** Bound zlib expansion before a native decoder reads a validated non-interlaced RGBA8 PNG. */
 public static void verifyRgbaInflation(byte[] pixels,int width,int height)throws IOException{
  if(!SkinSettings.resolution(width)||(height!=width&&height!=width/2)||pixels.length<33
    ||ByteBuffer.wrap(pixels,16,4).getInt()!=width||ByteBuffer.wrap(pixels,20,4).getInt()!=height
    ||pixels[24]!=8||pixels[25]!=6||pixels[26]!=0||pixels[27]!=0||pixels[28]!=0)throw invalid();
  long expected=((long)width*4+1)*height,total=0;var inflater=new Inflater();byte[] buffer=new byte[64*1024];
  try{
   for(int at=8;at<pixels.length;){
    if(pixels.length-at<12)throw invalid();int size=ByteBuffer.wrap(pixels,at,4).getInt();
    if(size<0||size>pixels.length-at-12)throw invalid();
    if(ByteBuffer.wrap(pixels,at+4,4).getInt()==0x49444154&&size>0){
     if(inflater.finished()||!inflater.needsInput())throw invalid();
     inflater.setInput(pixels,at+8,size);
     while(!inflater.needsInput()&&!inflater.finished()){
      int count=inflater.inflate(buffer,0,(int)Math.min(buffer.length,expected-total+1));total+=count;
      if(total>expected||inflater.needsDictionary()||count==0&&!inflater.needsInput()&&!inflater.finished())throw invalid();
     }
     if(inflater.finished()&&inflater.getRemaining()!=0)throw invalid();
    }
    at+=size+12;
   }
   if(!inflater.finished()||total!=expected)throw invalid();
  }catch(DataFormatException malformed){throw invalid();}finally{inflater.end();}
 }
 private static IOException invalid(){return new IOException(dev.abros.rivet.core.Messages.text("rivet.core.corrupt_png_cd2a4224"));}
 private PngPixels(){}
}
