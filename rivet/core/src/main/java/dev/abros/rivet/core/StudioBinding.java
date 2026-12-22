package dev.abros.rivet.core;

import java.util.*;

/** Per-instance overrides. A null file refers to the bundled version of the legacy effect. */
public record StudioBinding(StudioAsset file,Map<String,Double> values,List<Key> keys){
    public record Key(String id,int ms,double value,StudioMotion.Curve curve){
        public Key{
            check(id,value);
            if(ms<0 || ms>3600000 || curve==null)throw new IllegalArgumentException();
        }
    }
    private static void check(String id,double value){
        if(!id.matches("[A-Za-z][A-Za-z0-9_]{0,23}") || !(Math.abs(value)<=0xffffff))throw new IllegalArgumentException();
    }
    public StudioBinding{
        values=Map.copyOf(values);keys=List.copyOf(keys);
        if(file!=null && !file.program() || values.size()>12 || keys.size()>48)throw new IllegalArgumentException();
        values.forEach(StudioBinding::check);
        var seen=new HashSet<String>();
        for(var k:keys)if(!seen.add(k.id+":"+k.ms))throw new IllegalArgumentException();
    }
    public StudioBinding(StudioAsset file){this(file,Map.of(),List.of());}
    public double value(StudioPackage.Parameter p,int ms){
        Key left=null,right=null;
        for(var k:keys)if(k.id.equals(p.id())){
            if(k.ms<=ms && (left==null || left.ms<k.ms))left=k;
            if(k.ms>ms && (right==null || right.ms>k.ms))right=k;
        }
        double base=p.clamp(values.getOrDefault(p.id(),p.value()));
        if(left==null)return right==null?base:p.clamp(right.value);
        double a=p.clamp(left.value);
        if(right==null || p.type().equals("bool"))return a;
        double b=p.clamp(right.value);
        double t=left.curve.at((ms-left.ms)/(double)(right.ms-left.ms));
        if(!p.type().equals("color"))return p.clamp(a+(b-a)*t);
        int color=0;
        for(int shift=0;shift<=16;shift+=8){
            int x=((int)a>>shift)&255,y=((int)b>>shift)&255;
            color|=Math.clamp(Math.round(x+(y-x)*t),0,255)<<shift;
        }
        return color;
    }
}
