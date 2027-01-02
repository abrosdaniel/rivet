package dev.abros.rivet.core;

import java.util.*;

/** World-space keyframes, with angles in degrees and time relative to scene start. */
public record StudioPath(String dimension,List<Shot> shots,int returnMs,List<Clip> clips) {
    // Missing clips in existing documents means one continuous camera until scene end.
    public StudioPath(String dimension,List<Shot> shots,int returnMs){this(dimension,shots,returnMs,null);}
    public record Clip(int start,int end,int back) {
        public Clip {
            if(start<0 || end<=start || back<0 || back>60000 || back>end-start)throw new IllegalArgumentException("Camera interval");
        }
        public boolean contains(long ms){return ms>=start && ms<end;}
    }
    public record Pose(double x,double y,double z,float yaw,float pitch,float roll,float fov) {
        public Pose {
            if(!(Math.abs(x)<=30_000_000 && Math.abs(z)<=30_000_000 && Math.abs(y)<=32768
                && Float.isFinite(yaw) && Math.abs(pitch)<=90 && Math.abs(roll)<=180 && fov>=10 && fov<=140))
                throw new IllegalArgumentException("Invalid camera pose");
        }
        private static float turn(float a,float b,float t) {
            double delta=Math.IEEEremainder((double)b-a,360);
            return (float)(a+delta*t);
        }
        public Pose interpolate(Pose to,float t) {
            t=Math.clamp(t,0f,1f);
            t=t*t*(3-2*t);
            return new Pose(x+(to.x-x)*t,y+(to.y-y)*t,z+(to.z-z)*t,
                turn(yaw,to.yaw,t),pitch+(to.pitch-pitch)*t,(float)Math.IEEEremainder(turn(roll,to.roll,t),360),
                fov+(to.fov-fov)*t);
        }
    }
    public enum Travel { THROUGH, LINEAR, IN, OUT, SMOOTH }
    public enum Axis {
        X(Pose::x),Y(Pose::y),Z(Pose::z),YAW(Pose::yaw),PITCH(Pose::pitch),ROLL(Pose::roll),FOV(Pose::fov);
        private final java.util.function.ToDoubleFunction<Pose> getter;
        Axis(java.util.function.ToDoubleFunction<Pose> getter){this.getter=getter;}
        public double value(Pose pose){return getter.applyAsDouble(pose);}
    }
    // Null channels is the original full-pose key. A sparse marker only affects
    // the listed properties. The first and last shot bound every channel.
    public record Shot(UUID id,int ms,Pose pose,Travel travel,Map<Axis,Travel> channels) {
        public Shot(UUID id,int ms,Pose pose,Travel travel){this(id,ms,pose,travel,null);}
        public boolean has(Axis axis){return channels==null || channels.containsKey(axis);}
        public Travel mode(Axis axis){return channels==null?mode():channels.getOrDefault(axis,mode());}
        public Shot at(int time){return new Shot(id,time,pose,travel,channels);}
        public Shot capture(Pose before,Pose after){
            if(channels==null)return new Shot(id,ms,after,travel);
            var active=new EnumMap<Axis,Travel>(Axis.class);active.putAll(channels);
            for(var axis:Axis.values())if(axis.value(before)!=axis.value(after))active.putIfAbsent(axis,mode());
            return new Shot(id,ms,after,travel,active);
        }
        public Shot(UUID id,int ms,Pose pose){this(id,ms,pose,Travel.THROUGH);}
        public Travel mode(){return travel==null?Travel.SMOOTH:travel;}
        public Shot {
            if(channels!=null){
                channels=Map.copyOf(channels);
                if(channels.isEmpty())throw new IllegalArgumentException("Empty camera key");
            }
            Objects.requireNonNull(id);Objects.requireNonNull(pose);if(ms<0)throw new IllegalArgumentException(); }
    }
    public StudioPath {
        if(dimension.length()>128 || !dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || returnMs<0 || returnMs>60000)
            throw new IllegalArgumentException("Invalid camera path");
        shots=List.copyOf(shots);
        if(shots.isEmpty())throw new IllegalArgumentException();
        int last=-1;
        var ids=new HashSet<UUID>();
        for(var shot:shots) {
            if(shot.ms<=last || !ids.add(shot.id))throw new IllegalArgumentException("Invalid shot order");
            last=shot.ms;
        }
        if(clips!=null){
            clips=List.copyOf(clips);
            if(clips.isEmpty() || returnMs!=0)throw new IllegalArgumentException("Ambiguous camera track");
            int at=0, end=-1;
            for(var c:clips){
                if(c.start<end || at>=shots.size() || shots.get(at).ms!=c.start)throw new IllegalArgumentException("Camera overlap");
                while(at<shots.size() && shots.get(at).ms<=c.end-c.back)at++;
                if(shots.get(at-1).ms!=c.end-c.back)throw new IllegalArgumentException("Missing camera endpoint");
                end=c.end;
            }
            if(at!=shots.size())throw new IllegalArgumentException("Orphan camera key");
        }
    }
    public int minimumLength(){return clips==null?Math.addExact(shots.getLast().ms,returnMs):clips.getLast().end;}
    public List<Clip> intervals(int length){
        return clips!=null?clips:List.of(new Clip(shots.getFirst().ms,Math.max(length,shots.getFirst().ms+1),returnMs));
    }
    public Clip at(long ms,int length){
        var ranges=intervals(length);
        int lo=0,hi=ranges.size();
        while(lo<hi){
            int mid=(lo+hi)>>>1;
            var c=ranges.get(mid);
            if(c.contains(ms))return c;
            if(ms<c.start)hi=mid;else lo=mid+1;
        }
        return null;
    }
    public Clip owner(Shot key,int length){
        for(var c:intervals(length))if(key.ms>=c.start && key.ms<=c.end-c.back)return c;
        throw new IllegalArgumentException("Key outside camera clip");
    }
    public List<Shot> keys(Clip c){
        return shots.subList(upper(c.start-1L),upper(c.end-c.back));
    }
    public List<Shot> visible(Clip c,long start,long end){
        long left=Math.max(c.start,start),right=Math.min(c.end-c.back,end);
        return left>right?List.of():shots.subList(upper(left-1),upper(right));
    }
    private int upper(long time){
        int lo=0,hi=shots.size();
        while(lo<hi){
            int mid=(lo+hi)>>>1;
            if(shots.get(mid).ms<=time)lo=mid+1;else hi=mid;
        }
        return lo;
    }
    public StudioPath replace(Clip old,List<Shot> keys,int back,int length){
        var next=new ArrayList<>(shots);
        var spans=new ArrayList<>(intervals(length));
        if(!spans.remove(old))throw new IllegalArgumentException("Stale camera clip");
        next.removeAll(keys(old));
        if(!keys.isEmpty()){
            int end=Math.addExact(keys.getLast().ms,back);
            if(end>length)throw new IllegalArgumentException("Camera exceeds timeline");
            spans.add(new Clip(keys.getFirst().ms,end,back));
            next.addAll(keys);
        }
        if(next.isEmpty())return null;
        spans.sort(Comparator.comparingInt(Clip::start));
        next.sort(Comparator.comparingInt(Shot::ms));
        return new StudioPath(dimension,next,0,spans);
    }
    public StudioPath move(Clip c,int delta,int length){
        var moving=new ArrayList<>(keys(c));
        if(clips==null && moving.getLast().ms<c.end-c.back)
            moving.add(new Shot(UUID.randomUUID(),c.end-c.back,moving.getLast().pose));
        return replace(c,moving.stream().map(k->k.at(Math.addExact(k.ms,delta))).toList(),c.back,length);
    }
    public StudioPath insert(int start,int end,Pose pose,int length){
        var spans=new ArrayList<>(intervals(length));
        var next=new ArrayList<>(shots);
        if(clips==null && shots.getLast().ms<length-returnMs)
            next.add(new Shot(UUID.randomUUID(),length-returnMs,shots.getLast().pose));
        if(end>length)throw new IllegalArgumentException();
        spans.add(new Clip(start,end,0));
        next.addAll(start(dimension,start,end,pose).shots);
        spans.sort(Comparator.comparingInt(Clip::start));
        next.sort(Comparator.comparingInt(Shot::ms));
        return new StudioPath(dimension,next,0,spans);
    }
    /** Editable keys in the horizontal plane relative to the author's look direction. */
    public static List<Shot> preset(String name,int start,int end,Pose body){
        int steps=switch(name){case "orbit"->16;case "push"->1;case "shake"->24;default->throw new IllegalArgumentException();};
        if(start<0 || end-start<steps)throw new IllegalArgumentException();
        var result=new ArrayList<Shot>();
        double yaw=Math.toRadians(body.yaw),pitch=Math.toRadians(body.pitch);
        for(int i=0;i<=steps;i++){
            double t=i/(double)steps;
            double x=body.x,y=body.y,z=body.z;
            float a=body.yaw,b=body.pitch,r=body.roll,f=body.fov;
            if(name.equals("orbit")){
                double angle=yaw+t*2*Math.PI,radius=6*Math.cos(pitch);
                x+=radius*(Math.sin(angle)-Math.sin(yaw));
                z+=radius*(Math.cos(yaw)-Math.cos(angle));
                a+=360*t;
            }else if(name.equals("push")){
                x-=Math.sin(yaw)*Math.cos(pitch)*4*t;
                y-=Math.sin(pitch)*4*t;
                z+=Math.cos(yaw)*Math.cos(pitch)*4*t;
                f=(float)Math.max(10,f*(1-.3*t));
            }else if(i>0 && i<steps){
                double falloff=1-t;
                a+=Math.sin(i*2.7)*falloff*2;
                b=(float)Math.clamp(b+Math.sin(i*4.4)*falloff*1.6,-90,90);
                r=(float)Math.clamp(r+Math.sin(i*1.9)*falloff*2,-180,180);
            }
            result.add(new Shot(UUID.randomUUID(),start+(int)((long)(end-start)*i/steps),new Pose(x,y,z,a,b,r,f),name.equals("push")?Travel.SMOOTH:Travel.THROUGH));
        }
        return List.copyOf(result);
    }
    /** Assign time proportional to distance. Stationary keys may encode holds or pans; never erase them. */
    public StudioPath pace(Clip clip,int length){
        var old=keys(clip);
        if(old.size()<3)throw new IllegalArgumentException("Need intermediate keys");
        double[] distance=new double[old.size()];
        for(int i=1;i<old.size();i++){
            var a=sample(old.get(i-1).ms,length,old.get(i-1).pose);
            var b=sample(old.get(i).ms,length,old.get(i).pose);
            double step=Math.hypot(Math.hypot(a.x-b.x,a.z-b.z),a.y-b.y);
            if(step<.000001)throw new IllegalArgumentException("Stationary camera");
            distance[i]=distance[i-1]+step;
        }
        var result=new ArrayList<Shot>();
        int last=old.size()-1,span=old.getLast().ms-clip.start;
        for(int i=0;i<old.size();i++){
            var shot=old.get(i);
            int ms=i==0?clip.start:Math.clamp(clip.start+Math.round(span*distance[i]/distance[last]),
                result.getLast().ms+1,old.getLast().ms-(last-i));
            var modes=shot.channels==null?null:new EnumMap<Axis,Travel>(shot.channels);
            if(modes!=null)for(var axis:List.of(Axis.X,Axis.Y,Axis.Z))modes.replace(axis,Travel.THROUGH);
            result.add(new Shot(shot.id,ms,shot.pose,Travel.THROUGH,modes));
        }
        return replace(clip,result,clip.end-old.getLast().ms,length);
    }
    public static StudioPath start(String dimension,int start,int end,Pose pose){
        if(start>=end)throw new IllegalArgumentException("Empty camera interval");
        return new StudioPath(dimension,List.of(new Shot(UUID.randomUUID(),start,pose),
            new Shot(UUID.randomUUID(),end,pose)),0,List.of(new Clip(start,end,0)));
    }
    public StudioPath update(Shot shot){
        if(clips!=null){
            var original=shots.stream().filter(k->k.id.equals(shot.id)).findFirst().orElse(shot);
            return edit(shot,original,owner(original,minimumLength()).back,Integer.MAX_VALUE);
        }
        var next=new ArrayList<>(shots);
        next.removeIf(old->old.id().equals(shot.id()));
        next.add(shot);
        next.sort(Comparator.comparingInt(Shot::ms));
        return new StudioPath(dimension,next,returnMs);
    }
    public StudioPath edit(Shot key,Shot original,int back,int length){
        if(clips==null && (shots.size()==1 || !original.equals(shots.getLast()) && back==returnMs)){
            var updated=update(key);
            if(updated.shots.getLast().ms>length-back)throw new IllegalArgumentException();
            return new StudioPath(dimension,updated.shots,back);
        }
        var c=owner(original,length);
        var list=new ArrayList<>(keys(c));
        int index=list.indexOf(original);
        if(index<0){
            if(key.ms<=c.start || key.ms>=c.end-c.back)throw new IllegalArgumentException();
            list.add(key);
            list.sort(Comparator.comparingInt(Shot::ms));
        }else list.set(index,key);
        for(int i=1;i<list.size();i++)if(list.get(i-1).ms>=list.get(i).ms)throw new IllegalArgumentException();
        return replace(c,list,back,length);
    }
    // Monotone cubic Hermite interpolation in real time. No overshoot on a stop or reversal.
    private static double tangent(double a,double b){
        return a*b<=0?0:2*a*b/(a+b);
    }
    private static double span(Shot prev,Shot a,Shot b,Shot next,double t,Axis property){
        var axis=property.getter;
        boolean angle=property==Axis.YAW || property==Axis.ROLL;
        double x=axis.applyAsDouble(a.pose),delta=axis.applyAsDouble(b.pose)-x;
        if(angle)delta=Math.IEEEremainder(delta,360);
        if(a.mode(property)!=Travel.THROUGH)return x+delta*t;
        double dt=b.ms-a.ms,v=delta/dt,left=v,right=v;
        if(prev!=null){
            double d=x-axis.applyAsDouble(prev.pose);
            left=tangent((angle?Math.IEEEremainder(d,360):d)/(a.ms-prev.ms),v);
        }
        if(next!=null){
            double d=axis.applyAsDouble(next.pose)-axis.applyAsDouble(b.pose);
            right=tangent(v,(angle?Math.IEEEremainder(d,360):d)/(next.ms-b.ms));
        }
        // With only one neighbouring slope, mirror it at the endpoint. This keeps
        // a turn back to the starting pose centred in time, including across ±180°.
        if(prev==null)left=right;
        if(next==null)right=left;
        return x+delta*t*t*(3-2*t)+dt*t*(1-t)*((1-t)*left-t*right);
    }
    private int neighbor(Clip c,int index,int step,Axis axis){
        for(int i=index;i>=0 && i<shots.size();i+=step){
            var shot=shots.get(i);
            if(shot.ms<c.start || shot.ms>c.end-c.back)break;
            if(shot.ms==c.start || shot.ms==c.end-c.back || shot.has(axis))return i;
        }
        return -1;
    }
    private double sampleAxis(Clip c,int next,long ms,Axis axis){
        int l=neighbor(c,next-1,-1,axis),r=neighbor(c,next,1,axis);
        if(l<0)return axis.value(shots.get(r<0?next-1:r).pose);
        var a=shots.get(l);
        if(r<0 || a.ms==ms)return axis.value(a.pose);
        var b=shots.get(r);
        int p=neighbor(c,l-1,-1,axis),q=neighbor(c,r+1,1,axis);
        double time=(double)(ms-a.ms)/(b.ms-a.ms);
        double t=switch(a.mode(axis)){
            case IN -> time*time;
            case OUT -> time*(2-time);
            case SMOOTH -> time*time*(3-2*time);
            default -> time;
        };
        return span(p<0?null:shots.get(p),a,b,q<0?null:shots.get(q),t,axis);
    }
    private Pose segment(Clip c,int i,long ms){
        return new Pose(sampleAxis(c,i,ms,Axis.X),sampleAxis(c,i,ms,Axis.Y),sampleAxis(c,i,ms,Axis.Z),
            (float)sampleAxis(c,i,ms,Axis.YAW),(float)sampleAxis(c,i,ms,Axis.PITCH),
            (float)Math.IEEEremainder(sampleAxis(c,i,ms,Axis.ROLL),360),(float)sampleAxis(c,i,ms,Axis.FOV));
    }
    public Pose sample(long position,int length,Pose body) {
        var c=at(position,length);
        if(c==null)return body;
        int next=upper(position);
        var before=shots.get(next-1);
        if(next<shots.size() && shots.get(next).ms<=c.end-c.back){
            return segment(c,next,position);
        }
        if(c.back>0 && position>=c.end-c.back)
            return before.pose.interpolate(body,(float)(position-c.end+c.back)/c.back);
        return before.pose;
    }
}
