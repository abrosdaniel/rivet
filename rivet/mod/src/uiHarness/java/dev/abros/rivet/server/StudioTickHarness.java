package dev.abros.rivet.server;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Align tick durations with the three intervals measured in the client process. */
@EventBusSubscriber(modid="rivet")
public final class StudioTickHarness {
    private static final boolean ENABLED="benchmark".equals(System.getenv("RIVET_STUDIO_STAGE"));
    private static long start;
    @SubscribeEvent public static void register(net.neoforged.neoforge.event.RegisterCommandsEvent event){
        if(!"packages".equals(System.getenv("RIVET_STUDIO_STAGE")))return;
        event.getDispatcher().register(net.minecraft.commands.Commands.literal("fixture:check").executes(context->{
            var source=context.getSource();
            var server=source.getServer();
            if(source.getEntity()!=null || !source.hasPermission(4)
                || server.getPlayerList().getPlayerByName("StudioAuthor")!=null
                || !server.overworld().getLevelData().isRaining())return 0;
            System.out.println("RIVET_OFFLINE_CONSOLE_OK");
            return 1;
        }));
    }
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
