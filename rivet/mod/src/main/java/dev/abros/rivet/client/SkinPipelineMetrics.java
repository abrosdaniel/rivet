package dev.abros.rivet.client;
import java.util.concurrent.atomic.AtomicLong;
/** Opt-in stage counters; no timing or atomics on the normal client path. */
final class SkinPipelineMetrics {
 static final boolean ENABLED=System.getenv("RIVET_SKIN_BENCH_OUTPUT")!=null;
 static final AtomicLong decodeNanos=new AtomicLong(),decodeCount=new AtomicLong(),uploadNanos=new AtomicLong(),uploadCount=new AtomicLong(),encodedPeak=new AtomicLong(),decodedPeak=new AtomicLong(),decodedTotal=new AtomicLong();
 static long clock(){return ENABLED?System.nanoTime():0;}
 static void decode(long start,long bytes){if(ENABLED){decodeNanos.addAndGet(System.nanoTime()-start);decodeCount.incrementAndGet();decodedTotal.addAndGet(bytes);}}
 static void upload(long start){if(ENABLED){uploadNanos.addAndGet(System.nanoTime()-start);uploadCount.incrementAndGet();}}
 static void memory(long encoded,long decoded){if(ENABLED){encodedPeak.accumulateAndGet(encoded,Math::max);decodedPeak.accumulateAndGet(decoded,Math::max);}}
 static void reset(){decodeNanos.set(0);decodeCount.set(0);uploadNanos.set(0);uploadCount.set(0);encodedPeak.set(0);decodedPeak.set(0);decodedTotal.set(0);}
}
