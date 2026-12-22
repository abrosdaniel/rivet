package dev.abros.rivet.client;

import java.util.ArrayDeque;
import java.util.Objects;

/** Reverse-order ownership, including resources acquired by a constructor which never completes. */
final class UiNativeResources implements AutoCloseable {
    private final ArrayDeque<AutoCloseable> owned = new ArrayDeque<>();

    <T extends AutoCloseable> T own(T resource) {
        owned.push(Objects.requireNonNull(resource, "Cannot create UI native resource"));
        return resource;
    }

    @Override public void close() {
        Throwable failure = null;
        while (!owned.isEmpty()) {
            try { owned.pop().close(); }
            catch (Exception | LinkageError cleanup) {
                if (failure == null) failure = cleanup;
                else if (failure != cleanup) failure.addSuppressed(cleanup);
            }
        }
        if (failure != null) {
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof LinkageError linkage) throw linkage;
            throw new IllegalStateException("Cannot release UI native resources", failure);
        }
    }
}
