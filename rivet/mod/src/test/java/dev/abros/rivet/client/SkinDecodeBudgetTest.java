package dev.abros.rivet.client;

import java.util.ArrayList;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SkinDecodeBudgetTest {
    @Test void decodeWaitsForUploadCapacityAndCancellationWakesIt()throws Exception{
        var budget=new SkinDecodeBudget(1024);var full=budget.reserve(1024);var current=new java.util.concurrent.atomic.AtomicBoolean(true);
        try(var executor=Executors.newSingleThreadExecutor()){
            var started=new CountDownLatch(1);var waiting=executor.submit(()->{started.countDown();return budget.await(1024,current::get);});
            assertTrue(started.await(1,TimeUnit.SECONDS));assertFalse(waiting.isDone());full.close();var admitted=waiting.get(2,TimeUnit.SECONDS);assertNotNull(admitted);
            var canceled=executor.submit(()->budget.await(1024,current::get));current.set(false);budget.wake();assertNull(canceled.get(2,TimeUnit.SECONDS));
            admitted.close();assertEquals(0,budget.used());
        }
    }
    @Test void hdImagesReserveBeforeAllocationAndReleaseExactlyOnce(){
        var budget=new SkinDecodeBudget(32L*1024*1024);
        var images=new ArrayList<SkinDecodeBudget.Lease>();
        for(int i=0;i<8;i++)images.add(budget.reserve(1024L*1024*4));
        assertEquals(32L*1024*1024,budget.used());
        assertNull(budget.reserve(1));
        images.getFirst().close();images.getFirst().close();
        assertEquals(28L*1024*1024,budget.used());
        assertNotNull(budget.reserve(1024L*1024*4));
        assertNull(budget.reserve(Long.MAX_VALUE));
        assertNull(budget.reserve(0));assertNull(budget.reserve(-1));
    }

    @Test void concurrentCompletionAndResetCannotOverAdmitOrUnderflow()throws Exception{
        var budget=new SkinDecodeBudget(1024);
        try(var pool=Executors.newFixedThreadPool(4)){
            var jobs=new ArrayList<Future<?>>();
            for(int worker=0;worker<4;worker++)jobs.add(pool.submit(()->{
                for(int i=0;i<1000;i++){
                    var lease=budget.reserve(256);
                    if(lease!=null){assertTrue(budget.used()<=1024);lease.close();lease.close();}
                }
            }));
            for(var job:jobs)job.get(5,TimeUnit.SECONDS);
        }
        assertEquals(0,budget.used());
    }
}
