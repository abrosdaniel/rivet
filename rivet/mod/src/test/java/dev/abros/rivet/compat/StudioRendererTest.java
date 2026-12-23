package dev.abros.rivet.compat;

import java.net.URL;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioRendererTest {
    @Test void onlyVanillaNeedsGridAdjustment() {
        assertTrue(StudioRenderer.usesVanillaGrid(new ClassLoader(null) {}));
        for (String renderer : new String[] {
            "net/caffeinemc/mods/sodium/client/render/SodiumWorldRenderer.class",
            "me/jellysquid/mods/sodium/client/render/SodiumWorldRenderer.class",
            "org/embeddedt/embeddium/impl/render/EmbeddiumWorldRenderer.class"
        }) {
            var loader = new ClassLoader(null) {
                @Override public URL getResource(String name) {
                    return name.equals(renderer) ? StudioRendererTest.class.getResource("StudioRendererTest.class") : null;
                }
            };
            assertFalse(StudioRenderer.usesVanillaGrid(loader), renderer);
        }
    }
}
