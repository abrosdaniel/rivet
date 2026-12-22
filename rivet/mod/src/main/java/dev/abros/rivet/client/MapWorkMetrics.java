package dev.abros.rivet.client;

import dev.abros.rivet.core.PerformanceMetrics;

/** Timings preserve the original task and avoid clocks/wrappers when diagnostics are disabled. */
final class MapWorkMetrics {
    enum Queue {
        COLOURS("colours"), FILES("files"), INDEX("index"), PREVIEWS("previews");
        final String wait,work;
        Queue(String name){wait="client.map."+name+".wait";work="client.map."+name+".work";}
    }
    static Runnable queued(Queue queue,Runnable action){
        long submitted=PerformanceMetrics.start();
        if(submitted==0)return action;
        return ()->{
            PerformanceMetrics.end(queue.wait,submitted);
            long started=PerformanceMetrics.start();
            try{action.run();}finally{PerformanceMetrics.end(queue.work,started);}
        };
    }
    private MapWorkMetrics(){}
}
