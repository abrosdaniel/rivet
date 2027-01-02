package dev.abros.rivet.core;

import java.util.*;
import static dev.abros.rivet.core.StudioSequence.*;

/** Absolute timeline coordinates. Moving elements never attract themselves. */
public final class StudioSnap {
    private final NavigableSet<Integer> marks=new TreeSet<>(),points=new TreeSet<>();
    private final int length,grid;
    public StudioSnap(StudioSequence doc,Set<UUID> moving,int cursor,int movingMark,int grid){
        length=doc.length();this.grid=grid;
        points.add(0);points.add(length);
        if(cursor>=0)points.add(cursor);
        for(var mark:doc.anchors())if(mark.ms()!=movingMark)marks.add(mark.ms());
        if(doc.camera()!=null)for(var k:doc.camera().shots())if(!moving.contains(k.id()))points.add(k.ms());
        for(var t:doc.tracks())for(var c:t.clips()){
            var q=c.cue();
            if(moving.contains(q.id()))continue;
            int start=q.start(),end=start+q.duration(),origin=start-q.sourceOffset();
            points.add(start);points.add(end);
            if(q.command()!=null)continue;
            var m=q.transitions();
            points.add(start+m.in().ms());points.add(end-m.out().ms());
            for(var k:m.keys())add(origin+k.ms(),start,end);
            if(q.effect()!=null && q.effect().binding()!=null)
                for(var k:q.effect().binding().keys())add(origin+k.ms(),start,end);
        }
    }
    private void add(int at,int start,int end){if(at>=start && at<=end)points.add(at);}
    private static Integer nearest(NavigableSet<Integer> set,int at){
        var lo=set.floor(at);var hi=set.ceiling(at);
        if(lo==null)return hi;
        if(hi==null)return lo;
        return at-lo<=hi-at?lo:hi;
    }
    public Snap resolve(int raw,int tolerance,int... origins){
        if(tolerance<0)return new Snap(raw,-1);
        for(int pass=0;pass<3;pass++){
            if(pass==2 && grid<=0)break;
            int distance=tolerance+1;
            Snap best=null;
            for(int origin:origins){
                int at=origin+raw;
                Integer target=pass==2?Integer.valueOf(Math.round((float)at/grid)*grid):nearest(pass==0?marks:points,at);
                if(target==null || target<0 || target>length)continue;
                int gap=Math.abs(target-at);
                if(gap<distance){distance=gap;best=new Snap(target-origin,target);}
            }
            if(best!=null)return best;
        }
        return new Snap(raw,-1);
    }
}
