package dev.abros.rivet.core.skins;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.Arrays;
/** Decode only bounded skin dimensions, then re-encode pixels without uploaded metadata. */
public final class SkinImage {
 private SkinImage(){}
 public static byte[] normalize(byte[] input,int limit)throws IOException{
  return normalize(input,limit,1024);
 }
 public static byte[] normalize(byte[] input,int limit,int maxResolution)throws IOException{
  if(input==null||input.length<33||input.length>limit||!Arrays.equals(Arrays.copyOf(input,8),new byte[]{(byte)137,80,78,71,13,10,26,10})||ByteBuffer.wrap(input,8,4).getInt()!=13||ByteBuffer.wrap(input,12,4).getInt()!=0x49484452)throw new IOException(dev.abros.rivet.core.Messages.text("rivet.core.select_a_png_within_the_size_ac695159"));
  int w=ByteBuffer.wrap(input,16,4).getInt(),h=ByteBuffer.wrap(input,20,4).getInt();if(!SkinSettings.resolution(w)||w>maxResolution||(h!=w&&h!=w/2))throw new IOException(dev.abros.rivet.core.Messages.text("rivet.core.skin_must_be_64_64_or_1fe3d960"));
  var decoded=PngPixels.read(input);if(decoded==null||decoded.getWidth()!=w||decoded.getHeight()!=h)throw new IOException(dev.abros.rivet.core.Messages.text("rivet.core.corrupt_png_cd2a4224"));
  var image=new BufferedImage(w,w,BufferedImage.TYPE_INT_ARGB);image.setRGB(0,0,w,h,decoded.getRGB(0,0,w,h,null,0,w),0,w);
  SkinLayout.normalize(w,h,new SkinLayout.Pixels(){public int get(int x,int y){return image.getRGB(x,y);}public void set(int x,int y,int value){image.setRGB(x,y,value);}});
  var out=new ByteArrayOutputStream();ImageIO.write(image,"PNG",out);return out.toByteArray();
 }
}
