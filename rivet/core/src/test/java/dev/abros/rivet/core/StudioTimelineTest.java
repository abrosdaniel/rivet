package dev.abros.rivet.core;
import java.util.*;
import org.junit.jupiter.api.Test;
import static dev.abros.rivet.core.StudioProject.*;
import static dev.abros.rivet.core.StudioTimeline.*;
import static org.junit.jupiter.api.Assertions.*;

class StudioTimelineTest {
    @Test void moveTogetherAndClampOnce() {
        var group=UUID.randomUUID();
        var cues=new ArrayList<Cue>();
        for(String name:List.of("Туман","Удар","Раскрытие"))
            cues.add(new Cue(UUID.randomUUID(),Kind.TITLE,500+cues.size()*750,500,name,group,null,null));
        var scene=new Scene(UUID.randomUUID(),"A",4000,true,cues);
        var moved=drag(scene,1,Grip.BODY,1490,20);
        assertEquals(List.of(2000,2750,3500),moved.cues().stream().map(Cue::start).toList());
        assertEquals(1990,drag(scene,1,Grip.BODY,1490,0).cues().getFirst().start());
        assertEquals(100,drag(scene,1,Grip.END,-1000,0).cues().get(1).duration());
        assertEquals(0,drag(scene,2,Grip.BODY,-3000,0).cues().getFirst().start());
        cues.set(0,new Cue(UUID.randomUUID(),Kind.TITLE,500,500,"Туман",group,true,true));
        var locked=new Scene(scene.id(),"A",4000,true,cues);
        assertEquals(locked,drag(locked,1,Grip.BODY,500,0));
        assertEquals("",locked.frame(750).title());
    }
    @Test void interpolateAndSnapToMarker() {
        for(var curve:Curve.values()) {
            var keys=List.of(new Key(0,0,0,curve),new Key(1000,100,0xffffff,Curve.LINEAR));
            var cue=new Cue(UUID.randomUUID(),Kind.TITLE,0,1000,"Титр",null,null,null,keys);
            var scene=new Scene(UUID.randomUUID(),"A",4000,true,List.of(cue),List.of(2500));
            assertEquals(switch(curve){case LINEAR->25;case SMOOTH->16;case STEP->0;},cue.sample(250).opacity());
            assertEquals(curve==Curve.STEP?0:0x808080,cue.sample(500).color());
            assertEquals(1500,drag(scene,0,Grip.BODY,1497,5).cues().getFirst().start());
            assertEquals(1000,drag(scene,0,Grip.END,-400,0).cues().getFirst().duration());
            var project=new StudioProject(UUID.randomUUID(),1,1,UUID.randomUUID(),"P",List.of(scene));
            assertEquals(project,StudioProject.decode(project.json()));
        }
    }
    @Test void boundedRange() {
        var range=new StudioRange(400,900,true);
        assertEquals(400,range.position(1000));
        assertEquals(550,range.position(1150));
        assertFalse(range.finished(1200));
        assertTrue(new StudioRange(0,200,false).finished(200));
        assertThrows(IllegalArgumentException.class,()->new StudioRange(1,1,true));
    }
}
