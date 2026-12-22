package dev.abros.rivet.client;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ScreenEvent;
import org.joml.Matrix4f;
import static org.lwjgl.opengl.GL33C.*;

/** Deliberately separate from strict successful-Skia suites: faults cannot count as a renderer pass. */
@EventBusSubscriber(modid="rivet", value=Dist.CLIENT)
public final class UiFallbackHarness {
    private static int step;
    private static long deadline;
    private static FixtureScreen screen;
    private static CompletableFuture<Void> reload;

    @SubscribeEvent public static void render(ScreenEvent.Render.Post event) {
        String fault=System.getenv("RIVET_UI_FALLBACK_TEST");
        if(fault==null||step==3)return;
        var mc=Minecraft.getInstance();
        try {
            if(step==0) {
                if(!(mc.screen instanceof TitleScreen))return;
                if(fault.startsWith("startup-")){
                    int[] before=glState();UiCanvas.rounded(event.getGuiGraphics(),8,8,30,30,0,0xffffffff,false);
                    check(!UiRenderer.available(),"Broken resource did not trigger native fallback");
                    check(java.util.Arrays.equals(before,glState()),"Startup failure leaked GL state");
                }else SkiaUiContracts.verify(event.getGuiGraphics());
                screen=new FixtureScreen(mc.screen);mc.setScreen(screen);
                screen.input.setFocused(true);screen.setFocused(screen.input);
                screen.input.setCursorPosition(3);screen.input.setHighlightPos(7);
                step=1;return;
            }
            if(step==1) {
                var g=event.getGuiGraphics();g.flush();
                int[] before=glState();
                boolean strict="true".equals(System.getenv("RIVET_UI_RENDER_STRICT")),thrown=false;
                try { if(!fault.startsWith("startup-"))failRenderer(fault,g); }
                catch(AssertionError expected) {
                    check(strict&&expected.getMessage().startsWith("Skia UI fallback in strict verification"),"Unexpected assertion");
                    thrown=true;
                }
                check(thrown==strict,"Strict mode accepted a renderer failure");
                check(java.util.Arrays.equals(before,glState()),"Failure leaked GL state");
                check(!UiRenderer.available(),"Renderer still enabled after fault");
                verify(g);
                reload=mc.reloadResourcePacks();deadline=System.currentTimeMillis()+30000;step=2;
                return;
            }
            if(!reload.isDone()) { check(System.currentTimeMillis()<deadline,"Resource reload timed out");return; }
            reload.join();verify(event.getGuiGraphics());
            check(!UiRenderer.available(),"Reload retried the failed native renderer");
            screen.close.onPress();check(mc.screen==screen.parent,"Native fallback cannot close its screen");
            System.out.println("RIVET_UI_FALLBACK_OK fault="+fault+" strict="+System.getenv("RIVET_UI_RENDER_STRICT")+
                " native metrics/pixels, editing/selection, GL state, cleanup and resource reload");
            step=3;mc.stop();
        } catch(Throwable failure) {
            System.out.println("RIVET_UI_FALLBACK_FAILED step="+step+" fault="+fault);
            failure.printStackTrace();step=3;mc.stop();
        }
    }

    private static void failRenderer(String fault,GuiGraphics g) throws ReflectiveOperationException {
        if(fault.equals("draw")) {
            var queue=UiCanvas.class.getDeclaredField("pending");queue.setAccessible(true);
            @SuppressWarnings("unchecked") var pending=(List<UiCanvas.Command>)queue.get(null);
            UiCanvas.scoped(g,()->{
                UiKit.surface(g,8,8,30,30,0xff234567);
                pending.add(new UiCanvas.Command(){
                    public Matrix4f pose(){return new Matrix4f();}
                    public void draw(SkiaUiBackend backend){backend.rounded(4,4,10,10,2,0xffffffff,false);throw new IllegalStateException("Injected command failure after native draw");}
                });
            });
        } else {
            String arch=System.getProperty("os.arch");
            try {
                System.setProperty("os.arch","unsupported-ui-fixture");
                if(fault.equals("metrics")){UiTextMetrics.close();UiFont.get().width("Reloaded metrics");}
                else if(fault.equals("initialize")){UiCanvas.release();UiCanvas.rounded(g,8,8,30,30,0,0xffffffff,false);}
                else throw new IllegalArgumentException("Unknown fallback fixture: "+fault);
            } finally {System.setProperty("os.arch",arch);}
        }
    }

    private static void verify(GuiGraphics g) throws ReflectiveOperationException {
        var mc=Minecraft.getInstance();var nativeFont=mc.font;var ui=UiFont.get();
        for(String text:List.of("oreshek228_ Не в сети","iiiiWWW 3000","abc def ghi")) {
            check(ui.width(text)==nativeFont.width(text),"Fallback text width differs");
            check(ui.plainSubstrByWidth(text,35).equals(nativeFont.plainSubstrByWidth(text,35)),"Fallback clipping differs");
            check(ui.split(Component.literal(text),35).size()==nativeFont.split(Component.literal(text),35).size(),"Fallback wrapping differs");
        }
        check(ui.getSplitter()==nativeFont.getSplitter(),"Fallback cursor/hitbox splitter differs");
        check(screen.input.getValue().equals("Draft preserved"),"Fallback discarded draft input");
        check(screen.input.getCursorPosition()==3&&screen.input.getHighlighted().equals("ft p"),"Fallback reset selection");
        check(screen.input.isFocused()&&screen.getFocused()==screen.input,"Fallback reset focus");
        var backend=UiCanvas.class.getDeclaredField("backend");backend.setAccessible(true);
        check(backend.get(null)==null,"Failed backend was retained");
        var queue=UiCanvas.class.getDeclaredField("pending");queue.setAccessible(true);
        check(((List<?>)queue.get(null)).isEmpty(),"Failed draw commands were retained");
        byte[] vanilla=textPixels(g,false),fallback=textPixels(g,true);
        check(java.util.Arrays.equals(vanilla,fallback),"Fallback pixels differ from native font");
        check(mc.font==nativeFont,"Global Minecraft font changed");
        check(glGetError()==GL_NO_ERROR,"Fallback left an OpenGL error");
    }

    private static byte[] textPixels(GuiGraphics g,boolean rivet) {
        var mc=Minecraft.getInstance();g.fill(8,8,260,28,0xff000000);
        if(rivet)UiCanvas.scoped(g,()->UiCanvas.text(g,UiFont.get(),"Native: oreshek228_ Не в сети",10,10,0xffffffff,false));
        else g.drawString(mc.font,"Native: oreshek228_ Не в сети",10,10,0xffffffff,false);
        g.flush();double scale=mc.getWindow().getGuiScale();int w=(int)(252*scale),h=(int)(20*scale);
        var pixels=org.lwjgl.system.MemoryUtil.memAlloc(w*h*4);
        try{glReadPixels((int)(8*scale),mc.getMainRenderTarget().height-(int)(28*scale),w,h,GL_RGBA,GL_UNSIGNED_BYTE,pixels);byte[] copy=new byte[pixels.remaining()];pixels.get(copy);return copy;}
        finally{org.lwjgl.system.MemoryUtil.memFree(pixels);}
    }

    private static int[] glState(){return new int[]{glGetInteger(GL_CURRENT_PROGRAM),glGetInteger(GL_VERTEX_ARRAY_BINDING),glGetInteger(GL_ACTIVE_TEXTURE),glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),glGetInteger(GL_READ_FRAMEBUFFER_BINDING),glIsEnabled(GL_BLEND)?1:0,glIsEnabled(GL_DEPTH_TEST)?1:0,glIsEnabled(GL_SCISSOR_TEST)?1:0,glIsEnabled(GL_STENCIL_TEST)?1:0};}
    private static void check(boolean value,String message){if(!value)throw new IllegalStateException(message);}

    private static final class FixtureScreen extends Screen implements RivetUiScreen {
        final Screen parent;UiEditBox input;Button close;
        FixtureScreen(Screen parent){super(Component.literal("Fallback fixture"));this.parent=parent;}
        @Override protected void init(){
            // Vanilla rebuilds widgets after a resource reload; the form owns its draft independently of rendering.
            if(input==null)input=UiFields.text(UiFont.get(),30,50,180,20,"Draft","",128,"Draft preserved",v->{});
            addRenderableWidget(input);if(input.isFocused())setFocused(input);
            close=addRenderableWidget(UiActions.button(Component.literal("Close"),UiActions.Tone.NORMAL,"",b->onClose()).bounds(30,80,180,20).build());
        }
        @Override protected void setInitialFocus(){setInitialFocus(input);}
        @Override public void onClose(){minecraft.setScreen(parent);}
    }
}
