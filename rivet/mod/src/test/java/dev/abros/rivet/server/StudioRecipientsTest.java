package dev.abros.rivet.server;

import dev.abros.rivet.core.StudioCommand;
import dev.abros.rivet.core.StudioCast;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioRecipientsTest {
    @Test void hostOnlyShowIsDirectedButPrivateWalkIsNot(){
        var host=UUID.randomUUID();
        var other=UUID.randomUUID();
        var participants=Map.of(host,Set.of(StudioCast.Role.PARTICIPANT));
        var walk=new StudioCast(host,Map.of(),Map.of(host,Set.of(StudioCast.Option.FREE)));
        var show=new StudioCast(host,participants,Map.of(),null,true);
        assertFalse(walk.group());
        assertTrue(walk.controlsBody(host));
        assertTrue(show.group());
        assertFalse(show.controlsBody(host));
        for(var cast:List.of(walk,show)){
            assertTrue(cast.accepts(host));
            assertFalse(cast.accepts(other));
        }
        assertTrue(new StudioCast(host,Map.of(other,Set.of(StudioCast.Role.PARTICIPANT))).group());
    }
    @Test void leaveAllTargetResolutionToServer(){
        for(String line:java.util.List.of("give @a minecraft:apple","execute as @a[tag=actor] run say test",
                "say Hello @a","fixture:check @p","weather rain","scoreboard players add Alex alex 1"))
            assertEquals(line,StudioCommand.parse("/"+line).line());
    }
}
