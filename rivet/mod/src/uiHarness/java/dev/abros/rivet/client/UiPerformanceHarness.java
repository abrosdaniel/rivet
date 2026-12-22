package dev.abros.rivet.client;

import com.google.gson.*;
import dev.abros.rivet.core.ChangeSummary;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.*;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.*;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ScreenEvent;

/** Fixed-frame actual screen benchmark, not a synthetic text loop. */
@EventBusSubscriber(modid="rivet",value=Dist.CLIENT)
public final class UiPerformanceHarness {
    private static final String OUTPUT=System.getenv("RIVET_UI_CONSUMER_ADDRESS")==null?System.getenv("RIVET_UI_BENCH_OUTPUT"):null;
    private static final String[] SCENES={"home","players","settings","kit","long-text","hud-preview"};
    private static final String[] COUNTERS={"supportJni","advanceLoads","glyphStrings","batches","commands","glSnapshots","nativeFlushes","skiaDrawNanos"};
    private static final int WARM=120,MEASURE=240;
    private static final com.sun.management.ThreadMXBean THREADS=(com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
    private static final JsonArray RESULTS=new JsonArray();
    private static final long[][] samples=new long[12][MEASURE];
    private static Screen screen;
    private static boolean started,done,rendering;
    private static int scene,frame;
    private static long start,cpuStart,allocationStart,lastStart,interval,deadline;
    private static String glyphPixels;

    @SubscribeEvent(priority=EventPriority.HIGHEST)
    public static void before(ScreenEvent.Render.Pre event){
        if(OUTPUT==null||done||!started||event.getScreen()!=screen)return;
        UiRenderMetrics.reset();
        allocationStart=THREADS.getCurrentThreadAllocatedBytes();cpuStart=THREADS.getCurrentThreadCpuTime();
        start=System.nanoTime();interval=lastStart==0?0:start-lastStart;lastStart=start;rendering=true;
    }

    @SubscribeEvent(priority=EventPriority.LOWEST)
    public static void after(ScreenEvent.Render.Post event){
        if(OUTPUT==null||done)return;
        try{
            var mc=Minecraft.getInstance();
            if(!started){
                if(!(event.getScreen() instanceof TitleScreen))return;
                started=true;THREADS.setThreadAllocatedMemoryEnabled(true);THREADS.setThreadCpuTimeEnabled(true);
                deadline=System.currentTimeMillis()+180000;
                new VisualMatrixHarness.Frame(0,2,false,0).apply();
                UiFontContracts.verify(event.getGuiGraphics());
                glyphPixels=UiTextCacheContracts.sample(event.getGuiGraphics());
                show();return;
            }
            if(System.currentTimeMillis()>deadline)throw new IllegalStateException("UI benchmark deadline");
            if(!rendering||event.getScreen()!=screen)return;
            rendering=false;UiCanvas.flush(event.getGuiGraphics());
            long nanos=System.nanoTime()-start,cpu=THREADS.getCurrentThreadCpuTime()-cpuStart,allocated=THREADS.getCurrentThreadAllocatedBytes()-allocationStart;
            if(frame>=WARM){
                int row=frame-WARM;samples[0][row]=nanos;samples[1][row]=cpu;samples[2][row]=allocated;samples[3][row]=interval;
                long[] counters=UiRenderMetrics.snapshot();for(int i=0;i<counters.length;i++)samples[i+4][row]=counters[i];
            }
            if(++frame==WARM)UiGeometryHarness.verify(screen);
            if(frame<WARM+MEASURE)return;
            var result=new JsonObject();result.addProperty("scene",SCENES[scene]);
            String[] base={"renderWallNanos","renderCpuNanos","renderAllocatedBytes","frameIntervalNanos"};
            for(int i=0;i<samples.length;i++)result.add(i<4?base[i]:COUNTERS[i-4],summary(samples[i]));
            RESULTS.add(result);System.out.println("RIVET_UI_PERFORMANCE_SCENE "+SCENES[scene]);
            if(++scene<SCENES.length){show();return;}
            var report=new JsonObject();report.addProperty("revision",System.getenv("RIVET_UI_BENCH_REVISION"));report.addProperty("inputs",System.getenv("RIVET_UI_BENCH_INPUTS"));
            report.addProperty("warmFrames",WARM);report.addProperty("measuredFrames",MEASURE);report.addProperty("viewport","1280x1024");report.addProperty("guiScale",2);
            report.addProperty("glyphPixelCrc",glyphPixels);report.add("scenes",RESULTS);
            Path path=Path.of(OUTPUT);Files.createDirectories(path.getParent());Files.writeString(path,new GsonBuilder().setPrettyPrinting().create().toJson(report));
            done=true;System.out.println("RIVET_UI_PERFORMANCE_OK scenes="+SCENES.length+" samples="+MEASURE);mc.stop();
        }catch(Throwable failure){done=true;System.out.println("RIVET_UI_PERFORMANCE_FAILED");failure.printStackTrace();Minecraft.getInstance().stop();}
    }

    private static void show(){
        var mc=Minecraft.getInstance();frame=0;lastStart=0;rendering=false;
        switch(scene){
            case 0->{CommunityUiHarness.open("normal");mc.setScreen(new CommunityScreen(null,"home",""));}
            case 1->{CommunityUiHarness.open("normal");FeatureListScreen.open(null,"players");}
            case 2->mc.setScreen(new AccessibilityScreen(null));
            case 3->mc.setScreen(new UiKitShowcaseScreen(null));
            case 4->{var before=new JsonObject();before.addProperty("description","Старый текст");var after=new JsonObject();after.addProperty("description","Очень длинный текст с пробелами ".repeat(150));mc.setScreen(new ChangePreviewScreen(null,ChangeSummary.between(before,after,Map.of("description","Описание")),()->{}));}
            case 5->mc.setScreen(new HudPreviewScreen(null));
            default->throw new IllegalStateException("Unknown scene");
        }
        screen=mc.screen;
    }
    private static JsonObject summary(long[] values){
        long[] copy=values.clone();Arrays.sort(copy);var result=new JsonObject();long sum=0;for(long value:copy)sum+=value;
        result.addProperty("mean",sum/(double)copy.length);result.addProperty("p50",copy[copy.length/2]);result.addProperty("p95",copy[(int)(copy.length*.95)]);result.addProperty("p99",copy[(int)(copy.length*.99)]);result.addProperty("max",copy[copy.length-1]);return result;
    }
}
