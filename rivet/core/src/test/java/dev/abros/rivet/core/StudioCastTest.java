package dev.abros.rivet.core;
import java.util.*;
import org.junit.jupiter.api.Test;
import static dev.abros.rivet.core.StudioCast.Role.*;
import static org.junit.jupiter.api.Assertions.*;

class StudioCastTest {
    @Test void rolesAreBoundToOneRun() {
        var author=UUID.randomUUID();
        var viewer=UUID.randomUUID();
        var current=new HashMap<UUID,Set<StudioCast.Role>>();
        current.put(author,EnumSet.of(MONSTER,PARTICIPANT));
        current.put(viewer,EnumSet.of(HOST,PARTICIPANT));
        var cast=new StudioCast(author,current);
        current.get(author).clear();
        assertTrue(cast.group());
        assertTrue(cast.controlsBody(author));
        assertFalse(cast.controlsBody(viewer));
        assertFalse(new StudioCast(author,Map.of()).group());
        assertThrows(IllegalArgumentException.class,()->new StudioCast(author,current));
    }
}
