package dev.abros.rivet.core;
import static dev.abros.rivet.core.StudioPath.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class StudioPathTest {
    @Test void shortArcAndReturn() {
        var body=new Pose(0,65,0,45,0,0,75);
        var a=new Pose(1,70,0,179,10,5,80);
        var b=new Pose(5,70,0,-179,20,-5,90);
        var first=new Shot(UUID.randomUUID(),1000,a);
        var last=new Shot(UUID.randomUUID(),3000,b);
        var path=new StudioPath("minecraft:overworld",List.of(first,last),6000);
        assertEquals(body,path.sample(0,10000,body));
        assertEquals(180,path.sample(2000,10000,body).yaw());
        assertEquals(3,path.sample(2000,10000,body).x());
        assertEquals(b,path.sample(3500,10000,body));
        assertEquals(body.x(),path.sample(10000,10000,body).x());
        assertThrows(IllegalArgumentException.class,()->new StudioPath(path.dimension(),List.of(last,first),0));
        assertThrows(IllegalArgumentException.class,()->new Pose(Double.NaN,0,0,0,0,0,80));
    }
    @Test void separateFlightsReleaseControlAndRoundTrip(){
        var body=new Pose(0,65,0,45,0,0,75);
        var a=new Pose(390,120,8,90,0,0,70);
        var b=new Pose(460,120,8,135,0,0,70);
        var track=StudioPath.start("minecraft:overworld",1000,4000,a).insert(6000,9000,b,12000);
        var first=track.clips().getFirst();
        var last=track.clips().getLast();
        assertSame(body,track.sample(999,12000,body));
        assertEquals(a,track.sample(3999,12000,body));
        assertNull(track.at(4000,12000));
        assertSame(body,track.sample(5000,12000,body));
        assertEquals(b,track.sample(6000,12000,body));
        assertSame(body,track.sample(9000,12000,body));
        var key=new Shot(UUID.randomUUID(),2000,b);
        var edited=track.edit(key,key,500,12000);
        assertEquals(4500,edited.clips().getFirst().end());
        assertEquals(b,edited.sample(2000,12000,body));
        assertEquals(195,edited.sample(4250,12000,body).x());
        assertEquals(last,edited.clips().getLast());
        var moved=edited.move(edited.clips().getFirst(),500,12000);
        assertEquals(2500,moved.shots().get(1).ms());
        assertEquals(9000,moved.minimumLength());
        assertEquals(moved,Json.GSON.fromJson(Json.GSON.toJson(moved),StudioPath.class));
        assertThrows(IllegalArgumentException.class,()->track.move(first,2500,12000));
        assertThrows(IllegalArgumentException.class,()->track.move(last,4000,12000));
        assertThrows(IllegalArgumentException.class,()->track.insert(2000,3000,a,12000));
        var one=track.replace(first,List.of(),0,12000);
        assertEquals(List.of(last),one.clips());
        assertNull(one.replace(last,List.of(),0,12000));
    }

    @Test void oldPathHoldsLastKeyUntilSceneReturn(){
        var a=new Pose(400,100,0,0,0,0,70);
        var b=new Pose(0,100,0,0,0,0,70);
        var old=new StudioPath("minecraft:overworld",List.of(new Shot(UUID.randomUUID(),3000,a)),1000);
        var raw=Json.GSON.toJsonTree(old).getAsJsonObject();
        raw.remove("clips");
        var restored=Json.GSON.fromJson(raw,StudioPath.class);
        assertEquals(a,restored.sample(8000,10000,b));
        assertEquals(200,restored.sample(9500,10000,b).x());
        var moved=restored.move(restored.intervals(10000).getFirst(),-1000,10000);
        assertEquals(9000,moved.minimumLength());
        assertEquals(200,moved.sample(8500,10000,b).x());
        assertSame(b,moved.sample(9000,10000,b));
        var extended=restored.insert(0,2000,b,10000);
        assertEquals(200,extended.sample(9500,10000,b).x());
        assertNull(extended.at(2500,10000));
    }
    @Test void sparseLensKeyNeverBendsFlightEvenAfterSaveOrMove(){
        var body=new Pose(0,70,0,175,10,5,70);
        var a=new Shot(UUID.randomUUID(),0,body);
        var b=new Shot(UUID.randomUUID(),2000,new Pose(16,90,8,-175,0,0,80));
        var end=new Shot(UUID.randomUUID(),4000,new Pose(20,90,8,-140,0,0,90));
        var original=new StudioPath("minecraft:overworld",List.of(a,b,end),0,List.of(new Clip(0,4000,0)));
        var lens=new Shot(UUID.randomUUID(),900,new Pose(999,75,600,0,0,0,120),Travel.LINEAR,Map.of(Axis.FOV,Travel.LINEAR));
        var edit=original.edit(lens,lens,0,6000);
        var saved=Json.GSON.fromJson(Json.GSON.toJson(edit),StudioPath.class);
        assertEquals(edit,saved);
        assertEquals(120,saved.sample(900,6000,body).fov());
        assertEquals(100,saved.sample(1450,6000,body).fov());
        var moved=saved.edit(lens.at(500),lens,0,6000);
        for(int ms=0;ms<4000;ms+=25){
            var expected=original.sample(ms,6000,body);
            var actual=moved.sample(ms,6000,body);
            for(var axis:Axis.values())if(axis!=Axis.FOV)assertEquals(axis.value(expected),axis.value(actual),1e-6);
        }
        assertEquals(120,moved.sample(500,6000,body).fov());
        assertEquals(120,moved.move(moved.clips().getFirst(),500,6000).sample(1000,6000,body).fov());
    }
}
