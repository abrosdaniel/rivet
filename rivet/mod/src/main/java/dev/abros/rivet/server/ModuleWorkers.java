package dev.abros.rivet.server;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import dev.abros.rivet.core.WorkerShutdown;

/** Stop submissions and await interrupted workers while PostgreSQL is still open. */
final class ModuleWorkers {
 private static final Map<Object,BooleanSupplier> draining=new IdentityHashMap<>();
 /** Keep the owner reachable until its actual workers finish, including after a timeout. */
 static synchronized void retain(Object owner,BooleanSupplier terminated){draining.put(owner,terminated);}
 /** Shared readers stay open until every user has actually left, not until its wait expires. */
 static synchronized void retain(Object owner,BooleanSupplier terminated,Runnable release){
  retain(owner,()->{if(!terminated.getAsBoolean())return false;release.run();return true;});
 }
 static synchronized boolean finishStop(){draining.values().removeIf(BooleanSupplier::getAsBoolean);return draining.isEmpty();}
 static void stop(ExecutorService... workers){
  if(!stop(Duration.ofSeconds(5),Duration.ofSeconds(5),workers))
   com.mojang.logging.LogUtils.getLogger().warn("Rivet workers still running after forced shutdown timeout");
 }
 static boolean stop(Duration grace,Duration forced,ExecutorService... workers){
  for(var worker:workers)if(worker!=null)retain(worker,worker::isTerminated);
  boolean stopped=WorkerShutdown.stop(grace,forced,workers);
  finishStop();
  return stopped;
 }
}
