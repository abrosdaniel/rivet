package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import dev.abros.rivet.core.StudioProject.Cue;
import dev.abros.rivet.core.StudioMotion.Channel;
import java.util.*;
import net.minecraft.world.phys.Vec3;

/** Translates edits in world units into clip data. Timeline positions are never stored as source times. */
final class StudioSpatial {
    private StudioSpatial(){}
    private static final StudioPackage.Parameter DEPTH=new StudioPackage.Parameter("depth","Depth","number",.01,10,1);
    static StudioPoint origin(Cue q){
        return q==null?null:q.effect()!=null?q.effect().anchor():q.sound()!=null?q.mixer().origin():null;
    }
    static boolean active(Cue q,int head,String dimension){
        var p=origin(q);
        return p!=null && p.dimension().equals(dimension) && q.pad()==null && !Boolean.TRUE.equals(q.disabled())
            && head>=q.start() && head<q.start()+q.duration();
    }
    private record Position(double x,double y,double z){}
    private static Position position(Cue q,int head){
        var p=origin(q);
        var m=q.animation();
        long ms=q.sourceTime(head);
        return new Position(p.x()+m.value(Channel.X,ms),p.y()+m.value(Channel.Y,ms),p.z()+m.value(Channel.Z,ms));
    }
    static Vec3 center(Cue q,int head){
        var p=position(q,head);
        if(q.effect()==null || q.motion()==null)return new Vec3(p.x,p.y,p.z);
        var anchor=origin(q);
        var pose=q.poseAt(head);
        return new Vec3(anchor.x()+pose.x(),anchor.y()+pose.y(),anchor.z()+pose.z());
    }
    static Cue copy(Cue q,StudioEffect effect,StudioMix mix){
        return new Cue(q.id(),q.kind(),q.start(),q.duration(),q.text(),q.group(),q.locked(),q.disabled(),q.keys(),q.pad(),
            q.image(),q.sound(),mix,effect,q.command(),q.source(),q.motion(),q.styles());
    }
    static Cue place(Cue q,StudioPoint point){
        var fx=q.effect();
        if(fx!=null)return copy(q,new StudioEffect(fx.type(),fx.size(),point,fx.audience(),fx.transform(),fx.shape(),fx.binding()),q.mix());
        var m=q.mixer();
        return copy(q,null,new StudioMix(m.gain(),m.repeat(),m.speech(),m.caption(),point,m.playback()));
    }
    static Cue move(Cue q,int head,Vec3 target,boolean key){
        var delta=target.subtract(center(q,head));
        return translate(q,head,delta.x,delta.y,delta.z,key);
    }
    private static Cue translate(Cue q,int head,double dx,double dy,double dz,boolean key){
        if(!key){
            var p=origin(q);
            return place(q,new StudioPoint(p.dimension(),p.x()+dx,p.y()+dy,p.z()+dz));
        }
        int ms=(int)q.sourceTime(head);
        var m=StudioPlacement.adjustKey(q.animation(),Channel.X,ms,dx);
        m=StudioPlacement.adjustKey(m,Channel.Y,ms,dy);
        return q.animate(StudioPlacement.adjustKey(m,Channel.Z,ms,dz));
    }
    static Cue transform(Cue q,int head,StudioEffect fx,boolean key){
        if(!key)return copy(q,fx,q.mix());
        return q.animate(StudioPlacement.animate(q.animation(),(int)q.sourceTime(head),q.effect(),fx));
    }
    static Cue key(Cue q,int head){
        var m=q.animation();
        int at=(int)q.sourceTime(head);
        var keys=new ArrayList<>(m.keys());
        for(var channel:q.effect()==null?List.of(Channel.X,Channel.Y,Channel.Z):List.of(Channel.X,Channel.Y,Channel.Z,Channel.YAW,Channel.PITCH,Channel.ANGLE,Channel.WIDTH,Channel.HEIGHT,Channel.SCALE))
            if(keys.stream().noneMatch(k->k.channel()==channel && k.ms()==at))
                keys.add(new StudioMotion.Key(channel,at,m.value(channel,at),StudioMotion.Curve.of(StudioMotion.Ease.BOTH)));
        keys.sort(Comparator.comparingInt(StudioMotion.Key::ms));
        return q.animate(new StudioMotion(m.in(),m.out(),m.pause(),keys,m.blend()));
    }
    static NavigableSet<Integer> times(Cue q){
        var times=new TreeSet<Integer>();
        if(origin(q)!=null){
            if(q.motion()!=null)for(var k:q.motion().keys())times.add(q.start()+k.ms()-q.sourceOffset());
            if(q.effect()!=null && q.effect().binding()!=null)for(var k:q.effect().binding().keys())times.add(q.start()+k.ms()-q.sourceOffset());
            times.removeIf(ms->ms<q.start() || ms>=q.start()+q.duration());
        }
        return times;
    }
    static double depth(Cue q,int head){
        return q.effect().binding().value(DEPTH,(int)q.sourceTime(head));
    }
    static Cue depth(Cue q,int head,double value,boolean key){
        var fx=q.effect();var b=fx.binding();
        var values=new HashMap<>(b.values());var keys=new ArrayList<>(b.keys());
        int ms=(int)q.sourceTime(head);
        if(key){
            var old=keys.stream().filter(k->k.id().equals("depth") && k.ms()==ms).findFirst().orElse(null);
            var curve=old==null?StudioMotion.Curve.of(StudioMotion.Ease.BOTH):old.curve();
            return copy(q,fx.bind(StudioKeyframe.write(q,DEPTH,ms,DEPTH.clamp(value),curve,true,StudioKeyframe.times(q).isEmpty())),q.mix());
        }else if(keys.stream().anyMatch(k->k.id().equals("depth"))){
            double factor=value/depth(q,head);
            keys.replaceAll(k->k.id().equals("depth")?new StudioBinding.Key(k.id(),k.ms(),DEPTH.clamp(k.value()*factor),k.curve()):k);
        }else values.put("depth",DEPTH.clamp(value));
        return copy(q,fx.bind(new StudioBinding(b.file(),values,keys)),q.mix());
    }
    static StudioEffect shape(StudioEffect fx,double w,double h,double yaw,double pitch,double roll){
        return new StudioEffect(fx.type(),fx.size(),fx.anchor(),fx.audience(),
            new StudioEffect.Transform(w,h,yaw,pitch,roll),fx.shape(),fx.binding());
    }
    static double[] values(Cue q,int head){
        var p=position(q,head);
        if(q.effect()==null)return new double[]{p.x,p.y,p.z};
        var a=q.effect().placement();
        var b=q.animation();long ms=q.sourceTime(head);
        double scale=b.value(Channel.SCALE,ms)/100;
        double w=a.width()*b.value(Channel.WIDTH,ms)*scale/100;
        return new double[]{p.x,p.y,p.z,a.pitch()+b.value(Channel.PITCH,ms),a.yaw()+b.value(Channel.YAW,ms),
            a.roll()+b.value(Channel.ANGLE,ms),w,a.height()*b.value(Channel.HEIGHT,ms)*scale/100,q.effect().model()?w*depth(q,head):0};
    }
    static Cue set(Cue q,int head,double[] v,boolean key){
        var was=values(q,head);
        var moved=translate(q,head,v[0]-was[0],v[1]-was[1],v[2]-was[2],key);
        if(q.effect()==null)return moved;
        var fx=moved.effect();var t=fx.placement();
        double w=v[6]==was[6]?t.width():t.width()*v[6]/was[6];
        double h=v[7]==was[7]?t.height():t.height()*v[7]/was[7];
        var result=transform(moved,head,shape(fx,w,h,t.yaw()+(v[4]-was[4]),t.pitch()+(v[3]-was[3]),t.roll()+(v[5]-was[5])),key);
        if(fx.model() && (v[8]!=was[8] || v[6]!=was[6])){
            if(v[6]<=0 || v[8]<=0 || v[8]/v[6]<.01 || v[8]/v[6]>10)throw new IllegalArgumentException();
            result=depth(result,head,v[8]/v[6],key);
        }
        return result;
    }
}
