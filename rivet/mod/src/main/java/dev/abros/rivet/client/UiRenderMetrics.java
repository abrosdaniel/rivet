package dev.abros.rivet.client;

/** Opt-in render-thread counters; no timers or retained samples during normal play. */
final class UiRenderMetrics {
    static final boolean ENABLED=System.getenv("RIVET_UI_BENCH_OUTPUT")!=null;
    static long supportQueries,advanceLoads,glyphStrings,batches,commands,stateSnapshots,nativeFlushes,drawNanos;
    static void reset(){supportQueries=advanceLoads=glyphStrings=batches=commands=stateSnapshots=nativeFlushes=drawNanos=0;}
    static long[] snapshot(){return new long[]{supportQueries,advanceLoads,glyphStrings,batches,commands,stateSnapshots,nativeFlushes,drawNanos};}
    private UiRenderMetrics(){}
}
