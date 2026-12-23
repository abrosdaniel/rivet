package dev.abros.rivet.client;

import java.lang.reflect.Method;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;

/** Studio bypasses ClientChunkCache's packet insertion for distant chunks.
 * Sodium still receives light and forget events via ClientPacketListener. */
final class StudioSodium {
    private record Tracker(Method get, Method add, int blocks) {}
    private static Tracker tracker = resolve();

    private StudioSodium() {}

    private static Tracker resolve() {
        String pkg = "net.caffeinemc.mods.sodium.client.render.chunk.map.";
        try {
            var holder = Class.forName(pkg + "ChunkTrackerHolder", false, StudioSodium.class.getClassLoader());
            var get = holder.getMethod("get", ClientLevel.class);
            var add = get.getReturnType().getMethod("onChunkStatusAdded", int.class, int.class, int.class);
            int blocks = Class.forName(pkg + "ChunkStatus").getField("FLAG_HAS_BLOCK_DATA").getInt(null);
            return new Tracker(get, add, blocks);
        } catch (ClassNotFoundException absent) {
            return null;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unsupported) {
            warn(unsupported);
            return null;
        }
    }

    static void blocksLoaded(ClientLevel level, ChunkPos pos) {
        var api = tracker;
        if (api == null) return;
        try {
            api.add.invoke(api.get.invoke(null, level), pos.x, pos.z, api.blocks);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unsupported) {
            tracker = null;
            warn(unsupported);
        }
    }

    private static void warn(Throwable error) {
        com.mojang.logging.LogUtils.getLogger().warn("Studio cannot notify Sodium of remote chunks", error);
    }
}
