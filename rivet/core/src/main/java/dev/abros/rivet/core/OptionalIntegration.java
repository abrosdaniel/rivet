package dev.abros.rivet.core;

import java.util.Objects;
import java.util.function.*;
import java.util.concurrent.atomic.AtomicLong;
import com.google.gson.JsonObject;

/** Cached API contract checks and independent, fail-closed optional capabilities. */
public final class OptionalIntegration {
 @FunctionalInterface public interface Operation<T>{T run()throws Exception;}
 /** A supported API whose runtime is still starting; does not consume the failure budget. */
 public static final class NotReadyException extends Exception {public NotReadyException(String message){super(message);}}
 private static final AtomicLong CHANGES=new AtomicLong();
 private static final long PROBE_RETRY_NANOS=250_000_000L;
 private final String id;
 private final BooleanSupplier installed,enabled;
 private final BiConsumer<String,Throwable> logger;
 private final Supplier<String> version;
 private final Operation<String> probe;
 private final LongSupplier clock,nanoClock;
 private int failures,totalFailures;
 private String error="",api="",waiting="";
 private Boolean supported;
 private long revision,lastCheckAt,lastSuccessAt,retryAfterNanos;

 public OptionalIntegration(String id,BooleanSupplier installed,BooleanSupplier enabled,BiConsumer<String,Throwable> logger){this(id,installed,enabled,()->Messages.text("rivet.ui.unknown_478fa305"),()->"",logger);}
 public OptionalIntegration(String id,BooleanSupplier installed,BooleanSupplier enabled,Supplier<String> version,Operation<String> probe,BiConsumer<String,Throwable> logger){this(id,installed,enabled,version,probe,logger,System::currentTimeMillis,System::nanoTime);}
 OptionalIntegration(String id,BooleanSupplier installed,BooleanSupplier enabled,Supplier<String> version,Operation<String> probe,BiConsumer<String,Throwable> logger,LongSupplier clock,LongSupplier nanoClock){
  this.id=id;this.installed=installed;this.enabled=enabled;this.version=version;this.probe=probe;this.logger=logger;this.clock=clock;this.nanoClock=nanoClock;
 }
 public synchronized boolean available(){
  if(!enabled.getAsBoolean()||!installed.getAsBoolean()||failures>=3)return false;
  if(supported==null){
   // A provider may register after the mod is loaded. Do not poison the API cache,
   // or perform reflection on every rendered frame while waiting for it.
   if(!waiting.isEmpty()&&nanoClock.getAsLong()-retryAfterNanos<0)return false;
   lastCheckAt=clock.getAsLong();
   try{api=Objects.requireNonNullElse(probe.run(),"");supported=true;recovered();}
   catch(NotReadyException pending){waiting(pending);retryAfterNanos=nanoClock.getAsLong()+PROBE_RETRY_NANOS;return false;}
   catch(Exception|LinkageError failure){supported=false;waiting="";error=reason(failure);totalFailures++;log(failure);}
   changed();
  }
  return Boolean.TRUE.equals(supported);
 }
 public synchronized String status(){
  if(!enabled.getAsBoolean())return Messages.text("rivet.core.disabled_in_settings_3f84ccd8");
  if(!installed.getAsBoolean())return Messages.text("rivet.core.not_installed_11382e05");
  boolean available=available();
  if(failures>=3)return Messages.text("rivet.core.disabled_after_errors_1d348996");
  if(!waiting.isEmpty())return Messages.text("rivet.core.loading_72005dc8");
  if(!available)return Messages.text("rivet.core.incompatible_api_1b7ce3ad");
  return error.isEmpty()?Messages.text("rivet.core.available_c5b5188a"):Messages.text("rivet.core.api_error_74951da1")+failures+" / 3)";
 }
 public synchronized JsonObject diagnostics(){
  var row=new JsonObject();boolean detected=installed.getAsBoolean(),available=available();
  row.addProperty("id",id);row.addProperty("version",detected?version.get():"");
  row.addProperty("status",status());row.addProperty("available",available);row.addProperty("api",api);
  row.addProperty("detected",detected);
  row.addProperty("apiState",supported==null?"NOT_CHECKED":supported?"SUPPORTED":"UNSUPPORTED");
  row.addProperty("runtimeState",!enabled.getAsBoolean()?"DISABLED":!detected?"ABSENT":failures>=3?"SUSPENDED":Boolean.FALSE.equals(supported)?"INCOMPATIBLE":!waiting.isEmpty()?"STARTING":!error.isEmpty()?"FAILED":available?"READY":"UNAVAILABLE");
  // A successful probe/operation is not a compatibility regression run. Exact
  // version/OS/fixture reports are recorded separately by the live test suite.
  row.addProperty("verification","NOT_RUN");
  row.addProperty("lastCheckAt",lastCheckAt);row.addProperty("lastSuccessAt",lastSuccessAt);
  row.addProperty("reason",waiting.isEmpty()?error:waiting);row.addProperty("failures",failures);
  row.addProperty("totalFailures",totalFailures);row.addProperty("revision",revision);return row;
 }
 public synchronized long revision(){return revision;}
 public static long changes(){return CHANGES.get();}
 private void changed(){revision=CHANGES.incrementAndGet();}
 /** No provider exception messages, URLs, player payloads or nested causes leave this boundary. */
 private static String reason(Throwable failure){
  for(int depth=0;depth<8&&failure.getCause()!=null&&failure.getCause()!=failure;depth++)failure=failure.getCause();
  String type=failure.getClass().getSimpleName();return type.matches("[A-Za-z0-9_$]{1,80}")?type:"AdapterFailure";
 }
 private Throwable safeFailure(Throwable failure){var clean=new IllegalStateException(id+": "+reason(failure));clean.setStackTrace(failure.getStackTrace());return clean;}
 private void log(Throwable failure){if(failure instanceof InterruptedException)Thread.currentThread().interrupt();logger.accept(id,safeFailure(failure));}
 private void waiting(NotReadyException failure){String next=Objects.requireNonNullElse(failure.getMessage(),"Starting");if(!waiting.equals(next)){waiting=next;changed();}}
 private void recovered(){if(failures!=0||!error.isEmpty()||!waiting.isEmpty()){failures=0;error="";waiting="";changed();}}
 private void failed(Throwable failure){waiting="";failures++;totalFailures++;error=reason(failure);changed();log(failure);}
 public synchronized <T>T call(Operation<T> action,Supplier<T> fallback){
  if(!available())return fallback.get();lastCheckAt=clock.getAsLong();
  try{T value=action.run();lastSuccessAt=clock.getAsLong();recovered();return value;}
  catch(NotReadyException pending){waiting(pending);return fallback.get();}
  catch(IllegalArgumentException expected){throw expected;}
  catch(Exception|LinkageError failure){failed(failure);return fallback.get();}
 }
 public synchronized <T>T required(Operation<T> action)throws Exception{
  if(!available())throw new IllegalArgumentException(id+": "+status());lastCheckAt=clock.getAsLong();
  try{T value=action.run();lastSuccessAt=clock.getAsLong();recovered();return value;}
  catch(NotReadyException pending){waiting(pending);throw new IllegalArgumentException(pending.getMessage());}
  catch(IllegalArgumentException expected){throw expected;}
  catch(Exception|LinkageError failure){failed(failure);throw new IllegalStateException(Messages.text("rivet.core.adapter_error_62acb454")+id,safeFailure(failure));}
 }
 public synchronized void reset(){failures=totalFailures=0;error="";api="";waiting="";supported=null;lastCheckAt=lastSuccessAt=retryAfterNanos=0;changed();}
}
