package dev.abros.rivet.core;

import java.util.ArrayList;
import java.util.List;
import static dev.abros.rivet.core.StudioProject.*;

/** The simple transition inspector only edits curves it can represent exactly. */
public record StudioFade(int color,int opacity,int inMs,int outMs) {
    public List<Key> keys(int duration){
        if(inMs<0 || outMs<0 || inMs>duration || outMs>duration-inMs || opacity<1 || opacity>100)
            throw new IllegalArgumentException("Invalid transition");
        var result=new ArrayList<Key>();
        if(inMs>0)result.add(new Key(0,0,color,Curve.SMOOTH));
        result.add(new Key(inMs,opacity,color,Curve.SMOOTH));
        if(outMs>0){
            if(duration-outMs>inMs)result.add(new Key(duration-outMs,opacity,color,Curve.SMOOTH));
            result.add(new Key(duration,0,color,Curve.SMOOTH));
        }
        return List.copyOf(result);
    }
    public static StudioFade read(Cue cue){
        if(cue.kind()!=Kind.FADE)return null;
        var original=sourceFade(cue);
        return original==null?null:original.fit(cue.duration());
    }
    /** Keep the chosen edge times until they overlap, then share the available time. */
    public StudioFade fit(int duration){
        long sum=(long)inMs+outMs;
        if(sum<=duration)return this;
        int in=(int)Math.round((double)duration*inMs/sum);
        if(duration>=2 && inMs>0 && outMs>0)in=Math.clamp(in,1,duration-1);
        return new StudioFade(color,opacity,in,duration-in);
    }
    private static StudioFade sourceFade(Cue cue){
        int duration=cue.sourceLength();
        var keys=cue.keys();
        if(keys==null)return new StudioFade(0,100,duration/4,duration/4);
        var visible=keys.stream().filter(k->k.opacity()>0).toList();
        if(visible.isEmpty())return null;
        var peak=visible.getFirst();
        int tail=keys.getLast().opacity()==0?duration-visible.getLast().ms():0;
        var fade=new StudioFade(peak.color(),peak.opacity(),peak.ms(),tail);
        return fade.keys(duration).equals(keys)?fade:null;
    }
}
