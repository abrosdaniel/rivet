package dev.abros.rivet.core;

import java.io.IOException;
import java.nio.*;
import java.util.Arrays;

/** Bounded mono PCM. No platform codecs, external paths, extension chunks or tags. */
public final class StudioPcm {
    private static final int HEADER=44;
    private final byte[] samples;
    private final int rate;
    private final int maximum;
    private final int[] peaks=new int[96];

    private StudioPcm(int rate,byte[] samples){
        this.rate=rate;
        this.samples=samples;
        var data=ByteBuffer.wrap(samples).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<samples.length/2;i++){
            int bucket=(int)((long)i*peaks.length/(samples.length/2));
            peaks[bucket]=Math.max(peaks[bucket],Math.abs((int)data.getShort()));
        }
        maximum=Math.max(1,Arrays.stream(peaks).max().orElse(0));
    }
    public int normalizedPeak(int ms){return peak(ms)*8/maximum;}
    public int size(){return samples.length;}
    public static int sampleRate(byte[] wav)throws IOException{
        if(wav.length<HEADER+2 || wav.length>StudioAsset.MAX_BYTES || (wav.length&1)!=0)
            throw new IOException("Invalid PCM size");
        var b=ByteBuffer.wrap(wav);
        if(b.getInt(0)!=0x52494646 || b.getInt(8)!=0x57415645 || b.getInt(12)!=0x666d7420 || b.getInt(36)!=0x64617461)
            throw new IOException("Expected RIFF WAVE fmt data");
        b.order(ByteOrder.LITTLE_ENDIAN);
        int rate=b.getInt(24);
        if(b.getInt(4)!=wav.length-8 || b.getInt(16)!=16 || b.getShort(20)!=1 || b.getShort(22)!=1
            || rate<8000 || rate>48000 || b.getInt(28)!=rate*2 || b.getShort(32)!=2 || b.getShort(34)!=16
            || b.getInt(40)!=wav.length-HEADER || wav.length-HEADER<rate/5)
            throw new IOException("Expected mono PCM16, at least 100 ms");
        return rate;
    }
    public static StudioPcm decode(StudioAsset asset,byte[] wav)throws IOException{
        if(!asset.audio() || wav.length!=asset.size() || sampleRate(wav)!=asset.rate() || !Hashes.sha256(wav).equals(asset.hash()))
            throw new IOException("Invalid audio asset");
        return new StudioPcm(asset.rate(),Arrays.copyOfRange(wav,HEADER,wav.length));
    }
    public int rate(){return rate;}
    public int duration(){return (int)(samples.length*500L/rate);}
    public int peak(int ms){
        long sample=(long)ms*rate/1000;
        return peaks[(int)((sample%(samples.length/2))*peaks.length/(samples.length/2))];
    }
    public int position(long ms){return (int)((ms*rate/1000)%(samples.length/2))*2;}
    public int read(ByteBuffer dest,int offset){
        while(dest.remaining()>=2){
            int n=Math.min(dest.remaining()&~1,samples.length-offset);
            dest.put(samples,offset,n);
            offset=(offset+n)%samples.length;
        }
        return offset;
    }
}
