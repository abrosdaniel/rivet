package dev.abros.rivet.client;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class UiNativeResourcesTest {
    @Test void partialConstructionReleasesEveryAcquiredResourceInReverseOrder() {
        for (int failedAt = 0; failedAt < 7; failedAt++) {
            var resources = new UiNativeResources();
            var released = new ArrayList<Integer>();
            for (int index = 0; index < failedAt; index++) {
                int id = index;
                resources.own(() -> released.add(id));
            }
            assertThrows(NullPointerException.class, () -> resources.own(null));
            resources.close();
            resources.close();
            var expected = new ArrayList<Integer>();
            for (int index = failedAt - 1; index >= 0; index--) expected.add(index);
            assertEquals(expected, released);
        }
    }

    @Test void oneBrokenDestructorDoesNotLeakOtherResourcesOrDoubleRelease() {
        var resources = new UiNativeResources();
        var released = new ArrayList<Integer>();
        var first = new UnsatisfiedLinkError("dispose surface");
        var second = new IllegalStateException("dispose context");
        resources.own(() -> { released.add(0); throw second; });
        resources.own(() -> released.add(1));
        resources.own(() -> { released.add(2); throw first; });
        assertSame(first, assertThrows(UnsatisfiedLinkError.class, resources::close));
        assertArrayEquals(new Throwable[]{second}, first.getSuppressed());
        assertEquals(List.of(2, 1, 0), released);
        resources.close();
        assertEquals(3, released.size());
    }
}
