package dev.abros.rivet.client;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import java.util.function.Consumer;

/** Takes pixel ownership even when allocation, configuration or registration fails. */
final class MapTextureUpload {
    static DynamicTexture install(ResourceLocation id, DynamicTexture previous, NativeImage pixels,
                                  Consumer<DynamicTexture> configure) {
        DynamicTexture texture = previous;
        try {
            if (texture == null) texture = new DynamicTexture(pixels);
            else { texture.setPixels(pixels); texture.upload(); }
            configure.accept(texture);
            if (previous == null) Minecraft.getInstance().getTextureManager().register(id, texture);
            return texture;
        } catch (RuntimeException | Error failure) {
            try { Minecraft.getInstance().getTextureManager().release(id); }
            finally {
                try { if (texture != null) texture.close(); }
                finally { pixels.close(); }
            }
            throw failure;
        }
    }
    private MapTextureUpload() {}
}
