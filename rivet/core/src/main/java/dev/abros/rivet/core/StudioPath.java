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
    public record Shot(UUID id,int ms,Pose pose) {
        public Shot { Objects.requireNonNull(id);Objects.requireNonNull(pose);if(ms<0)throw new IllegalArgumentException(); }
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
        return replace(c,moving.stream().map(k->new Shot(k.id,Math.addExact(k.ms,delta),k.pose)).toList(),c.back,length);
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
    public Pose sample(long position,int length,Pose body) {
        var c=at(position,length);
        if(c==null)return body;
        int next=upper(position);
        var before=shots.get(next-1);
        if(next<shots.size() && shots.get(next).ms<=c.end-c.back){
            var after=shots.get(next);
            return before.pose.interpolate(after.pose,(float)(position-before.ms)/(after.ms-before.ms));
        }
        if(c.back>0 && position>=c.end-c.back)
            return before.pose.interpolate(body,(float)(position-c.end+c.back)/c.back);
        return before.pose;
    }
}
