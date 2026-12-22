package dev.abros.rivet.client;

import com.mojang.blaze3d.systems.RenderSystem;

/** Shared capability; loading native classes is always a guarded operation, never a class initializer. */
final class UiRenderer {
    private static final UiRenderState state = new UiRenderState(
        "true".equals(System.getenv("RIVET_UI_RENDER_STRICT")),
        UiRenderer::diagnostic);

    private UiRenderer() {}

    static boolean available() { return state.available(); }

    static void fail(String stage, Throwable failure) {
        state.fail(stage, failure, UiRenderer::release);
    }

    static void close() { state.close(UiRenderer::release); }

    private static void diagnostic(String stage,Throwable failure) {
        com.mojang.logging.LogUtils.getLogger().error(
            "Rivet UI renderer unavailable at {}; using Minecraft drawing and text metrics until restart",stage,failure);
        var mc=net.minecraft.client.Minecraft.getInstance();
        mc.execute(()->mc.getToasts().addToast(net.minecraft.client.gui.components.toasts.SystemToast.multiline(
            mc,new net.minecraft.client.gui.components.toasts.SystemToast.SystemToastId(10000),
            Client.tr("ui.renderer_fallback_title"),Client.tr("ui.renderer_fallback"))));
    }

    private static void release() {
        // Metrics can fail before the first framebuffer exists. GPU cleanup belongs to its owner thread.
        if (!RenderSystem.isOnRenderThread()) {
            RenderSystem.recordRenderCall(UiRenderer::release);
            return;
        }
        try {
            UiCanvas.release();
        } finally {
            try { UiTextMetrics.close(); }
            finally { UiTitleLayout.reload(); }
        }
    }
}
