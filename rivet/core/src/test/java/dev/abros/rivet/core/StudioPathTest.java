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
}
