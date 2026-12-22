package dev.abros.rivet.core;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class MenuAccessTest {
    @Test void disabledCommandsAndStaffNavigationUseTheSamePolicy() {
        for (String action : List.of("announce","maintenance","restart","reports")) {
            String right="rivet."+action;
            String owner=action.equals("reports")?"reports":"server";
            assertFalse(MenuAccess.enabled(right, id -> !owner.equals(id)));
            assertFalse(MenuAccess.staffRight(right, id -> !owner.equals(id)));
            assertTrue(MenuAccess.enabled(right, owner::equals));
        }
        assertTrue(MenuAccess.enabled("rivet.diagnostics", id -> false));
        assertFalse(MenuAccess.staffRight("rivet.studio.preview", id -> true));
        assertFalse(MenuAccess.enabled("rivet.studio.preview", id -> false));
    }
}
