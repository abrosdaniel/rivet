package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import dev.abros.rivet.core.StudioProject.Cue;
import java.util.*;

/** One timeline marker per source time. Curves remain independent in the project format. */
record StudioKeyframe(int ms,List<StudioMotion.Key> motion,List<StudioBinding.Key> parameters) {
    private static StudioBinding binding(Cue q){
        return q.effect()==null?null:q.effect().binding();
    }
    // A selected instant belongs to the clip, regardless of which inspector is open.
    static boolean recording(Cue q,int head,boolean auto){
        return q!=null && head>=q.start() && head<=q.start()+q.duration()
            && (auto || !times(q).isEmpty());
    }
    // Before the first sample the player holds its value. Preserve the previous
    // pose when adding an independent channel to an existing animation.
    static StudioMotion preserve(Cue q,int ms,StudioMotion next,boolean auto){
        var old=q.animation();
        var previous=times(q).lower(ms);
        if(previous==null && !auto)return next;
        int from=previous==null?q.sourceOffset():previous;
        if(from>=ms)return next;
        for(var k:next.keys()){
            var axis=k.channel();
            if(k.ms()!=ms || old.keys().stream().anyMatch(a->a.channel()==axis)
                || next.keys().stream().anyMatch(a->a.channel()==axis && a.ms()<ms))continue;
            next=next.key(null,new StudioMotion.Key(axis,from,q.property(axis,from),k.curve()));
        }
        return next;
    }
    static StudioBinding write(Cue q,StudioPackage.Parameter p,int ms,double value,StudioMotion.Curve curve,boolean explicit,boolean auto){
        var base=binding(q);
        if(base==null)base=new StudioBinding(null);
        var values=new TreeMap<>(base.values());
        var keys=new ArrayList<>(base.keys());
        boolean animated=keys.stream().anyMatch(k->k.id().equals(p.id()));
        if(explicit || animated || auto || !times(q).isEmpty()){
            var previous=times(q).lower(ms);
            if(!animated && ms>q.sourceOffset() && (previous!=null || auto)){
                int from=previous==null?q.sourceOffset():previous;
                keys.add(new StudioBinding.Key(p.id(),from,base.value(p,from),curve));
            }
            keys.removeIf(k->k.id().equals(p.id()) && k.ms()==ms);
            keys.add(new StudioBinding.Key(p.id(),ms,value,curve));
        }else values.put(p.id(),value);
        return new StudioBinding(base.file(),values,keys);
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
    StudioKeyframe only(String property){
        if(property==null)return this;
        return new StudioKeyframe(ms,motion.stream().filter(k->property.equals(":"+k.channel())).toList(),
            parameters.stream().filter(k->property.equals(k.id())).toList());
    }
    StudioMotion.Curve curve(){
        return motion.isEmpty()?parameters.getFirst().curve():motion.getFirst().curve();
    }
    StudioKeyframe curve(StudioMotion.Curve value){
        return new StudioKeyframe(ms,motion.stream().map(k->new StudioMotion.Key(k.channel(),ms,k.value(),value)).toList(),
            parameters.stream().map(k->new StudioBinding.Key(k.id(),ms,k.value(),value)).toList());
    }
    boolean present(Cue q){
        var frame=at(q,ms);
        return frame.motion.containsAll(motion) && frame.parameters.containsAll(parameters);
    }
    static Cue transfer(Cue q,List<StudioKeyframe> frames,int delta,boolean copy){
        if(!copy)for(var frame:frames){
            if(!frame.present(q))throw new IllegalArgumentException("Stale key");
            q=frame.remove(q);
        }
        for(var frame:frames)q=frame.paste(q,frame.ms+delta);
        return q;
    }
    boolean conflicts(Cue q,int target){
        var frame=at(q,target);
        return motion.stream().anyMatch(a->frame.motion.stream().anyMatch(b->a.channel()==b.channel())) ||
            parameters.stream().anyMatch(a->frame.parameters.stream().anyMatch(b->a.id().equals(b.id())));
    }
    static List<String> properties(Cue q){
        var result=new LinkedHashSet<String>();
        if(q.motion()!=null)for(var k:q.motion().keys())result.add(":"+k.channel());
        if(binding(q)!=null)for(var k:binding(q).keys())result.add(k.id());
        return List.copyOf(result);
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
        if(empty() || to!=null && (to<q.sourceOffset() || to>q.sourceOffset()+q.duration() || conflicts(q,to)))
            throw new IllegalArgumentException("Invalid or occupied keyframe");
        if(!motion.isEmpty()){
            var m=q.animation();
            var keys=new ArrayList<>(m.keys());
            if(remove)keys.removeAll(motion);
            if(to!=null)for(var k:motion)keys.add(new StudioMotion.Key(k.channel(),to,k.value(),k.curve()));
            keys.sort(Comparator.comparingInt(StudioMotion.Key::ms));
            q=q.animate(new StudioMotion(m.in(),m.out(),m.pause(),keys,m.blend()));
        }
        if(parameters.isEmpty())return q;
        var b=binding(q);
        if(b==null)b=new StudioBinding(null);
        var keys=new ArrayList<>(b.keys());
        if(remove)keys.removeAll(parameters);
        if(to!=null)for(var k:parameters)keys.add(new StudioBinding.Key(k.id(),to,k.value(),k.curve()));
        keys.sort(Comparator.comparingInt(StudioBinding.Key::ms));
        var effect=q.effect().bind(new StudioBinding(b.file(),b.values(),keys));
        return new Cue(q.id(),q.kind(),q.start(),q.duration(),q.text(),q.group(),q.locked(),q.disabled(),q.keys(),q.pad(),
            q.image(),q.sound(),q.mix(),effect,q.command(),q.source(),q.motion(),q.styles());
    }
}
