package dev.abros.rivet.core.map;

import org.junit.jupiter.api.Test;
import static dev.abros.rivet.core.map.MapWorkBudget.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class MapFrameBudgetTest {
    @Test void anIndivisibleOverrunCannotStarveAnyOtherKind() {
        for (var first : MapWorkBudget.Kind.values()) {
            var frame = new MapWorkBudget.Frame(true);frame.begin(16_000_000);
            assertTrue(frame.admit(first));frame.charge(first, 9_000_000);
            assertFalse(frame.admit(first));
            for (var other : MapWorkBudget.Kind.values()) if (other != first) {
                assertTrue(frame.admit(other), "Each kind receives one progress unit despite fixed render order");
                frame.charge(other, 400_000);assertFalse(frame.admit(other));
            }
            assertEquals(9_800_000, frame.spent());
            frame.begin(16_000_000);
            for (var kind : MapWorkBudget.Kind.values()) {
                assertEquals(0, frame.spent(kind));assertEquals(0, frame.deferred(kind));assertTrue(frame.admit(kind));
            }
        }
    }

    @Test void unrelatedWallTimeDoesNotConsumeMapWorkAndTickCannotResetAFrame() {
        var frame = new MapWorkBudget.Frame(true);frame.begin(16_000_000);
        assertTrue(frame.admit(SAMPLE));frame.charge(SAMPLE, 1_000_000);
        assertTrue(frame.admit(UPLOAD));frame.charge(UPLOAD, 600_000);
        // No clock belongs to the ledger: renderer/GUI time between calls is not charged.
        assertTrue(frame.admit(SAMPLE));frame.charge(SAMPLE, 400_000);
        assertEquals(2_000_000, frame.spent());assertFalse(frame.admit(SAMPLE));assertFalse(frame.admit(UPLOAD));
        assertTrue(frame.admit(PORTRAIT));frame.charge(PORTRAIT, 300_000);assertFalse(frame.admit(PORTRAIT));
        assertEquals(2, frame.admitted(SAMPLE));assertEquals(1_400_000, frame.spent(SAMPLE));
    }

    @Test void repeatedFramesMakeProgressForAllQueuesWithoutDroppingDeferredWork() {
        var frame = new MapWorkBudget.Frame(true);int[] pending = {17, 8, 20};
        for (int round = 0; round < 20; round++) {
            frame.begin(1_000_000);
            for (var kind : MapWorkBudget.Kind.values()) {
                int index = kind.ordinal();
                while (pending[index] > 0 && frame.admit(kind)) { pending[index]--;frame.charge(kind, 3_000_000); }
            }
        }
        assertArrayEquals(new int[3], pending);
    }

    @Test void accountingOnlyComparisonKeepsAllStageAdmissionsAndRecordsTheSameCosts() {
        var frame = new MapWorkBudget.Frame(false);frame.begin(16_000_000);
        for (int i = 0; i < 8; i++) { assertTrue(frame.admit(UPLOAD));frame.charge(UPLOAD, 1_000_000); }
        assertEquals(8, frame.admitted(UPLOAD));assertEquals(8_000_000, frame.spent());assertEquals(0, frame.deferred(UPLOAD));
    }

    @Test void malformedAccountingCannotWrapIntoFreshCredit() {
        var frame = new MapWorkBudget.Frame(true);frame.begin(Long.MAX_VALUE);
        assertEquals(4_348_000, frame.limit());
        assertThrows(IllegalArgumentException.class, () -> frame.charge(SAMPLE, 1));
        assertTrue(frame.admit(SAMPLE));assertThrows(IllegalArgumentException.class, () -> frame.charge(SAMPLE, -1));
        frame.charge(SAMPLE, Long.MAX_VALUE);assertTrue(frame.admit(UPLOAD));frame.charge(UPLOAD, 1);
        assertEquals(Long.MAX_VALUE, frame.spent());assertFalse(frame.admit(SAMPLE));assertFalse(frame.admit(UPLOAD));
    }
}
