package dev.abros.rivet.core;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
class OptionalIntegrationTest {
 private OptionalIntegration adapter(boolean installed,boolean enabled,AtomicInteger errors){return new OptionalIntegration("test",()->installed,()->enabled,(id,error)->errors.incrementAndGet());}
 @Test void absentOrDisabledNeverTouchesOptionalClasses(){for(boolean installed:new boolean[]{false,true}){var errors=new AtomicInteger();var a=adapter(installed,false,errors);assertEquals("fallback",a.call(()->{throw new AssertionError("Loaded optional API");},()->"fallback"));assertFalse(a.available());assertEquals(0,errors.get());}var a=adapter(false,true,new AtomicInteger());assertEquals("Не установлен",a.status());assertEquals(false,a.call(()->{throw new NoClassDefFoundError();},()->false));}
 @Test void repeatedApiFailureIsIsolatedUntilLifecycleReset(){var errors=new AtomicInteger();var broken=adapter(true,true,errors);var good=adapter(true,true,new AtomicInteger());for(int i=0;i<8;i++)assertFalse(broken.call(()->{throw new NoClassDefFoundError("missing API");},()->false));assertEquals(3,errors.get());assertFalse(broken.available());assertEquals("Отключён после ошибок",broken.status());assertTrue(good.call(()->true,()->false));broken.reset();assertTrue(broken.available());assertTrue(broken.call(()->true,()->false));}
 @Test void permissionOrValidationRejectionDoesNotDisableIntegration(){var errors=new AtomicInteger();var a=adapter(true,true,errors);for(int i=0;i<4;i++)assertThrows(IllegalArgumentException.class,()->a.required(()->{throw new IllegalArgumentException("denied");}));assertEquals(0,errors.get());assertTrue(a.available());}
 @Test void requiredMutationsNeverReportSuccessWhenAbsentOrBroken(){assertThrows(IllegalArgumentException.class,()->adapter(false,true,new AtomicInteger()).required(()->true));var a=adapter(true,true,new AtomicInteger());assertThrows(IllegalStateException.class,()->a.required(()->{throw new ReflectiveOperationException();}));}

 @Test void contractIsProbedOnceUntilLifecycleReset(){var calls=new AtomicInteger();var a=new OptionalIntegration("mod:feature",()->true,()->true,()->"2.1",()->{calls.incrementAndGet();return "API 2";},(id,e)->{});for(int i=0;i<100;i++)assertTrue(a.available());assertEquals(1,calls.get());assertEquals("2.1",a.diagnostics().get("version").getAsString());assertEquals("API 2",a.diagnostics().get("api").getAsString());a.reset();assertTrue(a.available());assertEquals(2,calls.get());}
 @Test void installedButUnsupportedCapabilityIsNotRetriedOrReportedAvailable(){var probes=new AtomicInteger();var a=new OptionalIntegration("mod:editor",()->true,()->true,()->"3",()->{probes.incrementAndGet();throw new NoSuchMethodException("editor");},(id,e)->{});for(int i=0;i<100;i++)assertFalse(a.available());assertEquals(1,probes.get());assertEquals("Несовместимый API",a.status());assertEquals("NoSuchMethodException",a.diagnostics().get("reason").getAsString());}
 @Test void editorFailureDoesNotDisableIndependentLayersAndPublishesRevision(){var layers=adapter(true,true,new AtomicInteger());var editor=adapter(true,true,new AtomicInteger());long before=OptionalIntegration.changes();for(int i=0;i<3;i++)editor.call(()->{throw new ReflectiveOperationException("editor failed");},()->false);assertFalse(editor.available());assertTrue(layers.available());assertTrue(OptionalIntegration.changes()>before);assertEquals(3,editor.diagnostics().get("failures").getAsInt());}
 @Test void successfulRequiredOperationClearsPreviousError()throws Exception{var a=adapter(true,true,new AtomicInteger());assertThrows(IllegalStateException.class,()->a.required(()->{throw new ReflectiveOperationException("failed");}));long before=a.revision();assertTrue(a.required(()->true));assertEquals("Доступен",a.status());assertEquals("",a.diagnostics().get("reason").getAsString());assertTrue(a.revision()>before);}
 @Test void runtimeLoadingDoesNotConsumeFailuresAndRecovers(){var errors=new AtomicInteger();var a=adapter(true,true,errors);for(int i=0;i<100;i++)assertFalse(a.call(()->{throw new OptionalIntegration.NotReadyException("Starting");},()->false));assertEquals("Загружается",a.status());assertTrue(a.available());assertEquals(0,errors.get());assertEquals(0,a.diagnostics().get("failures").getAsInt());assertEquals("Starting",a.diagnostics().get("reason").getAsString());assertTrue(a.call(()->true,()->false));assertEquals("Доступен",a.status());assertEquals("",a.diagnostics().get("reason").getAsString());}
 @Test void requiredLoadingIsAnActionableRejectionAndDoesNotDisable()throws Exception{var a=adapter(true,true,new AtomicInteger());assertThrows(IllegalArgumentException.class,()->a.required(()->{throw new OptionalIntegration.NotReadyException("Starting");}));assertEquals("Загружается",a.status());assertEquals(0,a.diagnostics().get("failures").getAsInt());assertTrue(a.required(()->true));}

 @Test void providerStartingDuringProbeRetriesWithBoundedFrequency(){
  var nanos=new java.util.concurrent.atomic.AtomicLong();var wall=new java.util.concurrent.atomic.AtomicLong(1234);var probes=new AtomicInteger();var ready=new java.util.concurrent.atomic.AtomicBoolean();
  var a=new OptionalIntegration("voice:client",()->true,()->true,()->"2.6",()->{probes.incrementAndGet();if(!ready.get())throw new OptionalIntegration.NotReadyException("Starting");return "Voice API";},(id,e)->fail("Starting is not a failure"),wall::get,nanos::get);
  for(int i=0;i<1000;i++){assertFalse(a.available());assertEquals("Загружается",a.status());}
  assertEquals(1,probes.get());assertEquals("STARTING",a.diagnostics().get("runtimeState").getAsString());
  ready.set(true);nanos.set(249_999_999);assertFalse(a.available());nanos.incrementAndGet();assertTrue(a.available());
  assertEquals(2,probes.get());assertEquals("SUPPORTED",a.diagnostics().get("apiState").getAsString());assertEquals(0,a.diagnostics().get("failures").getAsInt());
 }
 @Test void successResetsConsecutiveBudgetButRetainsLifetimeCount(){
  var a=adapter(true,true,new AtomicInteger());
  for(int i=0;i<10;i++){assertFalse(a.call(()->{throw new ReflectiveOperationException();},()->false));assertTrue(a.call(()->true,()->false));}
  assertTrue(a.available());assertEquals(0,a.diagnostics().get("failures").getAsInt());assertEquals(10,a.diagnostics().get("totalFailures").getAsInt());
 }
 @Test void exceptionPayloadDoesNotEscapeThroughDiagnosticLogOrRequiredCause(){
  var logged=new java.util.ArrayList<Throwable>();var a=new OptionalIntegration("test",()->true,()->true,(id,e)->logged.add(e));
  var thrown=assertThrows(IllegalStateException.class,()->a.required(()->{throw new ReflectiveOperationException("https://provider/private?token=SECRET",new java.io.IOException("PRIVATE PLAYER PAYLOAD"));}));
  var text=new java.io.StringWriter();thrown.printStackTrace(new java.io.PrintWriter(text));logged.forEach(e->e.printStackTrace(new java.io.PrintWriter(text)));
  assertFalse(text.toString().contains("SECRET"));assertFalse(text.toString().contains("PRIVATE PLAYER"));assertFalse(a.diagnostics().toString().contains("private?"));assertEquals("IOException",a.diagnostics().get("reason").getAsString());
 }
 @Test void failedProbeDoesNotKeepEarlierStartingState(){
  var nanos=new java.util.concurrent.atomic.AtomicLong();var probes=new AtomicInteger();
  var a=new OptionalIntegration("test",()->true,()->true,()->"1",()->{if(probes.incrementAndGet()==1)throw new OptionalIntegration.NotReadyException("Starting");throw new NoSuchMethodException("missing");},(id,e)->{},()->1L,nanos::get);
  assertFalse(a.available());nanos.set(250_000_000);assertFalse(a.available());assertEquals("Несовместимый API",a.status());assertEquals("INCOMPATIBLE",a.diagnostics().get("runtimeState").getAsString());
 }
 @Test void diagnosticsDoNotConfuseDetectionApiAndActualRegressionRun(){
  var clock=new java.util.concurrent.atomic.AtomicLong(100);var a=new OptionalIntegration("test",()->true,()->true,()->"1",()->"API",(id,e)->{},clock::get,System::nanoTime);
  var d=a.diagnostics();assertTrue(d.get("detected").getAsBoolean());assertEquals("SUPPORTED",d.get("apiState").getAsString());assertEquals("NOT_RUN",d.get("verification").getAsString());assertEquals(100,d.get("lastCheckAt").getAsLong());assertEquals(0,d.get("lastSuccessAt").getAsLong());
  clock.set(200);assertTrue(a.call(()->true,()->false));assertEquals(200,a.diagnostics().get("lastSuccessAt").getAsLong());assertEquals("NOT_RUN",a.diagnostics().get("verification").getAsString());a.reset();assertEquals(0,a.diagnostics().get("lastSuccessAt").getAsLong());
 }
 @Test void absentDiagnosticDoesNotRunProbeOrMisreportApiSupport(){
  var a=new OptionalIntegration("test",()->false,()->true,()->"1",()->{throw new AssertionError();},(id,e)->{});var d=a.diagnostics();assertFalse(d.get("detected").getAsBoolean());assertEquals("NOT_CHECKED",d.get("apiState").getAsString());assertEquals("ABSENT",d.get("runtimeState").getAsString());assertEquals(0,d.get("lastCheckAt").getAsLong());
 }
 @Test void interruptedOperationRestoresInterruptWithoutLeakingMessage(){
  var a=adapter(true,true,new AtomicInteger());try{assertFalse(a.call(()->{throw new InterruptedException("secret");},()->false));assertTrue(Thread.currentThread().isInterrupted());assertEquals("InterruptedException",a.diagnostics().get("reason").getAsString());}finally{Thread.interrupted();}
 }
}

