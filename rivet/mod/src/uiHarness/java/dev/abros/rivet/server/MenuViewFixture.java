package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import net.minecraft.commands.Commands;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Observes the real server lease; compiled only into the isolated native harness. */
@EventBusSubscriber(modid="rivet")
public final class MenuViewFixture {
    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if (!"true".equals(System.getenv("RIVET_REALTIME_FIXTURE"))) return;
        event.getDispatcher().register(Commands.literal("menuViewFixture").requires(s -> s.hasPermission(4))
                .then(Commands.literal("probe").executes(context -> {
                    var player=context.getSource().getPlayerOrException();
                    var view=ServerClientDelivery.subscription(player,System.currentTimeMillis());
                    var packet=new JsonObject();packet.addProperty("kind","menuViewFixture");
                    packet.addProperty("section",view==null?"":view.section());
                    packet.addProperty("id",view==null?"":view.id());
                    ServerClientDelivery.send(player,packet);
                    return 1;
                }))
                .then(Commands.literal("change").executes(context -> {
                    ServerFeatures.invalidate(context.getSource().getServer(),"groups","");
                    return 1;
                })));
    }
}
