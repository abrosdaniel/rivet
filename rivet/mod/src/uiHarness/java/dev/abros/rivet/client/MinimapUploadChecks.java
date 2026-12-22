package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import dev.abros.rivet.core.map.MapLayer;
import net.minecraft.client.renderer.texture.DynamicTexture;

/** Actual colour-worker completion, frame admission, GPU publication and cancellation. */
final class MinimapUploadChecks {
    private static int phase;
    private static long before;
    static boolean tick(JsonObject result) throws Exception {
        if (phase == 0) { start(); phase++; return false; }
        var ready = field(Minimap.class, "prepared");
        if (ready == null) return false;
        var imageMethod = ready.getClass().getDeclaredMethod("image"); imageMethod.setAccessible(true);
        var pixels = (NativeImage) imageMethod.invoke(ready);
        if (phase == 1) {
            long retained = MapDerivedMemory.used();
            set(MapTerrainCache.class, "uploads", 8);
            invoke("uploadPrepared");
            check(field(Minimap.class, "prepared") == ready && field(Minimap.class, "texture") == null,
                    "Minimap uploaded outside the shared frame budget");
            check(MapDerivedMemory.used() == retained, "Deferred upload released pixels before consumption");
            int pixel = pixels.getPixelRGBA(0, 0);
            MapFrameWork.beginFrame();MapTerrainCache.beginFrame(); invoke("uploadPrepared");
            var texture = (DynamicTexture) field(Minimap.class, "texture");
            check(texture != null && texture.getPixels() == pixels && pixels.getPixelRGBA(0, 0) == pixel,
                    "Admitted minimap upload changed its prepared pixels");
            check((int) field(MapTerrainCache.class, "uploads") == 1 && field(Minimap.class, "prepared") == null,
                    "Minimap did not consume exactly one shared upload slot");
            int textureId = texture.getId(); Minimap.reset(); closed(pixels);
            check(!org.lwjgl.opengl.GL11.glIsTexture(textureId), "Minimap reset retained its GPU texture");
            check(MapDerivedMemory.used() == before, "Uploaded minimap memory lease leaked");
            start(); phase++; return false;
        }
        if (phase == 2) {
            MapTerrainCache.relightAll(); invoke("uploadPrepared"); closed(pixels);
            check(field(Minimap.class, "prepared") == null && field(Minimap.class, "texture") == null,
                    "Stale style completion was uploaded");
            check(MapDerivedMemory.used() == before, "Stale minimap completion retained memory");
            start(); phase++; return false;
        }
        Minimap.reset(); closed(pixels);
        check(MapDerivedMemory.used() == before, "Cancelled pending minimap retained memory");
        result.addProperty("minimapUploadBudget", true);
        result.addProperty("minimapPendingReset", true);
        result.addProperty("minimapStaleStyle", true);
        return true;
    }
    private static void start() throws Exception {
        Minimap.reset(); before = MapDerivedMemory.used();
        set(Minimap.class, "textureDimension", "rivet:minimap-upload-fixture");
        set(Minimap.class, "textureBand", MapLayer.SURFACE);
        set(Minimap.class, "textureSide", 64); set(Minimap.class, "pixelStep", 1);
        set(Minimap.class, "textureX", 0); set(Minimap.class, "textureZ", 0);
        invoke("update");
        check((boolean) field(Minimap.class, "composing"), "Minimap composition did not enter its actual worker");
    }
    private static Object field(Class<?> type, String name) throws Exception { var field = type.getDeclaredField(name); field.setAccessible(true); return field.get(null); }
    private static void set(Class<?> type, String name, Object value) throws Exception { var field = type.getDeclaredField(name); field.setAccessible(true); field.set(null, value); }
    private static void invoke(String name) throws Exception { var method = Minimap.class.getDeclaredMethod(name); method.setAccessible(true); method.invoke(null); }
    private static void closed(NativeImage image) { try { image.getPixelRGBA(0, 0); throw new AssertionError("Native minimap pixels were not released"); } catch (IllegalStateException expected) {} }
    private static void check(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
    private MinimapUploadChecks() {}
}
