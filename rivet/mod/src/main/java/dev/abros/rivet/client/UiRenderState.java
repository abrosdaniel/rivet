package dev.abros.rivet.client;

import java.util.function.BiConsumer;

/** One irreversible fallback decision for drawing and text measurement in a client session. */
final class UiRenderState {
    enum Mode { SKIA, NATIVE, CLOSED }

    private final boolean strict;
    private final BiConsumer<String, Throwable> diagnostic;
    private volatile Mode mode = Mode.SKIA;

    UiRenderState(boolean strict, BiConsumer<String, Throwable> diagnostic) {
        this.strict = strict;
        this.diagnostic = diagnostic;
    }

    boolean available() { return mode == Mode.SKIA; }
    Mode mode() { return mode; }

    synchronized void fail(String stage, Throwable failure, Runnable release) {
        if (!available()) return;
        // Switch before cleanup: nested/native rendering must never retry the failed renderer.
        mode = Mode.NATIVE;
        try {
            release.run();
        } catch (RuntimeException | LinkageError cleanup) {
            if (cleanup != failure) failure.addSuppressed(cleanup);
        }
        diagnostic.accept(stage, failure);
        if (strict) throw new AssertionError("Skia UI fallback in strict verification: " + stage, failure);
    }

    synchronized void close(Runnable release) {
        if (mode == Mode.CLOSED) return;
        mode = Mode.CLOSED;
        release.run();
    }
}
