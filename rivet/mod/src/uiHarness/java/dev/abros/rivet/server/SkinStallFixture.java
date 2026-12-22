package dev.abros.rivet.server;

import com.mojang.brigadier.arguments.StringArgumentType;
import dev.abros.rivet.core.KeyedSerialExecutor;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.minecraft.commands.Commands;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Isolated fixture: hold one owner's worker until a deliberately slow game tick starts. */
@EventBusSubscriber(modid = "rivet")
public final class SkinStallFixture {
    private static CountDownLatch entered, release;

    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if (!"true".equals(System.getenv("RIVET_SKIN_STALL_FIXTURE"))) return;
        event.getDispatcher().register(Commands.literal("skinStallFixture")
                .then(Commands.argument("operation", StringArgumentType.word()).executes(context -> {
                    var player = context.getSource().getPlayerOrException();
                    try {
                        var field = ServerSkins.class.getDeclaredField("requests");
                        field.setAccessible(true);
                        @SuppressWarnings("unchecked") var requests = (KeyedSerialExecutor<UUID>) field.get(null);
                        switch (StringArgumentType.getString(context, "operation")) {
                            case "ownership" -> {
                                // A real SkinWire begin owns these maps. A late event for
                                // another connection must not cancel the current upload.
                                var before = new java.util.HashMap<String,Object>();
                                for(String name:java.util.List.of("uploads","rates","uploadTimes")){
                                    var entry=ServerSkins.class.getDeclaredField(name);entry.setAccessible(true);
                                    var value=((java.util.Map<?,?>)entry.get(null)).get(player.getUUID());
                                    if(value==null)throw new IllegalStateException("Real upload did not reserve "+name);
                                    before.put(name,value);
                                }
                                var previous = new net.minecraft.server.level.ServerPlayer(player.server,player.serverLevel(),player.getGameProfile(),player.clientInformation());
                                ServerSkins.logout(new net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent(previous));
                                for(var saved:before.entrySet()){
                                    var entry=ServerSkins.class.getDeclaredField(saved.getKey());entry.setAccessible(true);
                                    if(((java.util.Map<?,?>)entry.get(null)).get(player.getUUID())!=saved.getValue())throw new IllegalStateException("Stale logout removed current "+saved.getKey());
                                }
                                ServerSkins.logout(new net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent(player));
                                for(String name:before.keySet()){
                                    var entry=ServerSkins.class.getDeclaredField(name);entry.setAccessible(true);
                                    if(((java.util.Map<?,?>)entry.get(null)).containsKey(player.getUUID()))throw new IllegalStateException("Current logout retained "+name);
                                }
                                player.sendSystemMessage(net.minecraft.network.chat.Component.literal("RIVET_SKIN_OWNERSHIP_OK"));
                                System.out.println("RIVET_SKIN_OWNERSHIP_OK: stale logout preserves actual pending upload; current logout releases capacity");
                            }
                            case "arm" -> {
                                if (release != null) throw new IllegalStateException("Stall already armed");
                                entered = new CountDownLatch(1);
                                release = new CountDownLatch(1);
                                var latch = release;
                                requests.execute(player.getUUID(), () -> {
                                    entered.countDown();
                                    try {
                                        if (!latch.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Stall fixture timeout");
                                    } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                                });
                            }
                            case "stall" -> {
                                if (entered == null || !entered.await(2, TimeUnit.SECONDS)) throw new IllegalStateException("Skin worker did not enter fixture");
                                var lanes = KeyedSerialExecutor.class.getDeclaredField("lanes");
                                lanes.setAccessible(true);
                                synchronized (requests) {
                                    @SuppressWarnings("unchecked") var pending = (java.util.Map<UUID, java.util.ArrayDeque<Runnable>>) lanes.get(requests);
                                    if (pending.get(player.getUUID()) == null || pending.get(player.getUUID()).isEmpty()) {
                                        throw new IllegalStateException("Real skin request was not queued before the slow tick");
                                    }
                                }
                                release.countDown();
                                TimeUnit.MILLISECONDS.sleep(3000);
                                System.out.println("RIVET_SKIN_STALL_SERVER_OK: real request overlapped a three-second game tick");
                            }
                            default -> throw new IllegalArgumentException("Unknown fixture operation");
                        }
                    } catch (Exception failure) {
                        if (release != null) release.countDown();
                        throw new IllegalStateException("Skin stall fixture failed", failure);
                    }
                    return 1;
                })));
    }
}
