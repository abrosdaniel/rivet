package dev.abros.rivet.core;

import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MenuViewLeaseTest {
    @Test void clockRewindDoesNotSuspendSubscriptionRenewal() {
        var lease = new MenuViewLease<Object>();
        var owner = new Object();
        var topic = new MenuViewLease.Topic("home", "");
        var sent = new ArrayList<MenuViewLease.Topic>();
        java.util.function.Predicate<MenuViewLease.Topic> send = value -> { sent.add(value); return true; };
        lease.update(owner, topic, 60_000, send);
        lease.update(owner, topic, 1_000, send);
        lease.update(owner, topic, 10_999, send);
        assertEquals(2, sent.size());
        lease.update(owner, topic, 11_000, send);
        assertEquals(3, sent.size());
    }

    @Test void closesReplacesAndRenewsOnlyTheVisibleSubscription() {
        var lease = new MenuViewLease<Object>();
        var first = new Object();
        var second = new Object();
        var topic = new MenuViewLease.Topic("groups", "group-id");
        var sent = new ArrayList<MenuViewLease.Topic>();
        java.util.function.Predicate<MenuViewLease.Topic> send = value -> { sent.add(value); return true; };
        lease.update(first, topic, 0, send);
        lease.update(first, topic, 9_999, send);
        assertEquals(1, sent.size());
        lease.update(first, topic, 10_000, send);
        assertEquals(2, sent.size());
        lease.update(second, topic, 10_001, send);
        assertEquals(3, sent.size(), "A new view must establish its own lease");
        lease.update(null, MenuViewLease.Topic.NONE, 10_002, send);
        assertEquals(MenuViewLease.Topic.NONE, sent.getLast());
        lease.update(null, MenuViewLease.Topic.NONE, 10_003, send);
        assertEquals(4, sent.size());
        lease.reset();
        lease.update(null, MenuViewLease.Topic.NONE, 10_004, send);
        assertEquals(5, sent.size(), "A reconnect cannot inherit the previous connection's lease");
    }

    @Test void failedAdmissionDoesNotSuppressRetryOrReinstateAnOldView() {
        var lease = new MenuViewLease<Object>();
        var first = new Object();
        var topic = new MenuViewLease.Topic("notifications", "");
        lease.update(first, topic, 0, value -> true);
        var attempts = new ArrayList<MenuViewLease.Topic>();
        for (int tick = 1; tick <= 3; tick++) lease.update(null, MenuViewLease.Topic.NONE, tick,
                value -> { attempts.add(value); return false; });
        assertEquals(java.util.Collections.nCopies(3, MenuViewLease.Topic.NONE), attempts);
        var replacement = new MenuViewLease.Topic("players", "");
        lease.update(new Object(), replacement, 4, value -> { attempts.add(value); return true; });
        assertEquals(replacement, attempts.getLast());
    }

    @Test void changingTopicBackAfterRejectionStillRenewsTheLease() {
        var lease = new MenuViewLease<Object>();
        var owner = new Object();
        var topic = new MenuViewLease.Topic("home", "");
        lease.update(owner, topic, 0, value -> true);
        lease.update(owner, MenuViewLease.Topic.NONE, 1, value -> false);
        var sent = new ArrayList<MenuViewLease.Topic>();
        lease.update(owner, topic, 2, value -> { sent.add(value); return true; });
        assertEquals(java.util.List.of(topic), sent);
    }

    @Test void replacingQueuedSubscriptionCannotDispatchAClosedView() {
        var lease = new MenuViewLease<Object>();
        var transport = new MenuTransport<Object>();
        var owner = new Object();
        var clock = new java.util.concurrent.atomic.AtomicLong();
        java.util.function.Predicate<MenuViewLease.Topic> enqueue = topic -> {
            var packet = new com.google.gson.JsonObject();
            packet.addProperty("action", "subscribe");
            packet.addProperty("section", topic.section());
            packet.addProperty("id", topic.id());
            return transport.enqueue(packet, owner, false, clock.get());
        };
        lease.update(owner, new MenuViewLease.Topic("home", ""), 0, enqueue);
        assertEquals("home", Json.str(transport.dispatch(0, owner).getFirst(), "section"));
        clock.set(1);
        lease.update(owner, new MenuViewLease.Topic("groups", ""), 1, enqueue);
        assertTrue(transport.dispatch(1, owner).isEmpty(), "Throttle must still apply");
        clock.set(2);
        lease.update(null, MenuViewLease.Topic.NONE, 2, enqueue);
        var dispatched = transport.dispatch(550, null);
        assertEquals(1, dispatched.size());
        assertEquals("", Json.str(dispatched.getFirst(), "section"));
        assertEquals(0, transport.queued());
    }
}
