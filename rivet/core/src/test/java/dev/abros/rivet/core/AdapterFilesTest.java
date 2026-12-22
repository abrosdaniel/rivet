package dev.abros.rivet.core;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AdapterFilesTest {
 @Test void fullQueueRetainsLatestSnapshotAndDrainsAtStop()throws Exception{
  var worker=new AdapterFiles("adapter-test",e->fail(e));var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var saved=new AtomicInteger();
  try{worker.submit("load",()->{entered.countDown();await(release);});assertTrue(entered.await(2,TimeUnit.SECONDS));for(int n=1;n<=1000;n++){int value=n;worker.submit("save",()->saved.set(value));}release.countDown();assertTrue(worker.stop(Duration.ofSeconds(2),Duration.ofSeconds(1)));assertEquals(1000,saved.get());assertTrue(worker.terminated());assertThrows(RejectedExecutionException.class,()->worker.submit("save",()->{}));}
  finally{release.countDown();worker.stop(Duration.ZERO,Duration.ofSeconds(1));}
 }
 @Test void failingOptionalWriteDoesNotWedgeFutureSnapshots(){
  var failures=new AtomicInteger();var saved=new CountDownLatch(1);var worker=new AdapterFiles("adapter-test",e->failures.incrementAndGet());
  try{worker.submit("load",()->{throw new IllegalStateException();});worker.submit("save",saved::countDown);assertTrue(worker.stop(Duration.ofSeconds(2),Duration.ofSeconds(1)));assertEquals(1,failures.get());assertEquals(0,saved.getCount());}finally{worker.stop(Duration.ZERO,Duration.ofSeconds(1));}
 }
 @Test void timedOutOwnerStaysUnterminatedAndDoesNotRunLaterSnapshots()throws Exception{
  var worker=new AdapterFiles("adapter-test",e->fail(e));var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var saved=new AtomicInteger();
  try{worker.submit("load",()->{entered.countDown();await(release);});assertTrue(entered.await(2,TimeUnit.SECONDS));worker.submit("save",saved::incrementAndGet);assertFalse(worker.stop(Duration.ZERO,Duration.ofMillis(20)));assertFalse(worker.terminated());assertThrows(RejectedExecutionException.class,()->worker.submit("save",saved::incrementAndGet));release.countDown();assertTrue(worker.stop(Duration.ZERO,Duration.ofSeconds(2)));assertEquals(0,saved.get());}
  finally{release.countDown();worker.stop(Duration.ZERO,Duration.ofSeconds(1));}
 }
 @Test void boundedKeysRejectUnexpectedWorkInsteadOfSilentlyDroppingIt()throws Exception{
  var worker=new AdapterFiles("adapter-test",e->fail(e));var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
  try{worker.submit("load",()->{entered.countDown();await(release);});assertTrue(entered.await(2,TimeUnit.SECONDS));worker.submit("save",()->{});worker.submit("other",()->{});assertThrows(RejectedExecutionException.class,()->worker.submit("overflow",()->{}));}finally{release.countDown();worker.stop(Duration.ofSeconds(2),Duration.ofSeconds(1));}
 }
 private static void await(CountDownLatch latch){boolean interrupted=false;while(true)try{latch.await();break;}catch(InterruptedException e){interrupted=true;}if(interrupted)Thread.currentThread().interrupt();}
}
