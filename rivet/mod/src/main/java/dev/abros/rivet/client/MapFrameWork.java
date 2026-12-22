package dev.abros.rivet.client;

import dev.abros.rivet.core.PerformanceMetrics;
import dev.abros.rivet.core.map.MapWorkBudget;

/** Opt-in render-thread profiling; normal admission belongs to the existing stage quotas. */
final class MapFrameWork {
    // The unshipped benchmark can replace this with an experimental shared-limit ledger.
    static MapWorkBudget.Frame frame;
    private static long previous;
    static void beginFrame() {
        beginFrame(PerformanceMetrics.start());
    }
    private static void beginFrame(long now) {
        if(now==0){frame=null;previous=0;return;}
        if(frame==null)frame=new MapWorkBudget.Frame(false);
        frame.begin(previous == 0 ? 16_000_000 : now - previous);previous=now;
    }
    static long start() { return frame==null?0:PerformanceMetrics.start(); }
    static long finish(MapWorkBudget.Kind kind,long started) {
        if(started==0)return 0;
        long now=PerformanceMetrics.start();if(now!=0)charge(kind,now-started);return now;
    }
    static boolean admit(MapWorkBudget.Kind kind) { return frame==null||frame.admit(kind); }
    static void charge(MapWorkBudget.Kind kind, long nanos) { if(frame!=null)frame.charge(kind, Math.max(0, nanos)); }
    static void endFrame() {
        long now=PerformanceMetrics.start();
        if(now!=0&&frame!=null)PerformanceMetrics.record("client.map.frame.work",frame.spent(),false);
        // Client ticks precede RenderFrame.Pre. Open the next ledger only after rendering,
        // so its tick sampling is retained when Pre adds further sampling and GPU work.
        beginFrame(now);
    }
    private MapFrameWork() {}
}
