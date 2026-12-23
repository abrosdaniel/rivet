package dev.abros.rivet.compat;

/** Probe without loading client classes during mixin discovery. */
final class StudioRenderer {
    private StudioRenderer(){}
    static boolean usesVanillaGrid(ClassLoader loader){
        return loader.getResource("net/caffeinemc/mods/sodium/client/render/SodiumWorldRenderer.class")==null
            && loader.getResource("me/jellysquid/mods/sodium/client/render/SodiumWorldRenderer.class")==null
            && loader.getResource("org/embeddedt/embeddium/impl/render/EmbeddiumWorldRenderer.class")==null;
    }
}
