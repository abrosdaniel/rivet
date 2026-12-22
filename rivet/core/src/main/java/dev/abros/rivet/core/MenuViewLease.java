package dev.abros.rivet.core;

import java.util.Objects;
import java.util.function.Predicate;

/** One connection's visible menu subscription. Failed admission is retried on the next tick. */
public final class MenuViewLease<O> {
    public record Topic(String section, String id) {
        public static final Topic NONE = new Topic("", "");
        public Topic {
            Objects.requireNonNull(section);
            Objects.requireNonNull(id);
        }
    }

    private O owner;
    private Topic accepted;
    private long acceptedAt;

    public void update(O current, Topic topic, long now, Predicate<Topic> enqueue) {
        if (owner == current && topic.equals(accepted) && now >= acceptedAt && now - acceptedAt < 10_000) return;
        // Drop the old screen reference immediately, even while the transport is full.
        if (owner != current) { owner = current; accepted = null; }
        if (enqueue.test(topic)) {
            accepted = topic;
            acceptedAt = now;
        } else accepted = null;
    }

    public void reset() { owner = null; accepted = null; acceptedAt = 0; }
}
