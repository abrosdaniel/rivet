package dev.abros.rivet.core;

import java.util.*;

/** World-space keyframes, with angles in degrees and time relative to scene start. */
public record StudioPath(String dimension,List<Shot> shots,int returnMs) {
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
        if(shots.isEmpty() || shots.size()>32)throw new IllegalArgumentException();
        int last=-1;
        var ids=new HashSet<UUID>();
        for(var shot:shots) {
            if(shot.ms<=last || !ids.add(shot.id))throw new IllegalArgumentException("Invalid shot order");
            last=shot.ms;
        }
    }
    public static StudioPath start(String dimension,int start,int end,Pose pose){
        if(start>=end)throw new IllegalArgumentException("Empty camera interval");
        return new StudioPath(dimension,List.of(new Shot(UUID.randomUUID(),start,pose),
            new Shot(UUID.randomUUID(),end,pose)),0);
    }
    public StudioPath update(Shot shot){
        var next=new ArrayList<>(shots);
        next.removeIf(old->old.id().equals(shot.id()));
        next.add(shot);
        next.sort(Comparator.comparingInt(Shot::ms));
        return new StudioPath(dimension,next,returnMs);
    }
    public Pose sample(long position,int length,Pose body) {
        var before=shots.getFirst();
        if(position<before.ms)return body;
        for(int i=1;i<shots.size();i++) {
            var after=shots.get(i);
            if(position<after.ms)return before.pose.interpolate(after.pose,(float)(position-before.ms)/(after.ms-before.ms));
            before=after;
        }
        if(returnMs>0 && position>=length-returnMs)
            return before.pose.interpolate(body,(float)(position-length+returnMs)/returnMs);
        return before.pose;
    }
}
