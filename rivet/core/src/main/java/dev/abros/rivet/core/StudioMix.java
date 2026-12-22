package dev.abros.rivet.core;

/** Local mixer settings are multiplied by the player's own Minecraft category volume. */
public record StudioMix(int gain,boolean repeat,boolean speech,String caption,StudioPoint origin,Playback playback){
    public record Playback(int speed,int radius,int duck){
        public Playback{
            if(speed<50 || speed>200 || radius<1 || radius>256 || duck<0 || duck>100)
                throw new IllegalArgumentException("Invalid playback settings");
        }
    }
    private static final Playback NORMAL=new Playback(100,16,0);
    public StudioMix(int gain,boolean repeat,boolean speech,String caption,StudioPoint origin){
        this(gain,repeat,speech,caption,origin,null);
    }
    public Playback settings(){return playback==null?NORMAL:playback;}
    public long sampleTime(long ms){return ms*settings().speed()/100;}

    public static final StudioMix DEFAULT=new StudioMix(100,true,false,"",null);
    public StudioMix{
        if(gain<0 || gain>100 || caption.length()>160)throw new IllegalArgumentException("Invalid mix");
    }
    public boolean audible(StudioAsset audio,long ms){
        return ms>=0 && (repeat || sampleTime(ms)*audio.rate()<(audio.size()-44)*500L);
    }
}
