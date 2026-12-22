package dev.abros.rivet.core.map;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MapMemoryBudgetTest {
 @Test void sharedBufferRemainsChargedAfterCacheEvictionUntilWorkerAndUploadRelease(){
  var budget=new MapMemoryBudget(32);var cache=budget.reserve(24);var worker=cache.retain();var upload=worker.retain();
  assertEquals(24,budget.used());cache.close();cache.close();assertNull(budget.reserve(9));
  worker.close();assertEquals(24,budget.used());var other=budget.reserve(8);assertEquals(32,budget.used());
  upload.close();assertEquals(8,budget.used());other.close();assertEquals(0,budget.used());assertEquals(32,budget.peak());
  assertThrows(IllegalStateException.class,cache::retain);
 }
 @Test void atomicImagePartsShareCoarseLevelsWithoutDoubleCharging(){
  var budget=new MapMemoryBudget(1500);var parts=budget.reserveAll(1024,340);assertNotNull(parts);var overview=parts[1].retain();
  assertEquals(1364,budget.used());assertNull(budget.reserveAll(100,100));assertEquals(1364,budget.used());
  parts[0].close();parts[1].close();assertEquals(340,budget.used());overview.close();assertEquals(0,budget.used());
  assertThrows(IllegalArgumentException.class,()->budget.reserveAll(1500,1));assertEquals(0,budget.used());
 }
 @Test void invalidAndExhaustedAdmissionsDoNotOverflowOrChangeUsage(){
  var budget=new MapMemoryBudget(Long.MAX_VALUE);assertThrows(IllegalArgumentException.class,()->budget.reserve(0));
  var one=budget.reserve(Long.MAX_VALUE-1);assertNull(budget.reserve(2));var two=budget.reserve(1);
  assertEquals(Long.MAX_VALUE,budget.used());one.close();two.close();assertEquals(0,budget.used());
  assertThrows(IllegalArgumentException.class,()->new MapMemoryBudget(0));
 }
}
