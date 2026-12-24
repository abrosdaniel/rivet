package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import dev.abros.rivet.core.StudioProject.Cue;
import java.util.*;

/** One timeline marker per source time. Curves remain independent in the project format. */
record StudioKeyframe(int ms,List<StudioMotion.Key> motion,List<StudioBinding.Key> parameters) {
    private static StudioBinding binding(Cue q){
        return q.effect()==null?null:q.effect().binding();
    }
    static NavigableSet<Integer> times(Cue q){
        var times=new TreeSet<Integer>();
        if(q.motion()!=null)for(var k:q.motion().keys())times.add(k.ms());
        var b=binding(q);
        if(b!=null)for(var k:b.keys())times.add(k.ms());
        return times.subSet(q.sourceOffset(),true,q.sourceOffset()+q.duration(),true);
    }
    static StudioKeyframe at(Cue q,int ms){
        var b=binding(q);
        return new StudioKeyframe(ms,q.animation().keys().stream().filter(k->k.ms()==ms).toList(),
            b==null?List.of():b.keys().stream().filter(k->k.ms()==ms).toList());
    }
    boolean empty(){return motion.isEmpty() && parameters.isEmpty();}
    static boolean compatible(Cue source,Cue target){
        if(source.kind()!=target.kind())return false;
        if(source.effect()==null)return true;
        var a=binding(source);var b=binding(target);
        return source.effect().type()==target.effect().type()
            && (source.effect().anchor()==null)==(target.effect().anchor()==null)
            && Objects.equals(a==null?null:a.file(),b==null?null:b.file());
    }
    Cue move(Cue q,int to){
        if(ms==to)return q;
        return write(q,true,to);
    }
    Cue remove(Cue q){return write(q,true,null);}
    Cue paste(Cue q,int to){return write(q,false,to);}
    private Cue write(Cue q,boolean remove,Integer to){
        if(empty() || to!=null && (to<q.sourceOffset() || to>q.sourceOffset()+q.duration() || !at(q,to).empty()))
            throw new IllegalArgumentException("Invalid or occupied keyframe");
        if(!motion.isEmpty()){
            var m=q.animation();
            var keys=new ArrayList<>(m.keys());
            if(remove)keys.removeIf(k->k.ms()==ms);
            if(to!=null)for(var k:motion)keys.add(new StudioMotion.Key(k.channel(),to,k.value(),k.curve()));
            keys.sort(Comparator.comparingInt(StudioMotion.Key::ms));
            q=q.animate(new StudioMotion(m.in(),m.out(),m.pause(),keys));
        }
        if(parameters.isEmpty())return q;
        var b=binding(q);
        if(b==null)b=new StudioBinding(null);
        var keys=new ArrayList<>(b.keys());
        if(remove)keys.removeIf(k->k.ms()==ms);
        if(to!=null)for(var k:parameters)keys.add(new StudioBinding.Key(k.id(),to,k.value(),k.curve()));
        keys.sort(Comparator.comparingInt(StudioBinding.Key::ms));
        var effect=q.effect().bind(new StudioBinding(b.file(),b.values(),keys));
        return new Cue(q.id(),q.kind(),q.start(),q.duration(),q.text(),q.group(),q.locked(),q.disabled(),q.keys(),q.pad(),
            q.image(),q.sound(),q.mix(),effect,q.command(),q.source(),q.motion(),q.styles());
    }
}
