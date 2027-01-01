package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioPath;
import java.util.*;
import net.minecraft.client.Minecraft;

/** Staged camera form. Replacing a shot requires selecting its time and confirming. */
final class StudioShots {
    final String dimension;
    final TreeMap<Integer,StudioPath.Shot> points=new TreeMap<>();
    final String[] values=new String[9];
    Integer confirm;

    StudioShots(StudioPath path,int ms) {
        dimension=path==null ? Minecraft.getInstance().level.dimension().location().toString() : path.dimension();
        if(path!=null)for(var point:path.shots())points.put(point.ms(),point);
        values[0]=Integer.toString(ms);
        values[8]=Integer.toString(path==null?0:path.returnMs());
        pose(points.containsKey(ms)?points.get(ms).pose():StudioCamera.body());
    }
    void pose(StudioPath.Pose pose) {
        values[1]=Double.toString(pose.x());
        values[2]=Double.toString(pose.y());
        values[3]=Double.toString(pose.z());
        values[4]=Float.toString(pose.yaw());
        values[5]=Float.toString(pose.pitch());
        values[6]=Float.toString(pose.roll());
        values[7]=Float.toString(pose.fov());
        confirm=null;
    }
    void next() {
        var entry=points.higherEntry(Integer.parseInt(values[0]));
        if(entry==null)entry=points.firstEntry();
        if(entry!=null) {
            values[0]=Integer.toString(entry.getKey());
            pose(entry.getValue().pose());
        }
    }
    StudioPath edit(boolean remove,int length) {
        int time=Integer.parseInt(values[0]);
        var old=points.get(time);
        if(old!=null && !Objects.equals(confirm,time)) {
            confirm=time;
            return null;
        }
        var copy=new TreeMap<>(points);
        if(remove) {
            if(copy.remove(time)==null)throw new IllegalArgumentException();
        } else {
            var pose=new StudioPath.Pose(Double.parseDouble(values[1]),Double.parseDouble(values[2]),Double.parseDouble(values[3]),
                Float.parseFloat(values[4]),Float.parseFloat(values[5]),Float.parseFloat(values[6]),Float.parseFloat(values[7]));
            copy.put(time,new StudioPath.Shot(old==null?UUID.randomUUID():old.id(),time,pose,old==null?StudioPath.Travel.THROUGH:old.travel()));
        }
        var path=copy.isEmpty()?null:new StudioPath(dimension,List.copyOf(copy.values()),Integer.parseInt(values[8]));
        if(path!=null && path.shots().getLast().ms()>length-path.returnMs())throw new IllegalArgumentException();
        points.clear();points.putAll(copy);confirm=null;
        return path;
    }
}
