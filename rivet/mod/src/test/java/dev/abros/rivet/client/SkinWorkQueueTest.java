package dev.abros.rivet.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SkinWorkQueueTest {
    @Test void aBusyOwnerCannotConsumeOtherOwnersSlotsOrSkipTheirTurn(){
        var queue=new SkinWorkQueue<String,Object>(4,2);var a1=new Object();var a2=new Object();var b1=new Object();var b2=new Object();
        assertTrue(queue.offer("a",a1));assertTrue(queue.offer("a",a2));assertFalse(queue.offer("a",new Object()));
        assertTrue(queue.offer("b",b1));assertTrue(queue.offer("b",b2));assertFalse(queue.offer("c",new Object()));
        assertSame(a1,queue.poll());assertSame(b1,queue.peek());assertSame(b1,queue.poll());assertSame(a2,queue.poll());assertSame(b2,queue.poll());
        assertNull(queue.poll());assertEquals(4,queue.admitted(),"Decode is not the end of the inflight lease");
        queue.release(a1);queue.release(a1);assertEquals(3,queue.admitted());assertTrue(queue.offer("c",new Object()));
    }
    @Test void resetReturnsPendingWorkWithoutReleasingTheRunningOrReadyLease(){
        var queue=new SkinWorkQueue<String,Object>(4,3);Object active=new Object(),pending=new Object();
        queue.offer("a",active);queue.offer("a",pending);assertSame(active,queue.poll());
        var discarded=queue.clearPending();assertEquals(java.util.List.of(pending),discarded);assertNull(queue.poll());
        discarded.forEach(queue::release);assertEquals(1,queue.admitted());queue.release(active);assertEquals(0,queue.admitted());
        assertTrue(queue.offer("a",new Object()));
    }
}
