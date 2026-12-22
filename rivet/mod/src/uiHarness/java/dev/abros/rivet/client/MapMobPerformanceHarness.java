package dev.abros.rivet.client;

import com.google.gson.*;
import dev.abros.rivet.core.PerformanceMetrics;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.*;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Actual radar portrait consumer: cold, warm and real five-second expiry in a separate world. */
@EventBusSubscriber(modid="rivet", value=Dist.CLIENT)
public final class MapMobPerformanceHarness {
    private static final String ADDRESS=System.getenv("RIVET_MOB_BENCH_ADDRESS");
    private static final String OUTPUT=System.getenv("RIVET_MOB_BENCH_OUTPUT");
    private static final List<EntityType<?>> TYPES=List.of(EntityType.ALLAY,EntityType.AXOLOTL,
        EntityType.BAT,EntityType.BEE,EntityType.CAMEL,EntityType.CAT,EntityType.DOLPHIN,
        EntityType.FOX,EntityType.FROG,EntityType.GOAT,EntityType.HORSE,EntityType.IRON_GOLEM,
        EntityType.LLAMA,EntityType.PANDA,EntityType.PARROT,EntityType.PIGLIN,
        EntityType.POLAR_BEAR,EntityType.SHULKER,EntityType.SNIFFER,EntityType.TURTLE);
    private static final List<LivingEntity> entities=new ArrayList<>();
    private static final Set<UUID> rendered=new HashSet<>();
    private static final List<Long> frames=new ArrayList<>();
    private static final JsonArray results=new JsonArray();
    private static final com.sun.management.ThreadMXBean threads=
        (com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
    private static boolean connected,done,measuring;
    private static Sheet sheet;
    private static int scene,wave,frame,settle;
    private static long deadline,lastFrame,allocated,expiry;
    private static final boolean MIXED=MapMixedWork.POLICY!=null;
    private static final int WARM=2,MEASURE=8,FRAMES=MIXED?128:32;

    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event){
        if(ADDRESS==null||OUTPUT==null||done)return;
        try{
            var mc=Minecraft.getInstance();
            if(!connected&&mc.screen instanceof TitleScreen){
                connected=true;deadline=System.currentTimeMillis()+150000;
                mc.options.guiScale().set(2);mc.resizeDisplay();
                ConnectScreen.startConnecting(mc.screen,mc,ServerAddress.parseString(ADDRESS),
                    new ServerData("Radar benchmark",ADDRESS,ServerData.Type.OTHER),false,null);
            }
            if(connected&&System.currentTimeMillis()>deadline)throw new IllegalStateException("Radar benchmark timeout");
            if(sheet!=null||!WorldMapClient.ready()||++settle<100)return;
            for(var type:TYPES){var entity=type.create(mc.level);if(!(entity instanceof LivingEntity living))throw new IllegalStateException("Missing fixture entity");living.setPos(mc.player.position());entities.add(living);}
            threads.setThreadAllocatedMemoryEnabled(true);
            if(MIXED)MapMixedWork.checkProfilingDisabled();
            PerformanceMetrics.detailed(true);if(MIXED)MapMixedWork.initialize();sheet=new Sheet();mc.setScreen(sheet);beginWave();
        }catch(Throwable failure){fail(failure);}
    }

    @SubscribeEvent public static void frame(net.neoforged.neoforge.client.event.RenderFrameEvent.Pre event){
        if(!measuring||done)return;
        long now=System.nanoTime();if(lastFrame!=0)frames.add(now-lastFrame);lastFrame=now;
    }

    @SubscribeEvent(priority=net.neoforged.bus.api.EventPriority.LOWEST)
    public static void budgetTick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event){
        if(MIXED&&measuring&&!done)try{MapMixedWork.afterTick();}catch(Throwable failure){fail(failure);}
    }

    private static void beginWave()throws Exception{
        measuring=false;frame=0;expiry=0;rendered.clear();MapMobIcons.clear();if(MIXED)MapMixedWork.begin();
        if(scene==0)beginMeasure();
    }
    private static void beginMeasure(){
        PerformanceMetrics.clear();frames.clear();lastFrame=0;
        allocated=threads.getThreadAllocatedBytes(Thread.currentThread().threadId());measuring=true;
    }
    private static void afterDraw()throws Exception{
        if(MIXED)MapMixedWork.afterDraw(frame+1,rendered.size()==entities.size());
        if(++frame==FRAMES){
            if(rendered.size()!=entities.size())throw new IllegalStateException("Not all radar portraits rendered: "+rendered.size());
            if(scene==1){beginMeasure();return;}
            if(scene==2){expiry=System.nanoTime()+5_100_000_000L;return;}
        }
        if(scene==2&&expiry!=0){
            if(System.nanoTime()<expiry)return;
            expiry=0;frame=FRAMES;beginMeasure();return;
        }
        if(frame<(scene==0?FRAMES:2*FRAMES))return;
        if(wave>=WARM||scene==2)capture();
        measuring=false;
        if(++wave<(scene==2?1:WARM+MEASURE)){beginWave();return;}
        wave=0;
        if(++scene<(MIXED?1:3)){beginWave();return;}
        var mc=Minecraft.getInstance();var output=new JsonObject();
        output.addProperty("java",System.getProperty("java.version"));output.addProperty("os",System.getProperty("os.name"));
        output.addProperty("viewport","1280x1024");output.addProperty("guiScale",mc.options.guiScale().get());
        output.addProperty("fpsLimit",mc.options.framerateLimit().get());output.addProperty("vsync",mc.options.enableVsync().get());
        output.addProperty("framePolicy",MIXED?MapMixedWork.POLICY:"stage-caps");output.addProperty("framesPerWave",FRAMES);
        if(MIXED)output.addProperty("profilingDisabledOutsideMeasurement",true);
        output.addProperty("warmWaves",WARM);output.addProperty("measuredWaves",MEASURE);output.addProperty("portraits",entities.size());
        output.add("waves",results);Files.writeString(Path.of(OUTPUT),new GsonBuilder().setPrettyPrinting().create().toJson(output));
        done=true;MapMobIcons.clear();PerformanceMetrics.detailed(false);if(MIXED){MapFrameWork.endFrame();MapMixedWork.checkProfilingDisabled();}
        System.out.println(MIXED?"RIVET_MAP_FRAME_PERFORMANCE_OK":"RIVET_MOB_PERFORMANCE_OK");mc.stop();
    }
    private static void capture()throws Exception{
        var row=new JsonObject();row.addProperty("scene",List.of("cold","warm","expired").get(scene));row.addProperty("wave",wave);
        row.addProperty("renderAllocatedBytes",threads.getThreadAllocatedBytes(Thread.currentThread().threadId())-allocated);
        row.add("frameInterval",SkinPerformanceHarness.stats(frames));
        var stages=new JsonObject();PerformanceMetrics.snapshot().forEach((name,sample)->{
            if(!name.startsWith(MIXED?"client.map.":"client.map.radar."))return;
            var stage=new JsonObject();stage.addProperty("count",sample.count());stage.addProperty("totalMs",sample.totalNanos()/1e6);stage.addProperty("maxMs",sample.maxNanos()/1e6);stages.add(name,stage);
        });row.add("stages",stages);
        var field=MapMobIcons.class.getDeclaredField("CACHE");field.setAccessible(true);
        var cache=(Map<?,?>)field.get(null);var hashes=new JsonObject();
        for(var entity:entities){
            var icon=cache.get(entity.getUUID());if(icon==null)throw new IllegalStateException("Missing cached portrait");
            var accessor=icon.getClass().getDeclaredMethod("texture");accessor.setAccessible(true);
            var texture=(net.minecraft.client.renderer.texture.DynamicTexture)Minecraft.getInstance().getTextureManager().getTexture((net.minecraft.resources.ResourceLocation)accessor.invoke(icon));
            var image=texture.getPixels();var crc=new java.util.zip.CRC32();
            for(int y=0;y<image.getHeight();y++)for(int x=0;x<image.getWidth();x++){int pixel=image.getPixelRGBA(x,y);for(int shift=0;shift<32;shift+=8)crc.update(pixel>>>shift&255);}
            hashes.addProperty(net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString(),Long.toHexString(crc.getValue()));
        }
        row.add("pixelCrc32",hashes);if(MIXED)row.add("mixed",MapMixedWork.capture());results.add(row);
    }
    private static void fail(Throwable failure){done=true;measuring=false;System.out.println(MIXED?"RIVET_MAP_FRAME_PERFORMANCE_FAILED":"RIVET_MOB_PERFORMANCE_FAILED");failure.printStackTrace();Minecraft.getInstance().stop();}

    private static final class Sheet extends Screen implements RivetUiScreen {
        Sheet(){super(Component.literal("Radar portrait benchmark"));}
        @Override public void render(GuiGraphics g,int mx,int my,float delta){
            if(done)return;
            try{
                g.fill(0,0,width,height,0xff24292e);if(MIXED)MapMixedWork.drawUploads();
                // Expiry is deliberately idle: drawing would refresh the cache before measurement.
                if(expiry==0)for(int i=0;i<entities.size();i++){
                    var mob=entities.get(i);int x=40+i%5*80,y=40+i/5*70;
                    int target=org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_BINDING);
                    float yaw=mob.getYRot(),pitch=mob.getXRot();
                    g.pose().pushPose();try{g.pose().translate(x,y,0);g.pose().scale(3,3,1);if(MapRadar.portrait(g,mob,0,0))rendered.add(mob.getUUID());}finally{g.pose().popPose();}
                    if(target!=org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_BINDING)||yaw!=mob.getYRot()||pitch!=mob.getXRot())throw new IllegalStateException("Radar state changed");
                }
                afterDraw();
            }catch(Throwable failure){fail(failure);}
        }
    }
}
