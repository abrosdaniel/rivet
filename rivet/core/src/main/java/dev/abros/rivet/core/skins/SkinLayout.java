package dev.abros.rivet.core.skins;

/** Shared legacy/alpha rules. Pixel channels are untouched; alpha occupies the high byte. */
public final class SkinLayout {
    public interface Pixels {
        int get(int x,int y);
        void set(int x,int y,int value);
    }

    /** The square destination already contains the source; unused legacy rows must be zero. */
    public static void normalize(int width,int sourceHeight,Pixels image) {
        if(!SkinSettings.resolution(width)||(sourceHeight!=width&&sourceHeight!=width/2))
            throw new IllegalArgumentException("Invalid skin layout");
        int scale=width/64;
        if(sourceHeight==width/2){
            int[][] parts={{4,16,16,32,4,4},{8,16,16,32,4,4},{0,20,24,32,4,12},
                {4,20,16,32,4,12},{8,20,8,32,4,12},{12,20,16,32,4,12},
                {44,16,-8,32,4,4},{48,16,-8,32,4,4},{40,20,0,32,4,12},
                {44,20,-8,32,4,12},{48,20,-16,32,4,12},{52,20,-8,32,4,12}};
            for(var p:parts)for(int y=0;y<p[5]*scale;y++)for(int x=0;x<p[4]*scale;x++)
                image.set((p[0]+p[2]+p[4])*scale-1-x,(p[1]+p[3])*scale+y,
                    image.get(p[0]*scale+x,p[1]*scale+y));
            boolean solid=true;
            for(int y=0;y<32*scale&&solid;y++)for(int x=32*scale;x<64*scale;x++)
                if((image.get(x,y)>>>24)<128){solid=false;break;}
            if(solid)for(int y=0;y<32*scale;y++)for(int x=32*scale;x<64*scale;x++)
                image.set(x,y,image.get(x,y)&0xFFFFFF);
        }
        opaque(image,0,0,32*scale,16*scale);
        opaque(image,0,16*scale,64*scale,32*scale);
        opaque(image,16*scale,48*scale,48*scale,64*scale);
    }

    private static void opaque(Pixels image,int left,int top,int right,int bottom){
        for(int y=top;y<bottom;y++)for(int x=left;x<right;x++)image.set(x,y,image.get(x,y)|0xFF000000);
    }
    private SkinLayout(){}
}
