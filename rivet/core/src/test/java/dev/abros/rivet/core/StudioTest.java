package dev.abros.rivet.core;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.abros.rivet.core.StudioProject.*;

class StudioTest {
    static StudioProject project() {
        var title = new Cue(UUID.randomUUID(),Kind.TITLE,0,6000,"Проверка");
        var fade = new Cue(UUID.randomUUID(),Kind.FADE,0,4000,"");
        return new StudioProject(UUID.randomUUID(),1,0,UUID.randomUUID(),"Проверка",List.of(
            new Scene(UUID.randomUUID(),"A",6000,true,List.of(title)),
            new Scene(UUID.randomUUID(),"B",4000,false,List.of(fade))));
    }
    @Test void playback() {
        var run=new StudioRun(project().version(1),0,0,0);
        var first=run.snapshot(1000);
        run.control(first.run(),0,"pause",1000);
        assertEquals(1000,run.snapshot(5000).position());
        run.control(first.run(),0,"resume",5000);
        var wait=run.snapshot(20000);
        assertEquals(StudioRun.Phase.WAITING,wait.phase());
        assertEquals("",wait.scene().frame(wait.position()).title());
        run.control(first.run(),0,"next",20000);
        run.control(first.run(),0,"next",20001);
        var second=run.snapshot(22000);
        assertEquals(1,second.pass());
        assertEquals(1f,second.scene().frame(second.position()).fade());
        assertEquals(StudioRun.Phase.FINISHED,run.snapshot(24000).phase());
    }
    @Test void validate() throws Exception {
        var p=project();
        assertThrows(IllegalArgumentException.class,()->new Scene(p.id(),"x",100,false,p.scenes().getFirst().cues()));
        var json=p.json();
        json.addProperty("future",true);
        assertThrows(IllegalArgumentException.class,()->StudioProject.decode(json));
        assertFalse(ServerSettings.parse(ServerSettings.template()).modules().enabled("studio"));
    }
    @Test void operatorTakesAtFrozenTime() {
        var run=new StudioRun(project().version(1),0,0,0);
        run.hold(1500);
        assertEquals(StudioRun.Phase.HOLD,run.snapshot(10000).phase());
        run.take(20000);
        var paused=run.snapshot(22000);
        assertEquals(StudioRun.Phase.PAUSED,paused.phase());
        assertEquals(1500,paused.position());
        run.control(paused.run(),0,"resume",23000);
        assertEquals(2500,run.snapshot(24000).position());
        run.hold(30000);
        run.take(32000);
        assertEquals(StudioRun.Phase.WAITING,run.snapshot(33000).phase());
    }
}
