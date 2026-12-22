package dev.abros.rivet.core;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.abros.rivet.core.StudioProject.*;

class StudioActorTest {
    @Test void onlyOneActor(){
        var a=UUID.randomUUID();
        var b=UUID.randomUUID();
        var role=Set.of(StudioCast.Role.MONSTER);
        assertTrue(new StudioCast(a,Map.of()).soloActor().isEmpty());
        assertTrue(new StudioCast(a,Map.of(a,role,b,role)).soloActor().isEmpty());
        assertEquals(b,new StudioCast(a,Map.of(b,role)).soloActor().orElseThrow());
    }

    @Test void reserveOnceEvenWhenOutcomeIsUnknown(){
        var target=new StudioPoint("minecraft:overworld",2.5,64,.5);
        var scene=new Scene(UUID.randomUUID(),"A",2000,true,List.of(),null,null,target);
        var actor=UUID.randomUUID();
        var p=new StudioProject(UUID.randomUUID(),1,1,actor,"Stage",List.of(scene));
        var run=new StudioRun(StudioProject.decode(p.json()),0,0,0);
        var id=run.snapshot(10).run();
        assertNull(run.reserveMove(UUID.randomUUID(),0,actor,10));
        assertNull(run.reserveMove(id,1,actor,10));
        var move=run.reserveMove(id,0,actor,10);
        assertEquals(target,move.target());
        assertEquals(StudioRun.MoveStatus.UNKNOWN,run.moveStatus());
        assertNull(run.reserveMove(id,0,actor,20));
        run.finishMove(move,true);
        assertEquals(StudioRun.MoveStatus.MOVED,run.moveStatus());
        assertNull(run.reserveMove(id,0,actor,30));
        run.control(id,0,"stop",40);
        assertNull(run.reserveMove(id,0,actor,50));
    }
}
