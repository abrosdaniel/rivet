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
    public double value(StudioMotion.Channel axis,StudioMotion motion,long ms){
        int base=switch(axis){
            case GAIN->gain;case SPEED->settings().speed();case RADIUS->settings().radius();case DUCK->settings().duck();
            default->throw new IllegalArgumentException("Not a mixer channel");
        };
        if(motion==null || motion.keys().stream().noneMatch(k->k.channel()==axis))return base;
        double v=motion.value(axis,ms);
        return switch(axis){
            case SPEED->Math.clamp(v,50,200);
            case RADIUS->Math.clamp(v,1,256);
            default->Math.clamp(v,0,100);
        };
    }
    // Source position is the integral of speed, including the portion before a trim.
    public long sampleTime(long ms,StudioMotion motion){
        if(motion==null || ms<=0)return sampleTime(ms);
        StudioMotion.Key left=null;
        double total=0;
        for(var right:motion.keys()){
            if(right.channel()!=StudioMotion.Channel.SPEED)continue;
            if(left==null)total=Math.min(ms,right.ms())*right.value();
            else{
                long duration=Math.min(ms,right.ms())-left.ms();
                double span=right.ms()-left.ms();
                double delta=right.value()-left.value();
                switch(left.curve().ease()){
                    case STEP -> total+=duration*left.value();
                    case LINEAR -> total+=duration*(left.value()+delta*duration/(2*span));
                    default -> {
                        double step=duration/32d;
                        for(int i=0;i<32;i++)
                            total+=step*Math.clamp(left.value()+delta*left.curve().at((i+.5)*step/span),50,200);
                    }
                }
            }
            if(ms<=right.ms())return Math.round(total/100);
            left=right;
        }
        if(left==null)return sampleTime(ms);
        return Math.round((total+(ms-left.ms())*left.value())/100);
    }
    public long sampleTime(long ms){return ms*settings().speed()/100;}

    public static final StudioMix DEFAULT=new StudioMix(100,true,false,"",null);
    public StudioMix{
        if(gain<0 || gain>100 || caption.length()>160)throw new IllegalArgumentException("Invalid mix");
    }
    public boolean audible(StudioAsset audio,long ms){
        return audible(audio,ms,null);
    }
    public boolean audible(StudioAsset audio,long ms,StudioMotion motion){
        return ms>=0 && (repeat || sampleTime(ms,motion)*audio.rate()<(audio.size()-44)*500L);
    }
}
