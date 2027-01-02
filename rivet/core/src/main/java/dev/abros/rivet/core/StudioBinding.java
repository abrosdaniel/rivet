package dev.abros.rivet.core;

import java.util.*;

/** Per-instance overrides. A null file refers to the bundled version of the legacy effect. */
public record StudioBinding(StudioAsset file,Map<String,Double> values,List<Key> keys){
    public record Key(String id,int ms,double value,StudioMotion.Curve curve){
        public Key{
            check(id,value);
            if(ms<0 || ms>StudioSequence.MAX_TIME || curve==null)throw new IllegalArgumentException();
        }
    }
    private static void check(String id,double value){
        if(!id.matches("[A-Za-z][A-Za-z0-9_]{0,23}") || !(Math.abs(value)<=0xffffff))throw new IllegalArgumentException();
    }
    public StudioBinding{
        values=Map.copyOf(values);
        // Keep equal-time properties together. Rendering and seeking need only one forward pass.
        keys=keys.size()<2?List.copyOf(keys):keys.stream().sorted(Comparator.comparingInt(Key::ms)).toList();
        if(file!=null && !file.program() && !file.model() && !file.video() || values.size()>12)throw new IllegalArgumentException();
        values.forEach(StudioBinding::check);
        var seen=new HashSet<String>();
        for(var k:keys)if(!seen.add(k.id+":"+k.ms))throw new IllegalArgumentException();
    }
    public StudioBinding(StudioAsset file){this(file,Map.of(),List.of());}
    /** Integral of an animated speed. Seeking and playing from the beginning give the same phase. */
    public double traveled(StudioPackage.Parameter speed,int ms){
        Key left=null;
        double sum=0;
        for(var right:keys){
            if(!right.id.equals(speed.id()))continue;
            if(left==null){
                sum=Math.min(ms,right.ms)*speed.clamp(right.value);
            }else{
                double span=right.ms-left.ms;
                double duration=Math.min(ms-left.ms,span);
                double a=speed.clamp(left.value),b=speed.clamp(right.value);
                switch(left.curve.ease()){
                    case STEP -> sum+=duration*a;
                    case LINEAR -> sum+=duration*(a+(b-a)*duration/(2*span));
                    default -> {
                        double dt=duration/16;
                        for(int j=0;j<16;j++){
                            double t=left.curve.at((j+.5)*dt/span);
                            sum+=dt*speed.clamp(a+(b-a)*t);
                        }
                    }
                }
            }
            if(ms<=right.ms)return sum;
            left=right;
        }
        if(left==null)return ms*speed.clamp(values.getOrDefault(speed.id(),speed.value()));
        return sum+(ms-left.ms)*speed.clamp(left.value);
    }

    public double value(StudioPackage.Parameter p,int ms){
        Key left=null,right=null;
        for(var k:keys)if(k.id.equals(p.id())){
            if(k.ms>ms){right=k;break;}
            left=k;
        }
        double base=p.clamp(values.getOrDefault(p.id(),p.value()));
        if(left==null)return right==null || p.type().equals("bool")?base:p.clamp(right.value);
        double a=p.clamp(left.value);
        if(right==null || p.type().equals("bool"))return a;
        double b=p.clamp(right.value);
        double t=left.curve.at((ms-left.ms)/(double)(right.ms-left.ms));
        if(!p.type().equals("color"))return p.clamp(a+(b-a)*t);
        return rgb((int)a,(int)b,t);
    }
    static int rgb(int a,int b,double t){
        int color=0;
        for(int shift=0;shift<=16;shift+=8){
            int x=(a>>shift)&255,y=(b>>shift)&255;
            color|=Math.clamp(Math.round(x+(y-x)*t),0,255)<<shift;
        }
        return color;
    }
}
