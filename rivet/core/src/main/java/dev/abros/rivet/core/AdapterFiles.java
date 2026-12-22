package dev.abros.rivet.core;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** One optional-adapter owner; coalesces replaceable file snapshots, never durable domain mutations. */
public final class AdapterFiles {
 private final AtomicBoolean aborted=new AtomicBoolean();
 private final ExecutorService executor;
 private final CoalescingTasks<String> tasks;
 private boolean accepting=true;
 public AdapterFiles(String name,Consumer<RuntimeException> errors){
  executor=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(1),r->{var t=new Thread(r,name);t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy()){
   @Override public List<Runnable> shutdownNow(){aborted.set(true);return super.shutdownNow();}
  };
  // Loading once and replacing the latest saved snapshot are the only two keys.
  tasks=new CoalescingTasks<>(executor,2,errors);
 }
 public synchronized void submit(String key,Runnable action){
  if(!accepting)throw new RejectedExecutionException("Adapter owner stopped");
  tasks.submit(key,()->{if(!aborted.get())action.run();});
 }
 public boolean stop(Duration grace,Duration forced){synchronized(this){accepting=false;}return WorkerShutdown.stop(grace,forced,executor);}
 public boolean terminated(){return executor.isTerminated();}
}
