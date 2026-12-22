package dev.abros.rivet.core;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static dev.abros.rivet.core.StudioProject.*;
import static org.junit.jupiter.api.Assertions.*;

class StudioPadTest {
    @Test void padRunsDuringWaitButDoesNotRestartOnRetryOrAdvanceDuringPause(){
        var title=new Cue(UUID.randomUUID(),Kind.TITLE,0,1000,"Signal",null,null,null,null,3);
        var scene=new Scene(UUID.randomUUID(),"Speech",2000,true,List.of(title));
        var project=new StudioProject(UUID.randomUUID(),1,1,UUID.randomUUID(),"Live",List.of(scene));
        var run=new StudioRun(project,0,0,0);
        var token=run.snapshot(0).run();
        assertEquals("",scene.frame(500).title());
        run.trigger(token,0,0,1,500);
        run.trigger(token,1,0,3,600);
        assertEquals(0,run.snapshot(700).trigger());
        run.trigger(token,0,0,3,800);
        run.control(token,0,"pause",900);
        run.trigger(token,0,0,3,1200);
        assertEquals(100,run.snapshot(2000).padTime());
        run.control(token,0,"resume",2000);
        run.trigger(token,0,1,3,4000);
        run.trigger(token,0,1,3,4250);
        var shot=run.snapshot(4500);
        assertEquals(StudioRun.Phase.WAITING,shot.phase());
        assertEquals(500,shot.padTime());
        assertEquals(2,shot.trigger());
        assertEquals("Signal",scene.frame(shot.position(),shot.pad(),shot.padTime()).title());
        run.hold(4550);
        run.trigger(token,0,2,3,4600);
        assertEquals(2,run.snapshot(5000).trigger());
    }
}
