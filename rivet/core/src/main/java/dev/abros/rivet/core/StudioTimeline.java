package dev.abros.rivet.core;

import static dev.abros.rivet.core.StudioProject.*;
import java.util.*;

/** One immutable edit per gesture. Snapping is evaluated in time units at the current zoom. */
public final class StudioTimeline {
    public enum Grip { START, BODY, END }
    private StudioTimeline() {}

    public static Scene drag(Scene scene, int index, Grip grip, int delta, int tolerance) {
        var anchor=scene.cues().get(index);
        var selected=new ArrayList<Cue>();
        var edges=new TreeSet<Integer>();
        if(scene.markers()!=null)edges.addAll(scene.markers());
        edges.add(0);
        edges.add(scene.length());
        for(var cue:scene.cues()) {
            if(cue==anchor || grip==Grip.BODY && anchor.group()!=null && anchor.group().equals(cue.group()))
                selected.add(cue);
            else {edges.add(cue.start());edges.add(cue.start()+cue.duration());}
        }
        int min=-scene.length(),max=scene.length();
        for(var cue:selected) {
            if(Boolean.TRUE.equals(cue.locked()))return scene;
            int shortest=cue.keys()==null?100:Math.max(100,cue.keys().getLast().ms());
            min=Math.max(min,grip==Grip.END?shortest-cue.duration():-cue.start());
            max=Math.min(max,grip==Grip.START?cue.duration()-shortest:scene.length()-cue.start()-cue.duration());
        }
        int shift=Math.clamp(delta,min,max);
        int distance=tolerance;
        for(var cue:selected) {
            for(int edge:edges) {
                for(var side:List.of(Grip.START,Grip.END)) {
                    if(grip!=Grip.BODY && grip!=side)continue;
                    int candidate=edge-cue.start()-(side==Grip.END?cue.duration():0);
                    int gap=Math.abs(candidate-delta);
                    if(candidate>=min && candidate<=max && gap<=distance) {distance=gap;shift=candidate;}
                }
            }
        }
        var result=new ArrayList<Cue>();
        for(var cue:scene.cues()) {
            if(!selected.contains(cue))result.add(cue);
            else result.add(new Cue(cue.id(),cue.kind(),cue.start()+(grip==Grip.END?0:shift),
                cue.duration()+(grip==Grip.START?-shift:grip==Grip.END?shift:0),
                cue.text(),cue.group(),cue.locked(),cue.disabled(),cue.keys(),cue.pad(),cue.image(),cue.sound(),cue.mix(),cue.effect(),cue.command(),cue.source(),cue.motion(),cue.styles()));
        }
        return new Scene(scene.id(),scene.name(),scene.length(),scene.manual(),result,scene.markers(),scene.camera(),scene.actorTarget(),scene.cinematic());
    }
}
