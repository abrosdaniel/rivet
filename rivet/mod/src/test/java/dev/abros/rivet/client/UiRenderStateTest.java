package dev.abros.rivet.client;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class UiRenderStateTest {
    @Test void initializationAndDrawingFailuresSwitchOnceBeforeCleanup() {
        for (Throwable cause : List.of(new UnsatisfiedLinkError("missing library"),
                new ExceptionInInitializerError("native initializer"),
                new IllegalStateException("unsupported architecture/cache/font/stencil/surface"),
                new IllegalArgumentException("draw failed"))) {
            var reports = new ArrayList<Throwable>();
            var state = new UiRenderState(false, (stage, failure) -> reports.add(failure));
            var releases = new AtomicInteger();
            state.fail("fixture", cause, () -> {
                assertFalse(state.available(), "Neither drawing nor metrics may retry during cleanup");
                releases.incrementAndGet();
                state.fail("nested", new NoClassDefFoundError("failed initializer"), () -> fail("retry"));
            });
            state.fail("next frame", new NoClassDefFoundError(), () -> fail("second release"));
            assertEquals(UiRenderState.Mode.NATIVE, state.mode());
            assertEquals(List.of(cause), reports);
            assertEquals(1, releases.get());
        }
    }

    @Test void strictModeStillFailsAfterCleanupAndPreservesOriginalCause() {
        var reports = new ArrayList<Throwable>();
        var state = new UiRenderState(true, (stage, failure) -> reports.add(failure));
        var cause = new UnsatisfiedLinkError("missing library");
        var cleanup = new IllegalStateException("cleanup failed");
        var failure = assertThrows(AssertionError.class, () -> state.fail("native load", cause, () -> { throw cleanup; }));
        assertSame(cause, failure.getCause());
        assertArrayEquals(new Throwable[]{cleanup}, cause.getSuppressed());
        assertEquals(List.of(cause), reports);
        assertFalse(state.available());
    }

    @Test void ClosingUnusedRendererDoesNotLoadOrRetryAnything() {
        var state = new UiRenderState(false, (stage, failure) -> fail("diagnostic after shutdown"));
        var releases = new AtomicInteger();
        state.close(releases::incrementAndGet);
        state.close(() -> fail("double cleanup"));
        state.fail("late metric", new LinkageError(), () -> fail("late retry"));
        assertEquals(1, releases.get());
        assertEquals(UiRenderState.Mode.CLOSED, state.mode());
    }
}
