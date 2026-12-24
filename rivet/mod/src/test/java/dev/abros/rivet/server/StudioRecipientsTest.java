package dev.abros.rivet.server;

import dev.abros.rivet.core.StudioCommand;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioRecipientsTest {
    @Test void leaveAllTargetResolutionToServer(){
        for(String line:java.util.List.of("give @a minecraft:apple","execute as @a[tag=actor] run say test",
                "say Hello @a","fixture:check @p","weather rain","scoreboard players add Alex alex 1"))
            assertEquals(line,StudioCommand.parse("/"+line).line());
    }
}
