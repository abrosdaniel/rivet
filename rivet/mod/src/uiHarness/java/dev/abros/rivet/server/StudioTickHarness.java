package dev.abros.rivet.server;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Align tick durations with the three intervals measured in the client process. */
@EventBusSubscriber(modid="rivet")
public final class StudioTickHarness {
    private static final boolean ENABLED="benchmark".equals(System.getenv("RIVET_STUDIO_STAGE"));
    private static long start;
    @SubscribeEvent public static void before(ServerTickEvent.Pre event){
        if(ENABLED)start=System.nanoTime();
    }
    @SubscribeEvent public static void after(ServerTickEvent.Post event){
        if(ENABLED && start!=0){
            long duration=System.nanoTime()-start;
            System.out.println("STUDIO_TICK "+System.currentTimeMillis()+" "+duration);
        }
    }
}
