package dev.abros.rivet.server;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStartedEvent;

/** Stable synthetic terrain for comparing client work scheduling without world mutations. */
@EventBusSubscriber(modid = "rivet")
public final class MapFrameFixture {
    @SubscribeEvent public static void started(ServerStartedEvent event) {
        if (!"true".equals(System.getenv("RIVET_MAP_FRAME_SERVER"))) return;
        var server = event.getServer();var source = server.createCommandSourceStack().withSuppressedOutput();
        for (String command : new String[]{"gamerule randomTickSpeed 0", "gamerule doDaylightCycle false",
                "gamerule doWeatherCycle false", "gamerule doMobSpawning false", "gamerule spawnRadius 0", "time set noon", "weather clear"})
            server.getCommands().performPrefixedCommand(source, command);
        var rules = server.getGameRules();
        if (rules.getInt(net.minecraft.world.level.GameRules.RULE_RANDOMTICKING) != 0
                || rules.getInt(net.minecraft.world.level.GameRules.RULE_SPAWN_RADIUS) != 0
                || rules.getBoolean(net.minecraft.world.level.GameRules.RULE_DAYLIGHT)
                || rules.getBoolean(net.minecraft.world.level.GameRules.RULE_WEATHER_CYCLE)
                || rules.getBoolean(net.minecraft.world.level.GameRules.RULE_DOMOBSPAWNING)
                || server.overworld().getDayTime() % 24000 != 6000 || server.overworld().isRaining())
            throw new IllegalStateException("Mixed map fixture world did not become stable");
        System.out.println("RIVET_MAP_FRAME_SERVER_READY");
    }
    private MapFrameFixture() {}
}
