package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import net.minecraft.client.*;
import net.minecraft.sounds.SoundSource;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

@EventBusSubscriber(modid="rivet",value=Dist.CLIENT)
public final class StudioHarness {
    private static final String mode=System.getenv("RIVET_STUDIO_TEST");
    private static int step;
    private static long deadline,after;
    private static boolean done, denied, rejoin;
    private static long frozen;
    private static NativeLayout.Box initialPanel;
    private static java.util.List<VisualMatrixHarness.Frame> hudFrames;
    private static int hudFrame;
    private static java.util.UUID run;
    private static void connect(Minecraft mc) {
        if(StudioAudio.source(StudioMix.DEFAULT)!=SoundSource.RECORDS ||
            StudioAudio.source(new StudioMix(100,false,true,"",null))!=SoundSource.VOICE)
            throw new AssertionError("Unexpected Studio music or speech channel");
        var address=System.getenv("RIVET_STUDIO_ADDRESS");
        ConnectScreen.startConnecting(new TitleScreen(),mc,ServerAddress.parseString(address),
            new ServerData("Studio",address,ServerData.Type.OTHER),false,null);
    }
    private static boolean checkedShaders;
    // A renderer may collect world geometry before drawing the library's material thumbnails.
    // Completing that batch must still draw the original program, regardless of preview order.
    private static int[] queuedPixels(net.minecraft.client.gui.GuiGraphics g,StudioEffect effect,StudioEffect.Type thumbnail){
        var sample=new StudioEffect.Sample(effect,531,1,0x996aff);
        g.fill(0,0,96,96,0xff808080);g.flush();
        try(var storage=new com.mojang.blaze3d.vertex.ByteBufferBuilder(4096)){
            var pending=net.minecraft.client.renderer.MultiBufferSource.immediate(storage);
            var layer=StudioSkyShader.emit(g.pose().last().pose(),pending,sample,48,48,40);
            if(layer==null)throw new AssertionError("Missing material "+effect.type());
            if(thumbnail!=null){
                var preview=new StudioEffect.Sample(new StudioEffect(thumbnail,85,null),900,1,0x996aff);
                StudioEffects.draw(g,preview,104,0,27,18);
            }
            pending.endBatch(layer);
        }
        return readPixels();
    }
    private static void verifyShaders(net.minecraft.client.gui.GuiGraphics g,StudioEffect pack){
        var aurora=new StudioEffect(StudioEffect.Type.AURORA,85,null);
        var reference=queuedPixels(g,aurora,null);
        for(var effect:java.util.List.of(pack,new StudioEffect(StudioEffect.Type.RIFT,85,null),new StudioEffect(StudioEffect.Type.PULSE,85,null),aurora)){
            var before=queuedPixels(g,effect,null);
            var after=queuedPixels(g,effect,effect==aurora?StudioEffect.Type.RIFT:StudioEffect.Type.AURORA);
            if(effect!=aurora && java.util.Arrays.equals(reference,before))throw new AssertionError("Identical material "+effect.type());
            if(!java.util.Arrays.equals(before,after))throw new AssertionError("Thumbnail replaced queued "+effect.type());
        }
        checkedShaders=true;
        System.out.println("RIVET_STUDIO_SHADER_ISOLATION_OK");
    }
    private static boolean checkedLoops;
    @SubscribeEvent public static void verifyLoops(net.neoforged.neoforge.client.event.ScreenEvent.Render.Pre event){
        if(!"packages".equals(mode) || !(event.getScreen() instanceof StudioWorkbench bench))return;
        if(checkedLoops){
            if(!checkedShaders && step==4 && !bench.preview().cues().isEmpty()){
                var fx=bench.preview().cues().getFirst().effect();
                if(fx!=null && fx.type()==StudioEffect.Type.PACKAGE && StudioTextures.ready(fx.binding().file()))
                    verifyShaders(event.getGuiGraphics(),fx);
            }
            return;
        }
        var g=event.getGuiGraphics();
        for(var type:java.util.List.of(StudioEffect.Type.RIFT,StudioEffect.Type.AURORA,StudioEffect.Type.PULSE,
                StudioEffect.Type.STREAMS,StudioEffect.Type.VORTEX,StudioEffect.Type.HAZE,StudioEffect.Type.DUST,
                StudioEffect.Type.DEBRIS,StudioEffect.Type.LIGHTNING)){
            int[] first=effectPixels(g,type,531);
            int[] middle=effectPixels(g,type,1170);
            int[] end=effectPixels(g,type,531+3377);
            if(!java.util.Arrays.equals(first,end) || java.util.Arrays.equals(first,middle))
                throw new AssertionError("Loop pixels "+type);
        }
        var baseline=effectPixels(g,null,0);
        for(var type:StudioEffect.Type.values())if(type.screenOnly()){
            var pixels=effectPixels(g,type,1330);
            if(java.util.Arrays.equals(pixels,baseline))
                throw new AssertionError("Invisible "+type);
            if(!java.util.Arrays.equals(pixels,effectPixels(g,type,1330+3377)))
                throw new AssertionError("Loop pixels "+type);
        }
        checkedLoops=true;
        System.out.println("STUDIO_EFFECT_LOOP_PIXELS_OK");
    }
    private static int[] effectPixels(net.minecraft.client.gui.GuiGraphics g,StudioEffect.Type type,int ms){
        g.fill(0,0,96,96,0xff808080);
        if(type==null || type.screenOnly()){
            for(int i=0;i<96;i+=8)g.fill(i,0,i+4,96,0xff133ca5);
            g.fill(15,35,65,56,0xffffefb8);
        }
        g.flush();
        if(type!=null){
            var sample=new StudioEffect.Sample(new StudioEffect(type,85,null),ms,1,0x996aff,StudioMotion.Pose.STILL,3377);
            StudioEffects.draw(g,sample,0,0,96,96);g.flush();
        }
        return readPixels();
    }
    private static int[] readPixels(){
        var mc=Minecraft.getInstance();
        int n=(int)(96*mc.getWindow().getGuiScale());
        int[] pixels=new int[n*n];
        try(var image=net.minecraft.client.Screenshot.takeScreenshot(mc.getMainRenderTarget())){
            for(int y=0;y<n;y++)for(int x=0;x<n;x++)pixels[y*n+x]=image.getPixelRGBA(x,y);
        }
        return pixels;
    }
    private static int frame;
    private static java.util.List<VisualMatrixHarness.Frame> frames;
    private static void cameraField(int index,String value){
        var bench=(StudioWorkbench)Minecraft.getInstance().screen;
        var fields=bench.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast)
            .filter(f->f.getX()>bench.width/2).toList();
        if(find(text("camOptions"))==null || find(text("camCreate"))==null || fields.size()<=index)
            throw new AssertionError("Expected docked camera fields and accessible timeline "+fields.size());
        var field=fields.get(index);
        bench.mouseClicked(field.getX()+3,field.getY()+4,0);
        field.setValue(value);
        bench.keyPressed(257,0,0);
    }
    private static void cameraTime(int ms){
        requireClick(text("camOptions"));cameraField(0,Integer.toString(ms));requireClick(text("camOptions"));
    }
    private static void edit(int index,String value) {
        var fields=Minecraft.getInstance().screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast).toList();
        fields.get(index).setValue(value);
    }
    private static void confirm(){
        if(!(Minecraft.getInstance().screen instanceof UiConfirmDialog screen))throw new AssertionError("Confirmation missing");
        var yes=screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
            .filter(b->b.getMessage().getString().equals(Client.text("ui.confirm_0467ae4b")))
            .findFirst().orElseThrow();
        screen.mouseClicked(yes.getX()+3,yes.getY()+3,0);
    }
    private static boolean prepared(String label){
        var action=find(text(label));
        if(action!=null && action.active)return true;
        var prepare=find(text("prepare"));
        if(prepare!=null && prepare.active)requireClick(text("prepare"));
        return false;
    }
    private static void previewMaterial(String label){
        var b=find(label);
        var bench=(StudioWorkbench)Minecraft.getInstance().screen;
        if(b==null || !bench.isMaterial(b))throw new AssertionError("Missing material "+label);
        bench.mouseClicked(b.getX()+5,b.getY()+5,0);
        bench.mouseReleased(b.getX()+5,b.getY()+5,0);
    }
    private static void verifyFacing(StudioEffect fx,int ms){
        if(!StudioSkyShader.follows(fx,ms))throw new AssertionError("Missing world facing at "+ms);
        for(int side:new int[]{1,-1}){
            var v=new net.minecraft.world.phys.Vec3(8*side,3,-15*side);
            var matrix=StudioWorldEffects.matrix(fx,StudioMotion.Pose.STILL,ms,v);
            var normal=new net.minecraft.world.phys.Vec3(matrix.m20(),matrix.m21(),matrix.m22());
            if(normal.dot(v.normalize())<.99999 || matrix.m30()!=v.x || matrix.m31()!=v.y || matrix.m32()!=v.z)
                throw new AssertionError("Facing changed position or used the wrong camera");
        }
    }
    private static void checkEclipse(StudioProject.Scene scene,boolean world){
        var fx=scene.cues().getFirst().effect();
        if(fx.type()!=StudioEffect.Type.PACKAGE || !StudioSkyShader.definition(fx).id().equals("eclipse")
            || (fx.anchor()!=null)!=world)throw new AssertionError("Wrong Eclipse placement "+fx);
    }
    private static void requireClick(String label) {
        if(!click(label))throw new AssertionError("Missing "+label);
    }
    private static final String[] clips={"Туман","Удар","Раскрытие"};
    private static final String montage="Montage "+java.util.UUID.randomUUID().toString().substring(0,6);
    private static int shift;
    private static String imageState(StudioRun.Snapshot active,StudioAsset image){
        return "pass="+active.pass()+" cues="+active.scene().cues().stream().map(c->c.kind().name()).toList()
            +" image="+(image!=null)+" ready="+(image!=null && StudioTextures.ready(image))+" parts="+StudioTextures.parts()
            +" people="+ClientStudio.audience;
    }
    private static int receivedParts;
    private static volatile int streams;
    private static boolean soundAdded;
    private static int fxStep;
    @SubscribeEvent public static void streaming(net.neoforged.neoforge.client.event.sound.PlayStreamingSourceEvent event){
        var id=event.getSound().getLocation();
        if(id.getNamespace().equals("rivet") && id.getPath().startsWith("studio/"))streams++;
    }
    private static void verifySound(int count){
        if(StudioAudio.playing()!=1 || streams!=count)
            throw new AssertionError("Sound channels "+StudioAudio.playing()+", starts "+streams+", expected "+count);
    }
    private static final java.util.List<Long> intervals=new java.util.ArrayList<>();
    private static long previous,begin;
    @SubscribeEvent public static void sample(net.neoforged.neoforge.client.event.RenderFrameEvent.Pre event){
        if(begin==0)return;
        long now=System.nanoTime();
        if(previous!=0)intervals.add(now-previous);
        previous=now;
    }
    private static void startSample(){
        intervals.clear();previous=0;begin=System.currentTimeMillis();
    }
    private static void endSample(String name){
        long end=System.currentTimeMillis();
        var runtime=Runtime.getRuntime();
        long used=runtime.totalMemory()-runtime.freeMemory();
        intervals.sort(null);
        int n=intervals.size();
        if(n<10)throw new AssertionError("Insufficient frames");
        System.out.println("STUDIO_INTERVAL "+name+" "+begin+" "+end+" "+n+" "+intervals.get(n/2)+" "+intervals.get(n*95/100)+" "+used);
        begin=0;
    }
    private static boolean onPad(Minecraft mc,int x){
        return mc.player.distanceToSqr(x+.5,180,.5)<.01 && mc.player.onGround();
    }
    private static void actor(Minecraft mc){
        var active=ClientStudio.active();
        if(mode.equals("performer")){
            if(step==1 && mc.screen==null){System.out.println("STUDIO_GUEST_READY");next(500);}
            if(step==2 && active!=null){
                if(!onPad(mc,8) || active.scene().actorTarget()!=null || ClientStudio.action!=null)
                    throw new AssertionError("Premature move or leaked action");
                next(100);
            }
            if(step==3 && onPad(mc,0)){shot("performer");next(200);}
            if(step==4 && active==null){
                if(!onPad(mc,0))throw new AssertionError("Unexpected second move");
                finish();
            }
            return;
        }
        switch(step){
            case 1 -> {
                if(mc.screen!=null || !ServerMenuClient.supports("studio-actor"))return;
                mc.options.guiScale().set(2);mc.resizeDisplay();
                System.out.println("STUDIO_PADS");next(900);
            }
            case 2 -> {
                if(!onPad(mc,0)){
                    if(System.currentTimeMillis()-after>5000)throw new AssertionError("Pad position "+mc.player.position()+" ground="+mc.player.onGround()+" flying="+mc.player.getAbilities().flying);
                    return;
                }
                mc.getConnection().sendCommand("rivet studio");next(1200);
            }
            case 3 -> {
                if(!click(text("demo")))return;
                requireClick(text("console"));requireClick(text("setStage"));
                requireClick("StudioAuthor · "+text("director")+"   1/2");
                requireClick(text("MONSTER"));
                System.out.println("STUDIO_LEAVE_PAD");next(1700);
            }
            case 4 -> {
                if(!onPad(mc,-8))return;
                requireClick(text("rehearse"));next(1300);
            }
            case 5 -> {
                if(active==null)return;
                if(ClientStudio.action==null || !onPad(mc,-8))throw new AssertionError("Missing action");
                StudioConsole.control("pause");mc.getConnection().sendCommand("rivet studio");next(1000);
            }
            case 6 -> {
                verifyDesk(mc.screen);shot("actor-console");
                requireClick(text("move.AVAILABLE")+" · StudioGuest → 0 180 0");next(700);
            }
            case 7 -> {
                if(!(mc.screen instanceof UiConfirmDialog))throw new AssertionError("No confirmation");
                shot("actor-confirm");
                confirm();
                StudioConsole.move(ClientStudio.action);
                next(1300);
            }
            case 8 -> {
                if(!onPad(mc,-8) || ClientStudio.action==null || ClientStudio.action.status()!=StudioRun.MoveStatus.MOVED)
                    throw new AssertionError("Move failed "+ClientStudio.action);
                shot("actor-moved");StudioConsole.control("stop");next(1200);
            }
            case 9 -> {if(active==null)finish();}
        }
    }
    private static int expectedPass;
    private static void arena(Minecraft mc){
        var active=ClientStudio.active();
        switch(step){
            case 1 -> {
                if(mc.screen!=null || !ServerMenuClient.supports("studio-fx"))return;
                mc.options.guiScale().set(2);mc.resizeDisplay();
                System.out.println("STUDIO_ARENA");next(1700);
            }
            case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1200);}
            case 3 -> {
                if(find(text("new"))==null)return;
                mc.screen.onFilesDrop(java.util.List.of(java.nio.file.Path.of(System.getenv("RIVET_STUDIO_PILOT"))));
                next(2100);
            }
            case 4 -> {
                if(active!=null)throw new AssertionError("Unexpected show");
                requireClick(text("setup"));requireClick(text("export"));next(1200);
            }
            case 5 -> {
                shot("arena-export");requireClick(text("editor"));
                var layout=new StudioDesk(mc.screen.width,mc.screen.height,2,false);
                int xx=layout.pixel(1900,0,18000);
                mc.screen.mouseClicked(xx,layout.ruler+6,0);mc.screen.mouseReleased(xx,layout.ruler+6,0);
                next(2200);
            }
            case 6 -> {verifyDesk(mc.screen);shot("arena-editor");requireClick(text("preview"));next(1400);}
            case 7 -> {
                if(active==null)return;
                if(active.scene().frame(active.position()).effects().size()!=2)throw new AssertionError("Missing world layer");
                shot("arena-play");StudioConsole.control("next");next(2200);
            }
            case 8 -> {
                if(active==null || active.pass()!=1 || active.scene().frame(2200).title().isBlank())throw new AssertionError("No second scene");
                shot("arena-title");next(4300);
            }
            case 9 -> {if(active==null)finish();}
        }
    }
    private static void pilot(Minecraft mc){
        var active=ClientStudio.active();
        switch(step){
            case 1 -> {
                if(mc.screen!=null || !ServerMenuClient.supports("studio-fx"))return;
                mc.options.guiScale().set(2);mc.resizeDisplay();
                mc.getConnection().sendCommand("rivet studio");next(1300);
            }
            case 2 -> {
                if(find(text("new"))==null)return;
                shot("library");
                mc.screen.onFilesDrop(java.util.List.of(java.nio.file.Path.of(System.getenv("RIVET_STUDIO_PILOT"))));
                next(2200);
            }
            case 3 -> {
                if(active!=null)throw new AssertionError("Import started a show");
                verifyDesk(mc.screen);shot("pilot");
                requireClick(text("preview"));next(1300);
            }
            case 4 -> {
                if(active==null || active.pass()!=expectedPass)return;
                if(expectedPass==0)run=active.run();
                if(!run.equals(active.run()))throw new AssertionError("Show replaced");
                if(expectedPass==10 && active.phase()==StudioRun.Phase.WAITING){
                    if(!active.scene().frame(active.position()).title().equals("СПАСИБО ЗА ИГРУ!"))
                        throw new AssertionError("Final frame not held");
                    shot("final-hold");System.out.println("STUDIO_CHAPTER 10");
                    StudioConsole.control("stop");next(1100);return;
                }
                if(expectedPass==7 || expectedPass==10){
                    if(active.position()<4200)return;
                    shot("chapter-"+(expectedPass+1));
                }
                if(expectedPass==10){after=System.currentTimeMillis()+23100;return;}
                System.out.println("STUDIO_CHAPTER "+expectedPass);
                expectedPass++;
                StudioConsole.control("next");after=System.currentTimeMillis()+900;
            }
            case 5 -> {if(active==null)finish();}
        }
    }
    private static boolean movedFx;
    private static void worldFx(Minecraft mc){
        var active=ClientStudio.active();
        if(mode.equals("observer")){
            switch(step){
                case 1 -> {if(mc.screen==null){System.out.println("STUDIO_GUEST_READY");next(300);}}
                case 2 -> {
                    if(active==null || active.phase()!=StudioRun.Phase.PAUSED)return;
                    if(active.scene().frame(active.position()).effects().size()!=2 || active.scene().camera()!=null)
                        throw new AssertionError("Expected two independent world layers without camera");
                    next(500);
                }
                case 3 -> {shot("world-guest");mc.player.setYRot(20);next(650);}
                case 4 -> {shot("world-turn");mc.player.setYRot(180);next(650);}
                case 5 -> {shot("world-away");mc.player.setYRot(0);next(650);}
                case 6 -> {shot("world-return");System.out.println("STUDIO_WALL");next(2000);}
                case 7 -> {
                    if(active==null || !mc.level.getBlockState(new net.minecraft.core.BlockPos(3,182,7)).is(net.minecraft.world.level.block.Blocks.BRICKS))
                        throw new AssertionError("Missing depth-test wall");
                    shot("world-wall");System.out.println("STUDIO_CLEAR_WALL");next(1800);
                }
                case 8 -> {shot("world-clear");next(100);}
                case 9 -> {if(active==null)next(350);}
                case 10 -> {shot("world-stop");next(400);}
                case 11 -> finish();
            }
            return;
        }
        switch(step){
            case 1 -> {
                if(mc.screen!=null || !ServerMenuClient.supports("studio-fx"))return;
                mc.options.guiScale().set(2);mc.resizeDisplay();
                System.out.println("STUDIO_WORLD");next(2000);
            }
            case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1600);}
            case 3 -> {
                if(!click(text("new")))return;
                requireClick(text("cinemaOff"));
                requireClick("FX");requireClick(text("fx.RIFT"));requireClick(text("fxPlacement"));
                edit(0,"0.5");edit(1,"187");edit(2,"16");
                edit(3,"14");edit(4,"13");edit(5,"18");edit(6,"-8");edit(7,"27");
                next(600);
            }
            case 4 -> {
                var screen=(StudioScreen)mc.screen;
                verifyDesk(screen);
                if(!movedFx){
                    shot("world-placement");
                    var before=screen.previewFrame().effects().getLast().effect();
                    int x=screen.width/2,y=screen.height/2;
                    if(!screen.mouseClicked(x,y,0) || !screen.mouseDragged(x+50,y-25,0,50,-25)
                        || !screen.mouseReleased(x+50,y-25,0) || !screen.mouseScrolled(x,y,0,2))
                        throw new AssertionError("Placement controls");
                    var afterMove=screen.previewFrame().effects().getLast().effect();
                    if(afterMove.anchor().equals(before.anchor()) || afterMove.placement().width()<=before.placement().width())
                        throw new AssertionError("Transform unchanged");
                    movedFx=true;after=System.currentTimeMillis()+800;return;
                }
                shot("world-drag");
                screen.onClose();
                requireClick(text("fx.RIFT"));requireClick(text("fxPlacement"));
                if(screen.previewFrame().effects().getLast().effect().placement().width()!=12)
                    throw new AssertionError("Cancelled change leaked");
                edit(0,"0.5");edit(1,"187");edit(2,"16");
                edit(3,"14");edit(4,"13");edit(5,"18");edit(6,"-8");edit(7,"27");
                requireClick(text("applyMix"));requireClick("FX");requireClick(text("fx.RIFT"));
                requireClick(text("fx.STREAMS"));requireClick(text("fxPlacement"));
                edit(0,"-6");edit(1,"186");edit(2,"17");
                edit(3,"9");edit(4,"9");edit(5,"20");edit(6,"0");edit(7,"-10");
                requireClick(text("applyMix"));
                var layout=new StudioDesk(mc.screen.width,mc.screen.height,2,false);
                int xx=layout.pixel(1900,0,6000);
                mc.screen.mouseClicked(xx,layout.ruler+6,0);mc.screen.mouseReleased(xx,layout.ruler+6,0);
                next(2000);
            }
            case 5 -> {
                verifyDesk(mc.screen);shot("world-editor");
                requireClick(text("console"));requireClick("StudioAuthor · "+text("director")+"   1/2");
                requireClick(text("PARTICIPANT"));requireClick(text("rehearse"));next(800);
            }
            case 6 -> {
                if(active==null)return;
                var layers=active.scene().frame(active.position()).effects();
                if(layers.size()!=2 || layers.getFirst().effect().placement().roll()!=27
                    || layers.getFirst().effect().anchor().y()!=187 || layers.getLast().effect().anchor().x()!=-6)throw new AssertionError("Lost placements "+layers);
                StudioConsole.control("pause");next(600);
            }
            case 7 -> {shot("world-author");next(7900);}
            case 8 -> {StudioConsole.control("stop");next(1500);}
            case 9 -> finish();
        }
    }
    private static void projectAction(String label,String action){
        var screen=Minecraft.getInstance().screen;
        var project=java.util.Objects.requireNonNull(find(label));
        var button=screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
            .filter(b->b.getY()==project.getY() && b.getX()>project.getX() && b.getMessage().getString().equals(action))
            .findFirst().orElseThrow();
        button.onPress();
    }
    private static void rotateLayer(StudioWorkbench bench){
        var box=bench.overlayBox();
        if(box==null)throw new AssertionError("Missing selected layer bounds");
        var grip=StudioOverlayBox.Grip.ROTATE;
        int x=box.x(grip),y=box.y(grip);
        // Tall layers can place the rotation grip on the right. Turn 45° from its actual position.
        double target=Math.atan2(y-box.cy(),x-box.cx())+Math.PI/4;
        double tx=box.cx()+35*Math.cos(target),ty=box.cy()+35*Math.sin(target);
        bench.mouseClicked(x,y,0);
        bench.mouseDragged(tx,ty,0,tx-x,ty-y);
        bench.mouseReleased(tx,ty,0);
        var rotated=bench.overlayBox();
        if(rotated==null)throw new AssertionError("Lost layer after rotation");
        double turn=Math.atan2(rotated.sin(),rotated.cos())-Math.atan2(box.sin(),box.cos());
        if(Math.abs(Math.IEEEremainder(turn-Math.PI/4,2*Math.PI))>.003)
            throw new AssertionError("Expected 45 degree rotation, got "+Math.toDegrees(turn));
    }
    private static void dragAt(StudioWorkbench bench,int x,int y,int end){
        bench.mouseClicked(x,y,0);
        bench.mouseDragged(end,y,0,end-x,0);
        bench.mouseReleased(end,y,0);
    }
    private static void library(Minecraft mc){
        switch(step){
            case 1 -> {
                if(mc.screen!=null || !ServerMenuClient.supports("studio-archive"))return;
                mc.options.guiScale().set(2);mc.resizeDisplay();next(800);
            }
            case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1200);}
            case 3 -> {
                if(find(text("fx.RIFT"))==null)return;
                var bench=(StudioWorkbench)mc.screen;
                edit(0,text("fx.VIGNETTE"));requireClick(text("fx.VIGNETTE"));
                var q=bench.preview().cues().getFirst();
                if(q.effect().type()!=StudioEffect.Type.VIGNETTE || q.effect().anchor()!=null)
                    throw new AssertionError("Expected screen vignette");
                int y=bench.height-bench.height/3+88;
                int left=bench.pixel(q.start()),right=bench.pixel(q.start()+q.duration());
                dragAt(bench,right-2,y+10,left+(right-left)/2);
                var trimmed=bench.preview().cues().getFirst();
                if(trimmed.duration()>=q.duration())throw new AssertionError("Trim did not shorten clip");
                int end=bench.pixel(trimmed.start()+trimmed.duration());
                int out=Math.min(end-2,bench.pixel(trimmed.start()+trimmed.duration()-trimmed.transitions().out().ms()));
                dragAt(bench,out,y+2,out-11);
                var faded=bench.preview().cues().getFirst();
                if(faded.transitions().out().ms()<=trimmed.transitions().out().ms())throw new AssertionError("Trimmed exit handle");
                dragAt(bench,left+2,y+2,left+12);
                var both=bench.preview().cues().getFirst();
                if(both.transitions().in().ms()<=faded.transitions().in().ms() || both.duration()!=trimmed.duration())
                    throw new AssertionError("Trimmed entrance handle");
                for(int i=0;i<4;i++)requireClick(text("undo"));
                if(!bench.preview().cues().isEmpty())throw new AssertionError("Trim undo");
                System.out.println("RIVET_TRIM_HANDLES_OK");
                edit(0,"");
                edit(1,montage);requireClick(text("acceptEdit"));
                var editor=mc.screen;
                editor.onClose();
                if(mc.screen!=editor)throw new AssertionError("Closed before save acknowledgement");
                next(500);
            }
            case 4 -> {if(mc.screen==null){mc.getConnection().sendCommand("rivet studio");next(900);}}
            case 5 -> {if(click(text("library")))next(500);}
            case 6 -> {
                if(find(montage)==null)return;
                shot("library-active");projectAction(montage,text("delete"));
                if(!(mc.screen instanceof UiConfirmDialog dialog))throw new AssertionError("Active delete without confirmation");
                dialog.onClose();
                if(find(montage)==null)throw new AssertionError("Cancel lost active project");
                requireClick(montage);step=60;after=System.currentTimeMillis()+800;
            }
            case 60 -> {
                if(!montage.equals(((StudioWorkbench)mc.screen).preview().name()))return;
                // Seed a legacy archive without exposing archive creation in the new UI.
                var action=new com.google.gson.JsonObject();
                action.addProperty("action","studio");action.addProperty("sequence",true);
                action.addProperty("request",java.util.UUID.randomUUID().toString());
                action.addProperty("op","archive");action.addProperty("revision",1);
                action.addProperty("id",((StudioWorkbench)mc.screen).preview().id().toString());
                ServerMenuClient.request(action);step=7;after=System.currentTimeMillis()+1200;
            }
            case 7 -> {
                requireClick(text("library"));step=70;after=System.currentTimeMillis()+500;
            }
            case 70 -> {
                if(find(montage)!=null || !click(text("archived")))return;
                step=8;after=System.currentTimeMillis()+600;
            }
            case 8 -> {
                if(find(montage)==null)return;
                shot("library-archived");requireClick(montage);confirm();next(800);
            }
            case 9 -> {if(find(montage)==null){requireClick(text("activeProjects"));next(600);}}
            case 10 -> {if(click(montage))next(600);}
            case 11 -> {
                var scene=((StudioWorkbench)mc.screen).preview();
                if(!montage.equals(scene.name()))throw new AssertionError("Wrong restore");
                // An independent library action makes this editor's revision stale.
                var action=new com.google.gson.JsonObject();
                action.addProperty("action","studio");action.addProperty("sequence",true);
                action.addProperty("request",java.util.UUID.randomUUID().toString());
                action.addProperty("op","archive");action.addProperty("revision",3);
                action.addProperty("id",scene.id().toString());
                ServerMenuClient.request(action);next(1200);
            }
            case 12 -> {
                edit(1,montage+" draft");requireClick(text("acceptEdit"));requireClick(text("library"));
                step=30;after=System.currentTimeMillis()+500;
            }
            case 30 -> {
                if(!(mc.screen instanceof UiContextPopup))return;
                if(find(text("retry"))==null || find(text("export"))==null)throw new AssertionError("Missing recovery options");
                try{
                    var drafts=new StudioDrafts(mc.gameDirectory.toPath(),"server:"+mc.getCurrentServer().ip,mc.player.getUUID()).list();
                    if(drafts.stream().noneMatch(d->d.name().equals(montage+" draft") && d.revision()>0))
                        throw new AssertionError("Private recovery draft missing");
                }catch(java.io.IOException ex){throw new AssertionError(ex);}
                System.out.println("RIVET_PRIVATE_RECOVERY_OK");
                shot("library-recovery");requireClick(text("discard"));confirm();
                step=13;after=System.currentTimeMillis()+800;
            }
            case 13 -> {if(find(montage)==null){requireClick(text("archived"));next(600);}}
            case 14 -> {
                projectAction(montage,text("delete"));
                if(!(mc.screen instanceof UiConfirmDialog dialog))throw new AssertionError("Missing delete confirmation");
                dialog.onClose();
                projectAction(montage,text("delete"));
                var confirm=mc.screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .filter(b->b.getMessage().getString().equals(Client.text("ui.confirm_deletion_e0971a72")))
                    .findFirst().orElseThrow();
                confirm.onPress();next(800);
            }
            case 15 -> {if(find(montage)==null){requireClick(text("activeProjects"));next(600);}}
            case 16 -> {
                if(find(montage)!=null || find(text("archived"))!=null)throw new AssertionError("Archive deletion failed");
                requireClick(text("new"));next(500);
            }
            case 17 -> {
                edit(1,montage+" text");requireClick(text("acceptEdit"));
                requireClick(text("effects"));requireClick(text("titles"));requireClick(text("textClip"));
                requireClick(text("editText"));
                var box=mc.screen.children().stream().filter(MultiLineEditBox.class::isInstance)
                    .map(MultiLineEditBox.class::cast).findFirst().orElseThrow();
                box.setValue("Hello");
                var model=((dev.abros.rivet.mixin.StudioTextSelection)box).rivet$textField();
                model.seekCursor(Whence.END,0);model.insertText("\nМир");
                model.seekCursor(Whence.ABSOLUTE,6);model.setSelecting(true);model.seekCursor(Whence.END,0);model.setSelecting(false);
                requireClick("B");requireClick("I");
                var sliders=mc.screen.children().stream().filter(UiColorSlider.class::isInstance)
                    .map(UiColorSlider.class::cast).toList();
                if(sliders.size()!=3)throw new AssertionError("Missing color picker");
                var hue=sliders.getFirst();
                mc.screen.mouseClicked(hue.getX()+hue.getWidth()/2,hue.getY()+9,0);
                mc.screen.mouseReleased(hue.getX()+hue.getWidth()/2,hue.getY()+9,0);
                if(!model.getSelectedText().equals("Мир"))throw new AssertionError("Color picker lost selection");
                edit(0,"#ff2244");requireClick(text("color"));
                next(500);
            }
            case 18 -> {
                verifyDesk(mc.screen);shot("styled-text");
                mc.options.guiScale().set(1);mc.resizeDisplay();step=81;after=System.currentTimeMillis()+450;
            }
            case 81 -> {
                verifyDesk(mc.screen);shot("styled-text-large");
                mc.options.guiScale().set(3);UiPalette.preview(UiPalette.names().indexOf("Sky Light"));
                mc.resizeDisplay();step=82;after=System.currentTimeMillis()+450;
            }
            case 82 -> {
                verifyDesk(mc.screen);shot("styled-text-light");
                var box=mc.screen.children().stream().filter(MultiLineEditBox.class::isInstance)
                    .map(MultiLineEditBox.class::cast).findFirst().orElseThrow();
                var field=((dev.abros.rivet.mixin.StudioTextSelection)box).rivet$textField();
                if(!"Мир".equals(field.getSelectedText()))throw new AssertionError("Lost formatted selection on resize");
                UiPalette.reload();mc.options.guiScale().set(2);mc.resizeDisplay();step=83;after=System.currentTimeMillis()+500;
            }
            case 83 -> {
                step=18;
                String credits=System.getenv().getOrDefault("RIVET_TEST_CREDITS","Начало\n\n"+"Участник\n".repeat(43)+"Финал");
                for(int h:new int[]{240,360,540,1080}){
                    var layout=StudioFrame.layout(new StudioText(credits,null),h*16/9,h);
                    var shown=new StringBuilder();
                    for(var line:layout.lines())line.accept((i,style,point)->{shown.appendCodePoint(point);return true;});
                    if(!shown.toString().replaceAll("\\s","").equals(credits.replaceAll("\\s","")) ||
                        layout.lines().size()<credits.lines().count() || layout.height()>h || layout.width()>h*16/9)
                        throw new AssertionError("Truncated credits at "+h+" lines="+layout.lines().size());
                }
                System.out.println("RIVET_CREDITS_OK "+credits.lines().count());
                requireClick(text("acceptEdit"));
                var bench=(StudioWorkbench)mc.screen;
                var q=bench.preview().cues().getFirst();
                if(!"Hello\nМир".equals(q.text()) || q.styles()==null || q.styles().size()!=1 ||
                    q.styles().getFirst().from()!=6 || !q.styles().getFirst().style().bold() ||
                    !q.styles().getFirst().style().italic() || q.styles().getFirst().style().color()!=0xff2244)
                    throw new AssertionError("Rich text selection "+q);
                var box=bench.overlayBox();
                bench.mouseClicked(box.cx(),box.cy(),0);bench.mouseDragged(box.cx()+17,box.cy()+13,0,17,13);
                bench.mouseReleased(box.cx()+17,box.cy()+13,0);
                var before=bench.preview().cues().getFirst().animation();
                if(before.keys().size()!=2)throw new AssertionError("Position keys");
                int deck=bench.height-bench.height/3,ky=deck+88+16,kx=bench.pixel(q.start()+before.keys().getFirst().ms()-q.sourceOffset());
                bench.mouseClicked(kx+13,deck+38,0);bench.mouseReleased(kx+13,deck+38,0);
                bench.mouseClicked(kx,ky,0);bench.mouseDragged(kx+1,ky,0,1,0);bench.mouseReleased(kx+1,ky,0);
                if(!before.equals(bench.preview().cues().getFirst().animation()))throw new AssertionError("Click moved a key");
                box=bench.overlayBox();
                bench.mouseScrolled(box.cx()-100,box.cy(),0,1);
                bench.mouseClicked(box.cx(),box.cy(),0);bench.mouseDragged(box.cx()+10,box.cy()-10,0,10,-10);
                bench.mouseReleased(box.cx()+10,box.cy()-10,0);
                var edited=bench.preview().cues().getFirst().animation();
                if(edited.keys().size()!=2 || edited.equals(before) || edited.keys().stream().anyMatch(k->k.ms()!=before.keys().getFirst().ms()))
                    throw new AssertionError("Wrong text key "+edited);
                bench.mouseClicked(kx,ky,0);bench.mouseDragged(kx+9,ky,0,9,0);bench.mouseReleased(kx+9,ky,0);
                var moved=bench.preview().cues().getFirst().animation().keys();
                if(moved.size()!=2 || moved.getFirst().ms()<=before.keys().getFirst().ms() || moved.getFirst().ms()!=moved.getLast().ms())
                    throw new AssertionError("Split position "+moved);
                box=bench.overlayBox();
                bench.mouseScrolled(box.cx(),box.cy(),0,1);
                var scaled=bench.preview().cues().getFirst().animation();
                if(scaled.keys().size()!=3 || scaled.value(StudioMotion.Channel.SCALE,moved.getFirst().ms())!=105)
                    throw new AssertionError("Wheel scale "+scaled);
                for(var handle:java.util.List.of(StudioOverlayBox.Grip.RIGHT,StudioOverlayBox.Grip.BOTTOM,StudioOverlayBox.Grip.SE)){
                    box=bench.overlayBox();
                    int x=box.x(handle),y=box.y(handle),dx=handle.x*6,dy=handle.y*6;
                    bench.mouseClicked(x,y,0);
                    bench.mouseDragged(x+dx,y+dy,0,dx,dy);
                    bench.mouseReleased(x+dx,y+dy,0);
                    var nextMotion=bench.preview().cues().getFirst().animation();
                    if(nextMotion.value(handle.channel(),moved.getFirst().ms())<=scaled.value(handle.channel(),moved.getFirst().ms())
                       || nextMotion.keys().stream().anyMatch(k->k.ms()!=moved.getFirst().ms()))
                        throw new AssertionError("Failed resize "+handle+" "+nextMotion);
                    scaled=nextMotion;
                }
                rotateLayer(bench);
                box=bench.overlayBox();
                bench.mouseClicked(box.cx(),box.cy(),0);
                bench.mouseDragged(box.cx()-26,box.cy()-2,0,-26,-2);
                bench.mouseReleased(box.cx()-26,box.cy()-2,0);
                var centered=bench.preview().cues().getFirst().animation();
                for(var axis:java.util.List.of(StudioMotion.Channel.X,StudioMotion.Channel.Y))
                    if(Math.abs(centered.value(axis,moved.getFirst().ms()))>.0001)throw new AssertionError("Snap "+axis);
                var keyed=bench.preview().cues().getFirst();
                var times=StudioKeyframe.times(keyed);
                if(times.size()!=1)throw new AssertionError("Multiple markers at one time");
                int handle=bench.pixel(keyed.start()+times.first()-keyed.sourceOffset());
                bench.mouseClicked(handle,ky,0);bench.mouseDragged(handle+8,ky,0,8,0);bench.mouseReleased(handle+8,ky,0);
                var shifted=bench.preview().cues().getFirst();
                var shiftedTimes=StudioKeyframe.times(shifted);
                if(shiftedTimes.size()!=1 || shiftedTimes.first()<=times.first() ||
                    StudioKeyframe.at(shifted,shiftedTimes.first()).motion().size()!=6)
                    throw new AssertionError("Split transform keyframe");
                System.out.println("RIVET_SINGLE_KEYFRAME_OK");
                next(1700);
            }
            case 19 -> {shot("text-position");requireClick(text("library"));next(800);}
            case 20 -> {
                if(find(montage+" text")==null)return;
                requireClick(montage+" text");next(800);
            }
            case 21 -> {
                var bench=(StudioWorkbench)mc.screen;
                var q=bench.preview().cues().getFirst();
                if(q.styles()==null || q.styles().getFirst().style().color()!=0xff2244 || q.animation().keys().size()!=6)
                    throw new AssertionError("Styled text did not survive reopen");
                edit(0,"OverlayCheck.png");step=84;after=System.currentTimeMillis()+300;
            }
            case 84 -> {
                if(click("OverlayCheck.png")){step=85;after=System.currentTimeMillis()+600;}
            }
            case 85 -> {
                var bench=(StudioWorkbench)mc.screen;
                if(bench.preview().cues().stream().noneMatch(q->q.image()!=null))return;
                rotateLayer(bench);
                edit(0,"OverlayPulse");step=86;after=System.currentTimeMillis()+400;
            }
            case 86 -> {
                if(click("OverlayPulse")){step=87;after=System.currentTimeMillis()+600;}
            }
            case 87 -> {
                var bench=(StudioWorkbench)mc.screen;
                if(bench.preview().cues().stream().noneMatch(q->q.effect()!=null && q.effect().anchor()==null))return;
                rotateLayer(bench);
                System.out.println("RIVET_SCREEN_TRANSFORMS_OK");
                requireClick(text("library"));step=22;after=System.currentTimeMillis()+900;
            }
            case 22 -> {
                if(find(montage+" text")==null)return;
                projectAction(montage+" text",text("delete"));
                mc.screen.children().stream().filter(Button.class::isInstance).map(Button.class::cast)
                    .filter(b->b.getMessage().getString().equals(Client.text("ui.confirm_deletion_e0971a72")))
                    .findFirst().orElseThrow().onPress();next(800);
            }
            case 23 -> {
                if(find(montage+" text")!=null)return;
                requireClick(text("library"));next(800);
            }
            case 24 -> {
                if(find(montage+" text")!=null || find(text("archived"))!=null)throw new AssertionError("Active project retained");
                System.out.println("STUDIO_TEXT_DELETE_OK");
                var path=mc.gameDirectory.toPath().resolve("StudioImport.wav");
                try(var in=dev.abros.rivet.core.StudioAsset.class.getResourceAsStream("/rivet/studio/chime-v1.wav")){
                    java.nio.file.Files.copy(in,path,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }catch(Exception e){throw new AssertionError(e);}
                mc.screen.onFilesDrop(java.util.List.of(path));next(500);
            }
            case 25 -> {
                if(mc.screen instanceof UiConfirmDialog){shot("upload-media");confirm();next(600);}
            }
            case 26 -> {
                var b=find("StudioImport.wav");
                if(b==null)return;
                var bench=(StudioWorkbench)mc.screen;
                bench.mouseClicked(b.getX()+5,b.getY()+5,0);bench.mouseReleased(b.getX()+5,b.getY()+5,0);
                next(500);
            }
            case 27 -> {
                var bench=(StudioWorkbench)mc.screen;
                if(!bench.samplePlaying())return;
                if(!bench.preview().cues().isEmpty())throw new AssertionError("Preview changed project");
                shot("library-sound");
                bench.keyPressed(org.lwjgl.glfw.GLFW.GLFW_KEY_SPACE,0,0);
                if(bench.samplePlaying())throw new AssertionError("Sample still playing");
                bench.keyPressed(org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE,0,0);
                requireClick(text("assetMenu"));requireClick(text("makeShape"));edit(0,"StudioStar");
                next(600);
            }
            case 28 -> {
                shot("library-drawing");requireClick(text("saveComposition"));next(800);
            }
            case 29 -> {
                edit(0,"StudioStar");
                if(find("StudioStar")==null)return;
                requireClick("StudioStar");step=31;after=System.currentTimeMillis()+800;
            }
            case 31 -> {
                var cues=((StudioWorkbench)mc.screen).preview().cues();
                if(cues.isEmpty())return;
                if(cues.size()!=1 || cues.getFirst().effect().shape()==null)throw new AssertionError("Shape insert");
                var item=find("StudioStar");
                if(item==null)throw new AssertionError("Server material hidden");
                mc.screen.mouseClicked(item.getX()+5,item.getY()+5,1);
                requireClick(text("favorite"));
                requireClick(text("assetMenu"));requireClick(text("favorites"));
                if(find("StudioStar")==null)throw new AssertionError("Missing favorite");
                requireClick(text("assetMenu"));requireClick(text("asTiles"));
                var tile=find("StudioStar");
                mc.screen.mouseClicked(tile.getX()+5,tile.getY()+5,0);
                mc.screen.mouseReleased(tile.getX()+5,tile.getY()+5,0);
                next(750);
            }
            case 32 -> {
                var bench=(StudioWorkbench)mc.screen;
                if(!bench.samplePlaying())return;
                shot("library-tiles");
                if(bench.preview().cues().size()!=1)throw new AssertionError("Preview changed timeline");
                bench.keyPressed(org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE,0,0);
                var tile=find("StudioStar");
                bench.mouseClicked(tile.getX()+5,tile.getY()+5,1);
                requireClick(text("tags"));edit(0,"festival");requireClick(text("acceptEdit"));edit(0,"festival");
                if(find("StudioStar")==null)throw new AssertionError("Tag search");
                System.out.println("STUDIO_MATERIALS_OK");finish();
            }
        }
    }
    private static void benchmark(Minecraft mc){
        var active=ClientStudio.active();
        switch(step){
            case 1 -> {
                if(mc.screen!=null || !ServerMenuClient.supports("studio-fx"))return;
                mc.options.guiScale().set(2);mc.resizeDisplay();next(5000);
            }
            case 2 -> {startSample();next(3500);}
            case 3 -> {endSample("before");shot("before");mc.getConnection().sendCommand("rivet studio");next(1300);}
            case 4 -> {
                if(find(text("fx.RIFT"))==null)return;
                edit(2,"8000");requireClick(text("acceptEdit"));
                requireClick(text("fx.RIFT"));next(1700);
            }
            case 5 -> {requireClick(text("onlyMe"));next(700);}
            case 6 -> {
                if(active==null || active.position()<1100)return;
                if(active.scene().frame(2000).effect().effect().anchor()==null)throw new AssertionError("Unbound effect");
                startSample();next(3500);
            }
            case 7 -> {
                endSample("during");
                if(active==null)throw new AssertionError("Effect ended early");
                if(active.scene().length()!=8000)throw new AssertionError("Unexpected benchmark duration");
                shot("during");next(active.scene().length()-active.position()+1000L);
            }
            case 8 -> {
                if(active!=null || mc.screen!=null)throw new AssertionError("Incomplete cleanup");
                startSample();next(3500);
            }
            case 9 -> {endSample("after");shot("after");next(500);}
            case 10 -> finish();
        }
    }
    private static void media(Minecraft mc){
        var active=ClientStudio.active();
        if(mode.equals("viewer")){
            if(step==1 && mc.screen==null && ServerMenuClient.supports("studio-images")){
                System.out.println("STUDIO_GUEST_READY");next(300);
            }
            if(step==2 && active!=null && active.position()>2300){
                var image=active.scene().frame(1800).image();
                if(image==null || !StudioTextures.ready(image))throw new AssertionError("Missing viewer image "+imageState(active,image));
                run=active.run();receivedParts=StudioTextures.parts();
                if(receivedParts<2)throw new AssertionError("Expected multipart image");
                if(!active.scene().frame(2600).caption().equals("Проверка звука"))throw new AssertionError("Subtitle");
                var effect=active.scene().frame(2600).effect();
                if(effect==null || effect.effect().size()!=86 || effect.effect().type()!=StudioEffect.Type.RIFT)
                    throw new AssertionError("Effect did not reach viewer");
                verifySound(1);shot("media-viewer");next(300);
            }
            if(step==3 && active!=null && !run.equals(active.run()) && active.position()>2300){
                if(receivedParts!=StudioTextures.parts() || !StudioTextures.ready(active.scene().frame(1800).image()))
                    throw new AssertionError("Cache miss on replay");
                verifySound(2);shot("media-replay");next(300);
            }
            if(step==4 && active!=null && active.phase()==StudioRun.Phase.PAUSED){
                run=active.run();frozen=active.position();mc.level.disconnect();mc.disconnect();
                rejoin=true;next(900);return;
            }
            if(step==5 && active!=null){
                if(!run.equals(active.run()) || active.position()!=frozen || active.phase()!=StudioRun.Phase.PAUSED
                    || !ClientStudio.imageOnScreen() || StudioTextures.parts()!=0)
                    throw new AssertionError("Image not restored on rejoin");
                next(500);
            }
            if(step==6){if(StudioAudio.playing()!=0 || streams!=2)throw new AssertionError("Paused sound restarted");shot("media-rejoin");next(300);}
            if(step==7 && active==null)finish();
            return;
        }
        switch(step){
            case 1 -> {if(mc.screen==null && ServerMenuClient.supports("studio-images")){
                mc.options.guiScale().set(2);mc.resizeDisplay();
                mc.getConnection().sendCommand("rivet studio");next(1400);
            }}
            case 2 -> {
                if(!(mc.screen instanceof StudioScreen screen) || screen.listing() || !click(text("demo")))return;
                requireClick(text("setup"));edit(0,"Studio PNG");edit(5,"Тестовый сигнал");
                requireClick(text("editor"));next(1700);
            }
            case 3 -> {requireClick(text("media"));next(800);}
            case 4 -> {if(click("signal.png"))next(2000);}
            case 5 -> {
                if(find(text("setup"))==null)return;
                if(!soundAdded){
                    requireClick(text("media"));soundAdded=true;after=System.currentTimeMillis()+900;return;
                }
                requireClick(text("mixer"));edit(0,"75");edit(1,"Проверка звука");
                requireClick(text("music"));
                requireClick(text("applyMix"));
                var layout=new StudioDesk(mc.screen.width,mc.screen.height,3,false);
                int xx=layout.pixel(1900,0,6000);
                mc.screen.mouseClicked(xx,layout.ruler+6,0);mc.screen.mouseReleased(xx,layout.ruler+6,0);
                next(9200);
            }
            case 6 -> {
                if(fxStep==0){
                    shot("media-editor");
                    var layout=new StudioDesk(mc.screen.width,mc.screen.height,3,false);
                    mc.screen.mouseClicked(layout.scaleX,layout.ruler+6,0);
                    mc.screen.mouseReleased(layout.scaleX,layout.ruler+6,0);
                    requireClick("FX");requireClick(text("fx.RIFT"));
                    fxStep++;after=System.currentTimeMillis()+500;return;
                }
                if(fxStep==1){
                    verifyDesk(mc.screen);shot("fx-picker");
                    requireClick(text("fx.STREAMS"));requireClick(text("fxWorld"));edit(0,"86");requireClick(text("applyMix"));
                    var layout=new StudioDesk(mc.screen.width,mc.screen.height,4,false);
                    int xx=layout.pixel(1900,0,6000);
                    mc.screen.mouseClicked(xx,layout.ruler+6,0);mc.screen.mouseReleased(xx,layout.ruler+6,0);
                    fxStep++;after=System.currentTimeMillis()+1700;return;
                }
                if(fxStep==2){
                    verifyDesk(mc.screen);shot("fx-streams");requireClick(text("fx.STREAMS"));
                    requireClick(text("fx.RIFT"));requireClick(text("applyMix"));
                    fxStep++;after=System.currentTimeMillis()+1800;return;
                }
                shot("fx-editor");requireClick(text("console"));
                requireClick("StudioAuthor · "+text("director")+"   1/2");
                requireClick(text("PARTICIPANT"));requireClick(text("rehearse"));next(1500);
            }
            case 7,9 -> {
                if(active==null || active.position()<3400)return;
                var image=active.scene().frame(1900).image();
                if(image==null || !StudioTextures.ready(image) || ClientStudio.audience!=2)
                    throw new AssertionError("Director image "+imageState(active,image));
                verifySound(step==7?1:2);
                if(step==7){
                    shot("media-author");
                    StudioConsole.control("stop");next(1000);
                }else {
                    StudioConsole.control("pause");next(8500);
                }
            }
            case 8,10 -> {
                if(step==10 && active!=null){
                    if(active.phase()!=StudioRun.Phase.PAUSED || ClientStudio.audience!=2 || StudioAudio.playing()!=0)
                        throw new AssertionError("Missing rejoined participant");
                    StudioConsole.control("stop");after=System.currentTimeMillis()+900;return;
                }
                if(active!=null)return;
                if(step==10)System.out.println("STUDIO_REMOVE_MEDIA");
                mc.getConnection().sendCommand("rivet studio");next(1300);
            }
            case 11 -> {
                requireClick(text("preview"));next(1600);
            }
            case 12 -> {
                if(active!=null || !(mc.screen instanceof StudioScreen screen))throw new AssertionError("Missing media played");
                if(!screen.mediaMissing())return;
                shot("media-error");next(400);
            }
            case 13 -> finish();
        }
    }
    private static void operator(Minecraft mc){
        var active=ClientStudio.active();
        switch(step){
            case 1 -> {
                if(mc.screen!=null || !ServerMenuClient.supports("studio"))return;
                System.out.println("STUDIO_GUEST_READY");next(200);
            }
            case 2 -> {
                if(active==null)return;
                if(ClientStudio.director || active.scene().camera()!=null)throw new AssertionError("Operator view");
                run=active.run();
                next(100);
            }
            case 3 -> {
                if(active!=null)return;
                mc.getConnection().sendCommand("rivet studio take");
                next(700);
            }
            case 4 -> {
                if(active==null || !ClientStudio.director || find(text("resume"))==null)return;
                if(ClientStudio.audience!=1 || !run.equals(active.run()) || active.phase()!=StudioRun.Phase.PAUSED)
                    throw new AssertionError("Transfer changed run or resumed automatically");
                frozen=active.position();
                shot("take");requireClick(text("resume"));next(800);
            }
            case 5 -> {
                if(active==null || active.position()<=frozen)throw new AssertionError("Frozen operator");
                requireClick(text("stop"));next(800);
            }
            case 6 -> {if(active==null)finish();}
        }
    }
    private static void cast(Minecraft mc) {
        var active=ClientStudio.active();
        if(mode.equals("spectator")){
            if(step==1 && mc.screen==null && ServerMenuClient.supports("studio")){
                System.out.println("STUDIO_GUEST_READY");next(200);
            }
            if(step==2 && active!=null && active.position()>1500){
                if(ClientStudio.director || active.scene().camera()==null || !mc.gameRenderer.getMainCamera().isDetached())
                    throw new AssertionError("Viewer did not receive camera");
                shot("cast-viewer");next(500);
            }
            if(step==3 && active==null){
                if(mc.gameRenderer.getMainCamera().isDetached())return;
                finish();
            }
            return;
        }
        switch(step){
            case 1 -> {if(mc.screen==null && ServerMenuClient.supports("studio")){
                mc.getConnection().sendCommand("rivet studio");next(1500);
            }}
            case 2 -> {if(click("Camera rehearsal"))next(1200);}
            case 3 -> {
                requireClick(text("setup"));requireClick(text("details"));requireClick(text("cast"));
                requireClick(text("MONSTER"));requireClick(text("HOST"));
                requireClick("StudioAuthor · "+text("director")+"   1/2");
                requireClick(text(mode.equals("handoff")?"OPERATOR":"PARTICIPANT"));next(800);
            }
            case 4 -> {shot("cast");requireClick(text("rehearse"));next(2200);}
            case 5 -> {
                if(active==null)return;
                if(!ClientStudio.director || ClientStudio.audience!=2 || active.scene().camera()!=null || mc.gameRenderer.getMainCamera().isDetached())
                    throw new AssertionError("Director lost control of actor");
                shot("cast-actor");next(1200);
            }
            case 6 -> {if(mode.equals("handoff"))finish();else{StudioConsole.control("stop");next(1000);}}
            case 7 -> {if(active==null)finish();}
        }
    }
    private static void desk(Minecraft mc) {
        switch(step){
            case 1 -> {if(mc.screen==null && ServerMenuClient.supports("studio")){
                mc.options.guiScale().set(2);mc.resizeDisplay();
                mc.player.setYRot(82);mc.player.setXRot(29);
                if(mc.player.getAbilities().mayfly && mc.player.getY()<mc.level.getSeaLevel()+65){
                    mc.player.getAbilities().flying=true;
                    mc.player.onUpdateAbilities();
                    mc.options.keyJump.setDown(true);
                }
                next(1450);
            }}
            case 2 -> {
                mc.options.keyJump.setDown(false);
                mc.getConnection().sendCommand("rivet studio");next(1800);
            }
            case 3 -> {
                if(find(text("demo"))==null)return;
                if(mc.screen.children().stream().anyMatch(EditBox.class::isInstance)){
                    edit(0,"no_matches_123456789");
                    if(find("Studio 01")!=null && find("Studio 01").visible)throw new AssertionError("Search");
                    edit(0,"");
                }
                requireClick(text("demo"));
                if(find(text("showPanels"))!=null)requireClick(text("showPanels"));
                requireClick(text("setup"));
                edit(0,"Закат над долиной");edit(1,"Панорама");edit(5,"Тихая долина");edit(4,"2600");
                requireClick("+ "+text("fade"));edit(3,"4200");edit(4,"1400");
                requireClick("+ "+text("title"));edit(3,"2800");edit(4,"1800");edit(5,"На краю леса");
                requireClick(text("editor"));next(900);
            }
            case 4 -> {
                var layout=new StudioDesk(mc.screen.width,mc.screen.height,3,false);
                int xx=layout.pixel(1200,0,6000);
                if(!mc.screen.mouseScrolled(xx,layout.ruler+6,0,1) || !mc.screen.mouseScrolled(xx,layout.ruler+6,0,-1))
                    throw new AssertionError("Timeline zoom");
                mc.screen.mouseClicked(xx,layout.ruler+6,0);mc.screen.mouseReleased(xx,layout.ruler+6,0);
                mc.screen.mouseClicked(xx,layout.lanes+10,0);mc.screen.mouseReleased(xx,layout.lanes+10,0);
                next(12000);
            }
            case 5 -> {
                shot("desk-2");
                requireClick(text("transport"));next(600);
            }
            case 6 -> {
                requireClick(text("pause"));
                mc.options.guiScale().set(3);mc.resizeDisplay();next(800);
            }
            case 7 -> {
                shot("desk-3");requireClick(text("properties"));next(700);
            }
            case 8 -> {
                shot("inspector");requireClick("×");mc.options.guiScale().set(1);mc.resizeDisplay();next(700);
            }
            case 9 -> {
                shot("desk-1");mc.options.guiScale().set(2);mc.resizeDisplay();next(700);
            }
            case 10 -> {
                requireClick("+ "+text("addTitle"));next(900);
            }
            case 11 -> {shot("added");requireClick(text("hidePanels"));next(700);}
            case 12 -> {
                shot("focus");
                requireClick(text("showPanels"));
                mc.screen.keyPressed(32,0,0);
                if(find(text("pause"))==null)throw new AssertionError("Space");
                next(400);
            }
            case 13 -> {
                requireClick(text("pause"));
                var d=new StudioDesk(mc.screen.width,mc.screen.height,4,false);
                int from=d.pixel(800,0,6000),to=d.pixel(1300,0,6000),y=d.lanes+10;
                mc.screen.mouseClicked(from,y,0);
                mc.screen.mouseDragged(to,y,0,to-from,0);
                mc.screen.mouseReleased(to,y,0);
                var start=mc.screen.children().stream().filter(EditBox.class::isInstance)
                    .map(EditBox.class::cast).toList().get(1);
                if(Integer.parseInt(start.getValue())<450)throw new AssertionError("Drag");
                requireClick(text("undo"));
                requireClick(text("preview"));next(1200);
            }
            case 14 -> {
                if(ClientStudio.active()==null)return;
                mc.getConnection().sendCommand("rivet studio");next(500);
            }
            case 15 -> {
                requireClick(text("moveHud"));
                var screen=mc.screen;
                int x=StudioHud.INSTANCE.x(screen.width)+6,y=StudioHud.INSTANCE.y(screen.height)+9;
                int middle=screen.width/2-124;
                if(!screen.mouseClicked(x,y,0))throw new AssertionError("HUD drag");
                screen.mouseDragged(middle,20,0,middle-x,20-y);
                screen.mouseReleased(middle,20,0);
                requireClick(text("pause"));
                screen.onClose();next(600);
            }
            case 16 -> {
                if(ClientStudio.active()==null || ClientStudio.active().phase()!=StudioRun.Phase.PAUSED)
                    throw new AssertionError("Console pause");
                shot("hud");StudioConsole.control("stop");next(800);
            }
            case 17 -> {
                if(ClientStudio.active()!=null)return;
                mc.getConnection().sendCommand("rivet studio");
                frames=VisualMatrixHarness.samples(1,0);next(900);
            }
            case 18 -> {
                if(frame>0){
                    verifyDesk(mc.screen);
                    shot("workbench-"+frame);
                    requireClick(text("transport"));requireClick(text("pause"));
                    var d=new StudioDesk(mc.screen.width,mc.screen.height,4,false);
                    int x=d.pixel(900,0,6000),y=d.lanes+10;
                    mc.screen.mouseClicked(x,y,0);
                    mc.screen.mouseDragged(x+20,y,0,20,0);
                    mc.screen.onClose();
                    if(mc.screen==null)throw new AssertionError("Cancelled drag closed editor");
                }
                if(frame<frames.size()){
                    frames.get(frame++).apply();after=System.currentTimeMillis()+300;return;
                }
                frames.get(1).apply();
                org.lwjgl.glfw.GLFW.glfwSetWindowSize(mc.getWindow().getWindow(),760,540);next(700);
            }
            case 19 -> {mc.resizeDisplay();next(600);}
            case 20 -> {
                verifyDesk(mc.screen);shot("narrow");
                var layout=new StudioDesk(mc.screen.width,mc.screen.height,4,false);
                int xx=layout.pixel(1200,0,6000);
                mc.screen.mouseClicked(xx,layout.lanes+10,0);
                mc.screen.mouseReleased(xx,layout.lanes+10,0);
                requireClick(text("properties"));next(500);
            }
            case 21 -> {
                verifyDesk(mc.screen);
                var input=mc.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast).findFirst().orElseThrow();
                mc.screen.mouseClicked(input.getX()+5,input.getY()+5,0);
                if(!input.isFocused())throw new AssertionError("Text focus");
                input.setValue("Длинная подпись для проверки переноса строки в редакторе и при просмотре");
                mc.screen.keyPressed(32,0,0);mc.screen.charTyped(' ',0);
                if(!input.getValue().endsWith(" "))throw new AssertionError("Text input");
                requireClick("×");next(1200);
            }
            case 22 -> {shot("wrapped");finish();}
        }
    }
    private static void verifyDesk(Screen screen){
        UiGeometryHarness.verify(screen);
        var widgets=screen.children().stream().filter(AbstractWidget.class::isInstance)
            .map(AbstractWidget.class::cast).filter(w->w.visible).toList();
        for(int i=0;i<widgets.size();i++){
            var a=widgets.get(i);
            if(a.getX()<0 || a.getY()<0 || (a.getX()+a.getWidth())>screen.width || (a.getY()+a.getHeight())>screen.height)
                throw new AssertionError("Outside editor "+a.getMessage().getString());
            for(int j=0;j<i;j++){
                var b=widgets.get(j);
                if(a.getX()<(b.getX()+b.getWidth()) && b.getX()<(a.getX()+a.getWidth()) && a.getY()<(b.getY()+b.getHeight()) && b.getY()<(a.getY()+a.getHeight()))
                    throw new AssertionError("Overlapping controls "+a.getMessage().getString()+" / "+b.getMessage().getString());
            }
        }
    }
    private static double eye;
    private static void flight(Minecraft mc) {
        switch(step) {
            case 1 -> {if(mc.screen==null && ServerMenuClient.supports("studio")){
                mc.getConnection().sendCommand("rivet studio");next(1500);
            }}
            case 2 -> {
                if(!click(text("new")))return;
                requireClick(text("setup"));
                edit(0,"Flight");requireClick(text("details"));requireClick(text("camera"));next(1700);
            }
            case 3 -> {requireClick(text("flight"));next(1600);}
            case 4 -> {
                if(!(mc.screen instanceof StudioFlight f) || f.pose()==null)throw new AssertionError("Missing camera permission");
                eye=mc.player.getEyeY();
                f.keyPressed(75,0,0);f.keyReleased(75,0,0);
                f.keyPressed(mc.options.keyJump.getKey().getValue(),0,0);next(900);
            }
            case 5 -> {
                var f=(StudioFlight)mc.screen;
                f.keyReleased(mc.options.keyJump.getKey().getValue(),0,0);
                if(f.pose().y()<eye+2 || Math.abs(mc.player.getEyeY()-eye)>.2)throw new AssertionError("Flight moved body");
                f.keyPressed(75,0,0);f.keyReleased(75,0,0);
                next(1200);
            }
            case 6 -> {shot("flight");mc.screen.keyPressed(80,0,0);next(3000);}
            case 7 -> {
                if(ClientStudio.active()==null || mc.gameRenderer.getMainCamera().getPosition().y<eye+2)
                    throw new AssertionError("Flight preview failed");
                shot("flight-preview");next(500);
            }
            case 8 -> {
                mc.getConnection().sendCommand("rivet studio reset");next(900);
            }
            case 9 -> {
                if(ClientStudio.active()!=null || mc.gameRenderer.getMainCamera().isDetached())throw new AssertionError("Camera leaked");
                finish();
            }
        }
    }
    private static boolean actorsSeen;
    private static boolean remoteActor(Minecraft mc,boolean moved){
        var player=mc.level.players().stream().filter(p->p.getGameProfile().getName().equals("StudioActor")).findFirst();
        if(player.isEmpty())return false;
        for(var e:mc.level.entitiesForRendering()){
            if(e instanceof net.minecraft.world.entity.animal.Pig pig && pig.getX()>390 &&
               (!moved || pig.getX()>403 && player.get().getX()>403 &&
                 player.get().getMainHandItem().is(net.minecraft.world.item.Items.GOLDEN_AXE)))return true;
        }
        return false;
    }
    private static void flyby(Minecraft mc) {
        var camera=mc.gameRenderer.getMainCamera();
        var cache=mc.level.getChunkSource();
        var run=ClientStudio.active();
        var body=StudioCamera.body();
        switch(step){
            case 1 -> {
                if(mc.screen!=null || !ServerMenuClient.supports("studio-sequence"))return;
                if(StudioTerrainClient.loaded(392,8))throw new AssertionError("Fixture already visible");
                if(mode.equals("flyviewer")){
                    System.out.println("STUDIO_GUEST_READY");step=6;return;
                }
                mc.options.guiScale().set(2);mc.resizeDisplay();
                mc.getConnection().sendCommand("rivet studio");next(800);
            }
            case 2 -> {
                if(find(text("fx.RIFT"))==null)return;
                for(int width=0;width<=12;width++)for(int x=201;x<=215;x++){
                    int pixel=StudioWorkbench.cameraKeyPixel(x,202,202+width);
                    boolean fits=width>=5 && x>=202 && x<=202+width;
                    if(fits?(pixel<204 || pixel+2>=202+width):pixel!=-1)throw new AssertionError("Cropped key "+width);
                }
                var initial=(StudioWorkbench)mc.screen;
                var plus=find(text("camCreate"));
                if(plus==null || plus.getY()!=initial.height-initial.height/3+64 || initial.preview().camera()!=null)
                    throw new AssertionError("Missing empty camera lane");
                shot("camera-empty");
                requireClick(text("camCreate"));requireClick(text("camOptions"));requireClick(text("camDrop"));confirm();
                if(initial.preview().camera()!=null || find(text("camCreate"))==null)
                    throw new AssertionError("Empty camera track removed");
                requireClick(text("camCreate"));
                cameraField(0,"392");cameraField(1,"120");cameraField(2,"8");cameraField(3,"-90");cameraField(4,"8");
                var bench=(StudioWorkbench)mc.screen;
                int y=bench.height-bench.height/3+72;
                int x=bench.pixel(0);
                bench.mouseClicked(x,y,0);bench.mouseReleased(x,y,0);
                requireClick(text("flight"));next(400);
            }
            case 3 -> {
                if(!(mc.screen instanceof StudioFlight flight))throw new AssertionError("Flight closed");
                if(flight.pose()==null || StudioTerrainClient.lookup(cache,24,0)==null)return;
                if(Math.abs(camera.getPosition().x-392)>1)return;
                if(!remoteActor(mc,false))return;
                shot("remote-flight");flight.onClose();next(900);
            }
            case 4,40 -> {
                if(StudioTerrainClient.lookup(cache,24,0)==null || Math.abs(camera.getPosition().x-392)>1)return;
                var bench=(StudioWorkbench)mc.screen;
                if(bench.monitorPose()==null || !remoteActor(mc,false))return;
                if(!mc.levelRenderer.isSectionCompiled(new net.minecraft.core.BlockPos(398,119,8)))return;
                if(step==4){step=40;after=System.currentTimeMillis()+600;return;}
                shot("monitor-remote");
                mc.setScreen(new StudioTextEditor(bench,new dev.abros.rivet.core.StudioText("Studio",java.util.List.of()),value->true));
                frozen=System.currentTimeMillis();step=45;return;
            }
            case 45 -> {
                if(!(mc.screen instanceof StudioTextEditor editor) || Math.abs(camera.getPosition().x-392)>1 ||
                    StudioCamera.current(camera)==null || StudioTerrainClient.lookup(cache,24,0)==null)
                    throw new AssertionError("Lost monitor camera under text properties");
                if(System.currentTimeMillis()-frozen<3200)return;
                editor.onClose();step=46;after=System.currentTimeMillis()+250;
            }
            case 46 -> {
                var bench=(StudioWorkbench)mc.screen;
                if(Math.abs(camera.getPosition().x-392)>1 || StudioCamera.current(camera)==null)
                    throw new AssertionError("Lost monitor camera on return");
                System.out.println("STUDIO_EDITOR_CAMERA_OK");
                int y=bench.height-bench.height/3+72;
                int x=bench.pixel(10000);
                bench.mouseClicked(x,y,0);bench.mouseReleased(x,y,0);
                cameraField(0,"408");cameraField(1,"120");cameraField(2,"8");cameraTime(5000);
                if(bench.flightKey()==null || bench.flightKey().ms()!=5000 || bench.preview().camera().clips().getFirst().end()!=5000)throw new AssertionError("Resize "+bench.preview().camera());
                step=41;after=System.currentTimeMillis()+250;
            }
            case 41 -> {
                var bench=(StudioWorkbench)mc.screen;
                int y=bench.height-bench.height/3+72;
                int x=bench.pixel(8000);
                bench.mouseClicked(x,y,0);bench.mouseReleased(x,y,0);
                if(bench.flightKey()!=null || bench.preview().camera().clips().size()!=1)
                    throw new AssertionError("Single click created a clip");
                bench.mouseClicked(x,y,0);bench.mouseReleased(x,y,0);
                if(bench.flightKey()==null)throw new AssertionError("New clip "+bench.preview().camera()+" at "+x+","+y);
                step=42;after=System.currentTimeMillis()+200;
            }
            case 42 -> {
                var bench=(StudioWorkbench)mc.screen;
                int y=bench.height-bench.height/3+72;
                int x;
                if(bench.flightKey()==null || find(text("camOptions"))==null || find(text("camCreate"))==null)
                    throw new AssertionError("Missing clip properties "+bench.flightKey()+" / "+bench.children());
                var key=bench.flightKey();
                bench.capture(new StudioPath.Pose(456,120,8,0,0,0,70));
                if(bench.flightKey().pose().x()!=456 || key.ms()!=bench.flightKey().ms())throw new AssertionError("Second capture");
                var track=bench.preview().camera();
                if(track.clips().size()!=2)throw new AssertionError("Missing second clip");
                x=bench.pixel(track.clips().getLast().end());
                bench.mouseClicked(x,y,0);bench.mouseReleased(x,y,0);
                cameraField(0,"472");cameraField(1,"120");cameraField(2,"8");cameraTime(13000);
                x=bench.pixel(10000);
                bench.mouseClicked(x,y,0);bench.mouseDragged(x+12,y,0,12,0);bench.mouseReleased(x+12,y,0);
                var moved=bench.preview().camera().clips().getLast();
                if(moved.start()<=track.clips().getLast().start() || moved.end()-moved.start()!=13000-track.clips().getLast().start())
                    throw new AssertionError("Clip drag");
                // Let the timeline render once after closing the keyframe editor.
                step=44;after=System.currentTimeMillis()+400;
            }
            case 44 -> {
                if(!(mc.screen instanceof StudioWorkbench bench) || find(text("camCreate"))==null || bench.flightKey()==null || bench.flightKey().ms()!=bench.preview().camera().clips().getLast().start())
                    throw new AssertionError("Camera track obscured after drag");
                shot("camera-track");
                // Exercise both transfer directions with a real, incompressible UUID stream.
                var path=bench.preview().camera();
                var keys=new java.util.ArrayList<>(path.shots());
                for(int ms=2;ms<=4096;ms+=2)
                    keys.add(new StudioPath.Shot(java.util.UUID.randomUUID(),ms,path.sample(ms,bench.preview().length(),body)));
                keys.sort(java.util.Comparator.comparingInt(StudioPath.Shot::ms));
                bench.replaceCamera(new StudioPath(path.dimension(),keys,path.returnMs(),path.clips()));
                if(bench.preview().camera().shots().size()!=keys.size())throw new AssertionError("Lost camera keys");
                requireClick(text("showTo"));requireClick(text("fxAll"));
                requireClick(text("prepare"));step=43;after=System.currentTimeMillis()+600;
            }
            case 43 -> {
                if(StudioTerrainClient.lookup(cache,24,0)==null || find(text("stopWarm"))==null)return;
                System.out.println("STUDIO_TERRAIN_PREPARED");step=5;after=System.currentTimeMillis()+500;
            }
            case 5 -> {if(!prepared("startShow"))return;requireClick(text("startShow"));confirm();next(150);}
            case 6,7,8 -> {
                if(run==null)return;
                long ms=ClientStudio.position(run);
                var path=run.scene().camera();
                if(path.shots().size()<2048)throw new AssertionError("Truncated multipart camera");
                var second=path.clips().getLast();
                var pose=StudioCamera.current(camera);
                if(!StudioTerrainClient.loaded(body.x(),body.z()) || Math.abs(body.x()-392)<96)
                    throw new AssertionError("Player cache displaced");
                if(step==7){
                    if(ms<5600)return;
                    if(ms>=second.start() || pose!=null || Math.abs(camera.getPosition().x-body.x())>3)
                        throw new AssertionError("No body control in gap "+ms);
                    if(mode.equals("flyviewer")){
                        mc.level.disconnect();mc.disconnect();rejoin=true;
                        System.out.println("STUDIO_CAMERA_RECONNECT");
                        next(1800);return;
                    }
                }else{
                    int start=step==6?0:second.start();
                    if(ms<start+800)return;
                    if(ms>=start+4200)throw new AssertionError("Remote view missing "+ms);
                    int cx=step==6?24:28;
                    if(pose==null || StudioTerrainClient.lookup(cache,cx,0)==null || Math.abs(camera.getPosition().x-pose.x())>2)return;
                    if(step==6){
                        if(!actorsSeen){
                            if(!remoteActor(mc,false) || !mc.levelRenderer.isSectionCompiled(new net.minecraft.core.BlockPos(398,119,8)))return;
                            actorsSeen=true;
                            System.out.println("STUDIO_ACTORS_PAIRED");return;
                        }
                        if(!remoteActor(mc,true) || !mc.level.getBlockState(new net.minecraft.core.BlockPos(398,119,8))
                            .is(net.minecraft.world.level.block.Blocks.GOLD_BLOCK))return;
                        if(mode.equals("flyby") && !ClientStudio.readiness.contains("3/3"))return;
                        System.out.println("STUDIO_REMOTE_BLOCK_OK");
                        System.out.println("STUDIO_ACTORS_MOVED");
                    }
                    shot("remote-"+step);
                }
                next(150);
            }
            case 9 -> {
                if(mode.equals("flyviewer") && run==null){finish();return;}
                if(run==null || ClientStudio.position(run)<run.scene().camera().clips().getLast().end()+1200)return;
                if(mc.level.players().stream().anyMatch(p->p.getGameProfile().getName().equals("StudioActor")))
                    throw new AssertionError("Actor retained after clip");
                for(var e:mc.level.entitiesForRendering())if(e instanceof net.minecraft.world.entity.animal.Pig && e.getX()>390)
                    throw new AssertionError("Mob retained after clip");
                if(StudioCamera.current(camera)!=null || StudioTerrainClient.lookup(cache,28,0)!=null || StudioTerrainClient.lookup(cache,24,0)!=null)
                    throw new AssertionError("Remote view retained");
                if(mode.equals("flyby")){
                    if(ClientStudio.position(run)<run.scene().camera().clips().getLast().end()+2400)return;
                    requireClick(text("shortStop"));confirm();
                }
                next(300);
            }
            case 10 -> {if(ClientStudio.active()==null)finish();}
        }
    }
    private static void camera(Minecraft mc) {
        switch(step) {
            case 1 -> {if(mc.screen==null && ServerMenuClient.supports("studio")){
                mc.getConnection().sendCommand("rivet studio");next(1500);
            }}
            case 2 -> {
                if(!click(text("new")))return;
                requireClick(text("setup"));
                edit(0,"Camera rehearsal");edit(2,"12000");
                requireClick(text("details"));requireClick(text("camera"));
                eye=mc.player.getEyeY();
                for(int i=0;i<3;i++) {
                    edit(0,""+(i*2500));edit(2,Double.toString(eye+5+i*4));
                    edit(4,""+(15*i));edit(5,"30");edit(8,"6000");
                    requireClick(text("shot"));
                }
                next(1800);
            }
            case 3 -> {
                shot("shots");requireClick(text("properties"));requireClick(text("preview"));next(2000);
            }
            case 4 -> {
                if(ClientStudio.active()==null)return;
                var camera=mc.gameRenderer.getMainCamera();
                if(!camera.isDetached() || camera.getPosition().y<eye+4 || Math.abs(mc.player.getEyeY()-eye)>.2)
                    throw new AssertionError("Camera did not detach independently");
                shot("camera");next(4500);
            }
            case 5 -> {
                var camera=mc.gameRenderer.getMainCamera();
                if(camera.getPosition().y<eye+9)throw new AssertionError("Camera missed last shot");
                shot("return");next(6000);
            }
            case 6 -> {
                if(ClientStudio.active()!=null)return;
                if(mc.gameRenderer.getMainCamera().isDetached() || Math.abs(mc.gameRenderer.getMainCamera().getPosition().y-eye)>.2)
                    throw new AssertionError("Camera did not return");
                shot("body");next(400);
            }
            case 7 -> finish();
        }
    }
    private static void timeline(Minecraft mc) {
        switch(step) {
            case 1 -> {if(mc.screen==null && ServerMenuClient.supports("studio")){
                mc.getConnection().sendCommand("rivet studio");next(1500);
            }}
            case 2 -> {
                if(!click(text("new")))return;
                requireClick(text("setup"));
                edit(0,montage);
                for(int i=0;i<clips.length;i++){
                    requireClick("+ "+text("title"));
                    edit(3,""+(500+1000*i));edit(4,"700");edit(5,clips[i]);
                    requireClick(text("timeline"));
                    if(i>0)requireClick(text("group"));
                    requireClick(text("properties"));
                }
                requireClick(text("timeline"));next(2000);
            }
            case 3 -> {
                var row=find("2  Удар");
                int a=row.getX()+row.getWidth()+4;
                int width=mc.screen.width-row.getX()-a;
                int x=a+width*1850/6000,y=row.getY()+10;
                int dx=width/5;
                shift=dx*6000/width;
                mc.screen.mouseClicked(x,y,0);
                mc.screen.mouseDragged(x+dx,y,0,dx,0);
                mc.screen.mouseReleased(x+dx,y,0);
                requireClick(text("undo"));requireClick(text("redo"));next(1800);
            }
            case 4 -> {
                shot("timeline");requireClick(text("properties"));requireClick(text("library"));next(1200);
            }
            case 5 -> {if(click(montage))next(1000);}
            case 6 -> {
                if(find(text("setup"))!=null)requireClick(text("setup"));
                if(!click(text("timeline")))return;
                for(int i=0;i<clips.length;i++){
                    requireClick((i+1)+"  "+clips[i]);
                    requireClick(text("properties"));
                    var fields=mc.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast).toList();
                    if(Integer.parseInt(fields.get(3).getValue())!=500+1000*i+shift)
                        throw new AssertionError("Wrong saved group offset");
                    requireClick(text("timeline"));
                }
                requireClick(text("properties"));
                requireClick(text("details"));
                edit(1,"0");edit(2,"100");edit(3,"FFAA00");
                requireClick(text("key"));
                edit(1,"700");edit(2,"50");edit(3,"FFFFFF");
                requireClick(text("key"));
                requireClick(text("marker"));
                next(1200);
            }
            case 7 -> {shot("keys");requireClick(text("range"));requireClick("+ 50 ms");requireClick(text("in")+" 0");requireClick(text("loopOff"));requireClick(text("preview"));next(800);}
            case 8 -> {shot("range");requireClick(text("pause"));requireClick(text("apply"));next(500);}
            case 9 -> {shot("properties");finish();}
        }
    }
    private static void build() {
        requireClick(text("new"));
        requireClick(text("setup"));
        edit(0,"Studio 01");
        requireClick(text("auto"));
        requireClick("+ "+text("title"));
        edit(5,text("demo"));
        requireClick("+ "+text("scene"));
        requireClick("+ "+text("fade"));
        requireClick("+ "+text("title"));
        edit(3,"900");edit(4,"2200");edit(5,text("season"));
        requireClick("1  "+text("scene")+" 1");
    }
    private static String text(String key){return Client.text("studio."+key);}
    private static Button find(String label) {
        var screen=Minecraft.getInstance().screen;
        if(!(screen instanceof StudioWorldEdit) && !(screen instanceof StudioScreen) && !(screen instanceof StudioWorkbench) && !(screen instanceof StudioDrawing) && !(screen instanceof StudioTextEditor) && !(screen instanceof HudInteractionScreen) && !(screen instanceof UiContextPopup))return null;
        for(var child:screen.children()) if(child instanceof Button b && b.getMessage().getString().equals(label)) return b;
        return null;
    }
    private static boolean click(String label) {
        var b=find(label);
        var screen=Minecraft.getInstance().screen;
        boolean material=screen instanceof StudioWorkbench bench && bench.isMaterial(b);
        if(b==null || !screen.mouseClicked(b.getX()+5,b.getY()+5,0))return false;
        if(material){
            screen.mouseReleased(b.getX()+5,b.getY()+5,0);
            if(!screen.mouseClicked(b.getX()+5,b.getY()+5,0))throw new AssertionError("Double click "+label);
        }
        if(screen instanceof StudioWorkbench)screen.mouseReleased(b.getX()+5,b.getY()+5,0);
        return true;
    }
    private static void shot(String name) {
        if("false".equalsIgnoreCase(System.getenv("RIVET_UI_SCREENSHOTS")))return;
        var mc=Minecraft.getInstance();
        Screenshot.grab(mc.gameDirectory,name+".png",mc.getMainRenderTarget(),ignored->{});
    }
    private static void next(long delay) {
        System.out.println("STUDIO_STEP "+mode+" "+step);
        after=System.currentTimeMillis()+delay;
        step++;
    }
    private static void verifyStudioMenu(Minecraft mc){
        var bench=mc.screen;
        var state=ServerMenuClient.state;
        try {
            ServerMenuClient.state=state.deepCopy();
            ServerMenuClient.state.addProperty("admin",false);
            var rights=ServerMenuClient.state.getAsJsonObject("capabilities");
            rights.addProperty("rivet.studio.preview",false);
            rights.addProperty("rivet.studio.direct",false);
            bench.resize(mc,bench.width,bench.height);
            if(find(text("onlyMe")).active || find(text("showTo")).active)throw new AssertionError("Denied show actions");
            rights.remove("rivet.studio.preview");
            bench.resize(mc,bench.width,bench.height);
            if(!find(text("onlyMe")).active || find(text("showTo")).active)throw new AssertionError("Legacy preview fallback");
        } finally {
            ServerMenuClient.state=state;
            bench.resize(mc,bench.width,bench.height);
        }
        if(!find(text("onlyMe")).active)throw new AssertionError("Allowed preview hidden");
        requireClick(Client.text("server.menu"));
        for(int pass=0;pass<2;pass++){
            var menu=mc.screen;
            if(!(menu instanceof CommunityScreen))throw new AssertionError("Studio menu target");
            var keys=MenuSidebar.sections();
            if(!keys.subList(keys.size()-2,keys.size()).equals(java.util.List.of("studio","settings")))
                throw new AssertionError("Studio order");
            var entry=menu.children().stream().filter(c->c instanceof SidebarButton button && button.getMessage().getString().equals(text("menu")))
                .map(c->(Button)c).findFirst().orElseThrow();
            if(entry.getY()!=UiWorkspace.fit(menu.width,menu.height).sidebar().bottom()-44)throw new AssertionError("Studio position");
            entry.onPress();
            if(mc.screen!=bench)throw new AssertionError("Lost editor");
            if(pass==0)bench.onClose();else requireClick(Client.text("server.menu"));
            if(mc.screen!=menu)throw new AssertionError("Lost menu");
            if(pass==0)ServerMenuClient.open();else entry.onPress();
        }
        System.out.println("STUDIO_MENU_OK");
    }
    private static void finish() {
        done=true;
        System.out.println("RIVET_STUDIO_OK "+mode);
        Minecraft.getInstance().stop();
    }
    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        if(mode==null || done)return;
        var mc=Minecraft.getInstance();
        long t=System.currentTimeMillis();
        if(t<after)return;
        try {
            if(step==0) {
                if(!(mc.screen instanceof TitleScreen))return;
                deadline=t+90000;
                connect(mc);
                next(1000);
                return;
            }
            if(t>deadline)throw new AssertionError("timeout "+step+" screen="+mc.screen);
            if(rejoin){rejoin=false;connect(mc);after=t+800;return;}
            if(mc.player==null || !ServerMenuClient.available())return;
            if(mode.equals("layers")){
                if(step==1){
                    if(mc.screen!=null || !ClientStudio.available())return;
                    mc.options.guiScale().set(2);mc.resizeDisplay();
                    mc.getConnection().sendCommand("rivet studio");next(1200);return;
                }
                if(!(mc.screen instanceof StudioWorkbench bench))return;
                if(step==2){
                    StudioLayersHarness.open(bench);
                    if("editor".equals(System.getenv("RIVET_STUDIO_DEMO"))){step=4;after=t+1000;return;}
                    hudFrames=VisualMatrixHarness.samples(1,0);
                    hudFrames.getFirst().apply();next(1000);return;
                }
                if(step==3){
                    StudioLayersHarness.verify(bench);shot("layers-"+hudFrame);
                    if(++hudFrame<hudFrames.size()){hudFrames.get(hudFrame).apply();after=t+350;return;}
                    new VisualMatrixHarness.Frame(0,2,false,0).apply();
                    next(750);return;
                }
                if(step==4){
                    shot("layers-final");StudioLayersHarness.verify(bench);
                    if("editor".equals(System.getenv("RIVET_STUDIO_DEMO"))){
                        done=true;System.out.println("RIVET_STUDIO_OK editor");return;
                    }
                    requireClick(text("entrance"));next(350);return;
                }
                if(step==5){
                    if(find(text("styleNONE"))==null || find(text("prevKey"))==null)
                        throw new AssertionError("Opening entrance replaced the inspector");
                    shot("transition-none");
                    requireClick(text("styleNONE"));requireClick(text("styleFADE"));next(400);return;
                }
                if(step==6){
                    if(find(text("motionCurve"))==null || find(text("prevKey"))==null)
                        throw new AssertionError("Missing transition or key controls");
                    shot("transition-on");
                    mc.options.guiScale().set(1);mc.resizeDisplay();next(500);return;
                }
                if(step==7){
                    shot("transition-wide");requireClick(text("departure"));next(350);return;
                }
                if(step==8){
                    shot("transition-wide-none");
                    requireClick(text("departure"));mc.options.guiScale().set(2);mc.resizeDisplay();
                    StudioLayersHarness.clickCamera(bench,14500);next(650);return;
                }
                shot("camera-inspector");
                finish();return;
            }
            if(mode.equals("film") || mode.equals("filmviewer")){
                if(step==1 && mc.screen instanceof PauseScreen)mc.setScreen(null);
                var state=ClientStudio.active();
                if(mode.equals("filmviewer")){
                    if(step==1 && mc.screen==null){System.out.println("STUDIO_GUEST_READY");next(100);}
                    else if(step==2 && state!=null && state.phase()==StudioRun.Phase.PAUSED){
                        if(ClientStudio.director || mc.screen!=null)throw new AssertionError("Viewer controls");
                        frozen=state.position();run=state.run();next(750);
                    }else if(step==3){
                        if(state==null || state.position()!=frozen || StudioAudio.playing()!=0)throw new AssertionError("Pause drift");
                        var cue=state.scene().cues().getFirst();
                        var movie=cue.resource();
                        if(!movie.video() || !StudioTextures.ready(movie) || StudioSkyShader.audio(movie)==null)throw new AssertionError("Missing video");
                        System.out.println("STUDIO_MOVIE_PAUSE "+run+" "+frozen+" "+StudioSkyShader.frame(movie));
                        shot("movie-paused-viewer");
                        mc.level.disconnect();mc.disconnect();rejoin=true;next(750);
                    }else if(step==4 && state!=null){
                        if(!run.equals(state.run()) || frozen!=state.position() || state.phase()!=StudioRun.Phase.PAUSED ||
                            StudioTextures.parts()!=0 || !StudioTextures.ready(state.scene().cues().getFirst().resource()))
                            throw new AssertionError("Wrong video after reconnect");
                        System.out.println("STUDIO_MOVIE_CACHE "+state.position());next(500);
                    }else if(step==5 && state!=null && state.phase()==StudioRun.Phase.PLAYING && state.position()>frozen+500){
                        if(!run.equals(state.run()) || StudioAudio.playing()==0)throw new AssertionError("Missing resumed sound");
                        shot("movie-resumed");next(100);
                    }else if(step==6 && state==null)finish();
                }else switch(step){
                    case 1 -> {
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-pack"))return;
                        mc.options.guiScale().set(2);mc.resizeDisplay();mc.getConnection().sendCommand("rivet studio");next(1900);
                    }
                    case 2 -> {
                        var name=System.getenv("RIVET_TEST_ITEM");
                        edit(0,name);if(find(name)==null)return;
                        requireClick(name);next(900);
                    }
                    case 3 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        if(bench.preview().cues().isEmpty())return;
                        if(bench.preview().cues().getFirst().duration()<12000)throw new AssertionError("Short film");
                        shot("movie-editor");
                        if("screen".equals(System.getenv("RIVET_TEST_VIDEO_PLACEMENT"))){
                            requireClick(text("transformTime"));requireClick(text("toScreen"));
                            if(bench.preview().cues().getFirst().effect().anchor()!=null)throw new AssertionError("Expected screen video");
                            requireClick("×");step=31;after=t+750;return;
                        }
                        step=31;after=t+100;
                    }
                    case 31 -> {
                        step=3;requireClick(text("showTo"));requireClick(text("fxAll"));next(400);
                    }
                    case 4 -> {requireClick(text("prepare"));next(1000);}
                    case 5 -> {if(prepared("startShow")){requireClick(text("startShow"));confirm();next(500);}}
                    case 6 -> {if(state!=null && state.position()>1750){requireClick(text("pause"));next(1400);}}
                    case 7 -> {
                        if(state==null || state.phase()!=StudioRun.Phase.PAUSED)throw new AssertionError("Not paused");
                        var movie=state.scene().cues().getFirst().resource();
                        System.out.println("STUDIO_MOVIE_PAUSE "+state.run()+" "+state.position()+" "+StudioSkyShader.frame(movie));
                        shot("movie-paused");next(8200);
                    }
                    case 8 -> {requireClick(text("transport"));next(2700);}
                    case 9 -> {requireClick(text("shortStop"));confirm();next(1000);}
                    case 10 -> {if(state==null)finish();}
                }
                return;
            }
            if(mode.equals("portable")){
                switch(step){
                    case 1 -> {
                        if(mc.screen instanceof PauseScreen)mc.setScreen(null);
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-pack"))return;
                        mc.getConnection().sendCommand("rivet studio");next(1600);
                    }
                    case 2 -> {
                        if(find(text("fx.RIFT"))==null)return;
                        mc.screen.onFilesDrop(java.util.List.of(java.nio.file.Path.of(System.getenv("RIVET_TEST_MATERIAL"))));
                        next(400);
                    }
                    case 3 -> {
                        if(!(mc.screen instanceof UiConfirmDialog))return;
                        shot("portable-import");confirm();next(1500);
                    }
                    case 4 -> {
                        String name=System.getenv("RIVET_TEST_ITEM");
                        edit(0,name);
                        if(find(name)==null)return;
                        requireClick(name);next(1200);
                    }
                    case 5 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        if(bench.preview().cues().isEmpty())return;
                        var fx=bench.preview().cues().getFirst().effect();
                        if(fx==null || fx.binding()==null || fx.binding().file()==null || !StudioTextures.ready(fx.binding().file()))
                            throw new AssertionError("Package missing in player");
                        if(fx.binding().file().video()){
                            if(StudioSkyShader.definition(fx).duration()<1000)throw new AssertionError("Movie duration");
                            bench.worldSeek(900);
                        }
                        shot("portable-layer");edit(0,text("move.orbit"));requireClick(text("move.orbit"));next(800);
                    }
                    case 6 -> {
                        if(((StudioWorkbench)mc.screen).preview().camera()==null)throw new AssertionError("Missing orbit");
                        shot("portable-orbit");
                        mc.options.guiScale().set(1);mc.resizeDisplay();step=61;after=t+500;
                    }
                    case 61 -> {
                        shot("portable-camera-1");mc.options.guiScale().set(2);mc.resizeDisplay();next(500);
                    }
                    case 62 -> {
                        shot("portable-camera-2");mc.options.guiScale().set(3);mc.resizeDisplay();next(500);
                    }
                    case 63 -> {
                        shot("portable-camera-3");
                        for(int i=0;i<UiPalette.names().size();i++){UiPalette.preview(i);if(UiPalette.light())break;}
                        mc.resizeDisplay();next(500);
                    }
                    case 64 -> {
                        shot("portable-camera-light");UiPalette.reload();mc.resizeDisplay();step=65;after=t+500;
                    }
                    case 65 -> {
                        step=6;
                        requireClick(text("travel.THROUGH"));requireClick(text("acceptEdit"));next(600);
                    }
                    case 7 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        if(bench.preview().camera().shots().getFirst().mode()!=StudioPath.Travel.LINEAR)
                            throw new AssertionError("Travel edit did not persist");
                        finish();
                    }
                }
                return;
            }
            if(mode.equals("inspectCamera")){
                if(step==1 && mc.screen==null && ServerMenuClient.supports("studio-sequence")){
                    mc.options.guiScale().set(2);mc.resizeDisplay();
                    mc.getConnection().sendCommand("rivet studio");next(800);
                }else if(step==2 && find(text("fx.RIFT"))!=null){
                    mc.screen.onFilesDrop(java.util.List.of(java.nio.file.Path.of(System.getenv("RIVET_STUDIO_PILOT"))));
                    next(1400);
                }else if(step==3 && mc.screen instanceof UiConfirmDialog){
                    confirm();next(1500);
                }else if(step==4 && mc.screen instanceof StudioWorkbench bench && bench.preview().camera()!=null){
                    done=true;System.out.println("RIVET_STUDIO_MANUAL_READY");
                }
                return;
            }
            if(mode.equals("flyactor")){
                if(step==1 && mc.screen==null){System.out.println("STUDIO_GUEST_READY");next(300);}
                if(step==2 && ClientStudio.active()!=null)next(300);
                if(step==3 && ClientStudio.active()==null)finish();
                return;
            }
            if(mode.equals("flyby") || mode.equals("flyviewer")){flyby(mc);return;}
            if(mode.equals("showroom")){
                switch(step){
                    case 1 -> {
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-sky"))return;
                        mc.options.guiScale().set(2);mc.resizeDisplay();
                        System.out.println("STUDIO_SHOW");next(2400);
                    }
                    case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1200);}
                    case 3 -> {
                        if(find(text("fx.AURORA"))==null)return;
                        mc.screen.onFilesDrop(java.util.List.of(java.nio.file.Path.of(System.getenv("RIVET_STUDIO_PILOT"))));next(850);
                    }
                    case 4 -> {confirm();next(2700);}
                    case 5,6,7,8 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        if(bench.preview().cues().size()!=10)throw new AssertionError("Missing showcase layers");
                        int x=switch(step){case 5->329;case 6->548;case 7->306;default->263;};
                        if(step==6)shot("studio-wave");
                        if(step==7)shot("studio-aurora");
                        if(step==8)shot("studio-rift-end");
                        bench.mouseClicked(x,378,0);bench.mouseReleased(x,378,0);
                        bench.mouseClicked(x,463,0);bench.mouseReleased(x,463,0);
                        var sample=bench.preview().frame(bench.position()).effect();
                        if(sample==null || !StudioSkyShader.supports(sample) || sample.strength()<.99f)
                            throw new AssertionError("Missing full strength shader at "+bench.position());
                        next(1450);
                    }
                    case 9 -> {
                        shot("studio-rift");
                        if("editor".equals(System.getenv("RIVET_STUDIO_DEMO"))){
                            done=true;System.out.println("RIVET_STUDIO_OK editor");return;
                        }
                        finish();
                    }
                }
                return;
            }
            if(mode.equals("listener") && "late".equals(System.getenv("RIVET_TEST_PACKAGE"))){
                var state=ClientStudio.active();
                if(step==1 && mc.screen==null){System.out.println("STUDIO_GUEST_READY");next(100);}
                if(step==2 && state!=null){
                    if(state.position()<2500 || state.phase()!=StudioRun.Phase.PLAYING || StudioTextures.parts()==0
                        || !StudioTextures.ready(state.scene().cues().getFirst().resource()))throw new AssertionError("Late join");
                    System.out.println("STUDIO_LATE "+state.run()+" "+state.position());next(300);
                }else if(step==3 && state!=null){shot("package-late");next(150);}
                else if(step==4 && state==null)finish();
                return;
            }
            if(mode.equals("listener") && "eclipse".equals(System.getenv("RIVET_TEST_PACKAGE"))){
                var state=ClientStudio.active();
                if(step==1 && mc.screen==null){System.out.println("STUDIO_GUEST_READY");next(100);}
                if(step==2 && StudioTextures.parts()>0){
                    if(mc.screen!=null || state!=null)throw new AssertionError("Unexpected screen during preflight");
                    frozen=StudioTextures.parts();shot("package-preflight");next(100);
                }
                if(step==3 && state!=null && ClientStudio.position(state)>900){
                    var cue=state.scene().cues().getFirst();
                    if(ClientStudio.director || mc.screen!=null || !StudioTextures.ready(cue.resource()) || StudioTextures.parts()!=frozen)
                        throw new AssertionError("Missing or repeated package transfer");
                    shot("package-viewer");next(200);
                }else if(step==4 && state!=null && state.phase()==StudioRun.Phase.PAUSED){
                    verifyFacing(state.scene().cues().getFirst().effect(),(int)state.position());
                    shot("facing-front");run=state.run();frozen=state.position();mc.level.disconnect();mc.disconnect();rejoin=true;next(750);
                }else if(step==5 && state!=null){
                    if(!run.equals(state.run()) || frozen!=state.position() || state.phase()!=StudioRun.Phase.PAUSED
                        || StudioTextures.parts()!=0 || !StudioTextures.ready(state.scene().cues().getFirst().resource()))
                        throw new AssertionError("Rejoin did not use cached package on the same paused timeline");
                    System.out.println("STUDIO_CACHE_HIT "+frozen);next(500);
                }else if(step==6 && state!=null && mc.player.getZ()>30){
                    verifyFacing(state.scene().cues().getFirst().effect(),(int)state.position());
                    if(state.position()!=frozen)throw new AssertionError("Facing check lost pause");
                    shot("package-rejoin");System.out.println("RIVET_STUDIO_FACING_OK");next(100);
                }
                else if(step==7 && state!=null && state.phase()==StudioRun.Phase.PLAYING && state.position()>frozen+300)next(100);
                else if(step==8){
                    if(state==null || state.phase()!=StudioRun.Phase.PLAYING || !state.run().equals(run))throw new AssertionError("Director disconnect interrupted timeline");
                    if(state.position()>frozen+4200){shot("package-continuous");next(100);}
                }else if(step==9 && state==null)finish();
                return;
            }
            if(mode.equals("fxrestore")){
                String project=java.util.Objects.requireNonNull(System.getenv("RIVET_TEST_FX_NAME"));
                switch(step){
                    case 1 -> {
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-rfx"))return;
                        mc.options.guiScale().set(2);mc.resizeDisplay();next(1100);
                    }
                    case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1200);}
                    case 3 -> {requireClick(text("library"));next(800);}
                    case 4 -> {
                        if(find(project)==null){mc.screen.mouseScrolled(35,110,0,-1);after=t+200;return;}
                        requireClick(project);next(1200);
                    }
                    case 5 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        var scene=bench.preview();
                        if(!scene.name().equals(project) || ClientStudio.active()!=null || StudioTextures.parts()!=0)
                            throw new AssertionError("Wrong saved project or unexpected transfer");
                        var cue=scene.cues().getFirst();
                        if(!StudioTextures.ready(cue.resource()) || cue.effect().binding().keys().size()!=1)
                            throw new AssertionError("Cached package or keys not restored");
                        requireClick(text("transport"));next(1700);
                    }
                    case 6 -> {shot("package-reopened");mc.options.guiScale().set(1);mc.resizeDisplay();next(600);}
                    case 7 -> {shot("package-scale1");mc.options.guiScale().set(3);mc.resizeDisplay();next(500);}
                    case 8 -> {
                        for(int i=0;i<UiPalette.names().size();i++){UiPalette.preview(i);if(UiPalette.light())break;}
                        mc.resizeDisplay();next(800);
                    }
                    case 9 -> {shot("package-light");UiPalette.reload();mc.options.guiScale().set(2);mc.resizeDisplay();finish();}
                }
                return;
            }
            if(mode.equals("packages") || mode.equals("late")){
                switch(step){
                    case 1 -> {
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-rfx"))return;
                        mc.options.guiScale().set(2);mc.resizeDisplay();System.out.println("STUDIO_SHOW");next(3500);
                    }
                    case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1700);}
                    case 3 -> {
                        if(mode.equals("late")){
                            edit(1,System.getenv("RIVET_TEST_FX_NAME"));requireClick(text("acceptEdit"));
                        }
                        if(mode.equals("packages") && !checkedLoops)throw new AssertionError("Loop renderer not checked");
                        shot("package-catalog");
                        for(var type:java.util.List.of(StudioEffect.Type.RIFT,StudioEffect.Type.PULSE,StudioEffect.Type.AURORA))
                            if(StudioSkyShader.definition(new StudioEffect(type,70,null))==null)throw new AssertionError(type);
                        if(mode.equals("packages")){
                            previewMaterial(text("fx.AURORA"));step=51;after=t+500;return;
                        }
                        requireClick("Eclipse");next(2200);
                    }
                    case 51 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        if(bench.sampleScene().cues().getFirst().effect().type()!=StudioEffect.Type.AURORA)
                            throw new AssertionError("Wrong Aurora preview");
                        shot("library-aurora");previewMaterial("Eclipse");next(600);
                    }
                    case 52 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        if(bench.sampleScene()==null)return;
                        checkEclipse(bench.sampleScene(),false);
                        shot("library-eclipse");bench.keyPressed(256,0,0);
                        requireClick("Eclipse");step=4;after=t+2200;
                    }
                    case 4 -> {
                        if(mode.equals("packages") && !checkedShaders)return;
                        shot("package-editor");
                        if(mode.equals("packages")){
                            checkEclipse(((StudioWorkbench)mc.screen).preview(),true);
                            requireClick(text("transformTime"));requireClick(text("toScreen"));requireClick("×");
                            step=53;after=t+500;return;
                        }
                        requireClick(text("entrance"));next(400);
                    }
                    case 53 -> {
                        checkEclipse(((StudioWorkbench)mc.screen).preview(),false);shot("timeline-eclipse");
                        if(find(text("faceViewer"))!=null)throw new AssertionError("World control shown on screen");
                        requireClick(text("fxWorld"));next(500);
                    }
                    case 54 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        checkEclipse(bench.preview(),true);shot("world-eclipse");
                        requireClick(text("faceViewer"));
                        verifyFacing(bench.preview().cues().getFirst().effect(),0);
                        step=55;after=t+400;return;
                    }
                    case 55 -> {
                        shot("world-facing");
                        requireClick(text("entrance"));step=5;after=t+400;
                    }
                    case 5 -> {shot("package-controls");requireClick(text("effect"));requireClick(text("parameters"));
                        requireClick(text("key"));next(300);}
                    case 6 -> {
                        if(((StudioWorkbench)mc.screen).preview().cues().getFirst().effect().binding().keys().size()!=1)
                            throw new AssertionError("Package key not stored");
                        shot("package-key");
                        if(mode.equals("packages")){
                            mc.options.guiScale().set(3);mc.resizeDisplay();step=41;after=t+500;return;
                        }
                        next(2000);
                    }
                    case 41 -> {
                        shot("package-compact");
                        requireClick(text("properties"));step=42;after=t+400;
                    }
                    case 42 -> {
                        shot("package-compact-panel");mc.screen.onClose();
                        mc.options.guiScale().set(2);mc.resizeDisplay();
                        step=6;
                        if(mode.equals("packages")){edit(0,"StudioClock");requireClick("Clock");}
                        next(2000);
                    }
                    case 7 -> {
                        requireClick(text("showTo"));
                        if(mode.equals("packages")){requireClick(text("specific"));step=43;after=t+750;return;}
                        requireClick(text("fxAll"));
                        next(400);
                    }
                    case 43 -> {shot("package-roster");requireClick("StudioGuest");step=8;after=t+300;}
                    case 8 -> {requireClick(text("prepare"));next(2500);}
                    case 9 -> {
                        if(ClientStudio.active()!=null)throw new AssertionError("Preflight started playback");
                        if(!prepared(mode.equals("packages")?"goLive":"startShow"))return;shot("package-ready");
                        if(mode.equals("packages")){requireClick(text("goLive"));step=40;after=t+500;}
                        else{requireClick(text("startShow"));confirm();next(300);}
                    }
                    case 40 -> {confirm();step=10;after=t+500;}
                    case 10 -> {
                        if(ClientStudio.active()==null)return;
                        if(mode.equals("late")){
                            System.out.println("STUDIO_IN_PROGRESS "+ClientStudio.active().run());step=13;next(17500);
                        }else next(2350);
                    }
                    case 11 -> {requireClick(text("pause"));next(1000);}
                    case 12 -> {
                        if(ClientStudio.active().phase()!=StudioRun.Phase.PAUSED)throw new AssertionError("Pause failed");
                        System.out.println("STUDIO_PAUSED "+ClientStudio.active().position());next(8000);
                    }
                    case 13 -> {requireClick(text("transport"));next(1100);}
                    case 14 -> {
                        if(mode.equals("late")){requireClick(text("shortStop"));confirm();step=16;next(850);return;}
                        var state=ClientStudio.active();run=state.run();frozen=state.position();
                        mc.level.disconnect();mc.disconnect();rejoin=true;next(2800);
                    }
                    case 15 -> {
                        var state=ClientStudio.active();
                        if(state==null || !ClientStudio.director)return;
                        if(!state.run().equals(run) || state.position()<=frozen+800 || state.phase()!=StudioRun.Phase.PLAYING)
                            throw new AssertionError("Director was not restored");
                        System.out.println("STUDIO_DIRECTOR_RETURN "+frozen+" "+state.position());
                        mc.setScreen(new HudInteractionScreen(false,null));next(3600);
                    }
                    case 16 -> {shot("package-director");requireClick(text("shortStop"));confirm();next(850);}
                    case 17 -> finish();
                }
                return;
            }
            if(mode.equals("listener")){
                var state=ClientStudio.active();
                if(step==1 && mc.screen==null){System.out.println("STUDIO_GUEST_READY");next(100);}
                if(step==2 && state!=null){
                    if(ClientStudio.director || mc.screen instanceof HudInteractionScreen || state.scene().cues().size()!=3)
                        throw new AssertionError("Unexpected audience state");
                    long ms=ClientStudio.position(state);
                    if(ms>800)throw new AssertionError("Missed transition");
                    if(ms>=210 && StudioAudio.playing()==1 && state.scene().frame(ms).fade()>.1){
                        shot("starter-flash");next(850);
                    }
                }else if(step==3 && state!=null){
                    var frame=state.scene().frame(ClientStudio.position(state));
                    if(!frame.title().equals("Aurora") || frame.opacity()<.99 || frame.fade()>0 || StudioAudio.playing()!=1)
                        throw new AssertionError("Edited title or chime missing");
                    shot("starter-viewer");next(1300);
                }else if(step==4 && state!=null){
                    if(StudioAudio.playing()!=0)throw new AssertionError("Chime did not end");
                    next(100);
                }else if(step==5 && state==null)finish();
                return;
            }
            if(mode.equals("starters")){
                switch(step){
                    case 1 -> {
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-sequence"))return;
                        mc.options.guiScale().set(2);mc.resizeDisplay();next(11000);
                    }
                    case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1250);}
                    case 3 -> {
                        if(find(text("library"))==null)return;
                        requireClick(text("effects"));requireClick(text("titles"));requireClick(text("transitions"));
                        requireClick(text("audioBin"));next(550);
                    }
                    case 4 -> {
                        shot("starter-library");requireClick(text("introTitle"));requireClick(text("editText"));
                        mc.screen.children().stream().filter(MultiLineEditBox.class::isInstance).map(MultiLineEditBox.class::cast)
                            .findFirst().orElseThrow().setValue("Aurora");
                        requireClick(text("acceptEdit"));next(400);
                    }
                    case 5 -> {
                        requireClick(text("flash"));requireClick(text("chime"));next(2000);
                    }
                    case 6 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        if(bench.preview().cues().size()!=3 || !bench.preview().frame(1300).title().equals("Aurora"))
                            throw new AssertionError("Starter insertion failed");
                        requireClick(text("transport"));next(1200);
                    }
                    case 7 -> {
                        if(StudioAudio.playing()!=1)throw new AssertionError("Chime preview");
                        shot("starter-preview");requireClick(text("pause"));requireClick(text("showTo"));requireClick(text("fxAll"));next(400);
                    }
                    case 8 -> {if(!prepared("startShow"))return;requireClick(text("startShow"));confirm();next(300);}
                    case 9 -> {if(ClientStudio.active()!=null)next(3400);}
                    case 10 -> {requireClick(text("shortStop"));confirm();next(850);}
                    case 11 -> finish();
                }
                return;
            }
            if(mode.equals("space")){space(mc);return;}
            if(mode.equals("benchmark")){benchmark(mc);return;}
            if(mode.equals("library")){library(mc);return;}
            if(!mode.equals("sequence") && !mode.equals("reopen") && !mode.equals("soundedit") && !mode.equals("montage") && !mode.equals("palette") && mc.screen instanceof StudioWorkbench)ClientStudio.openLegacy(null);
            if(mode.equals("media") || mode.equals("viewer")){
                if(mode.equals("media") && step==5 && soundAdded && find("pulse.wav")!=null){
                    requireClick("pulse.wav");after=t+2000;return;
                }
                if(mode.equals("media") && step==9 && mc.screen instanceof StudioScreen && find(text("console"))!=null){
                    requireClick(text("console"));requireClick(text("rehearse"));after=t+1000;return;
                }
                media(mc);return;
            }
            if(mode.equals("actor") || mode.equals("performer")){actor(mc);return;}
            if(mode.equals("watcher")){
                var state=ClientStudio.active();
                if(ClientStudio.director || mc.screen instanceof HudInteractionScreen)throw new AssertionError("Viewer got controls");
                if(step==1 && mc.screen==null){System.out.println("STUDIO_GUEST_READY");next(300);}
                if(step==2 && state!=null && state.phase()==StudioRun.Phase.PAUSED && state.position()>0){
                    if(state.scene().cues().size()!=3)throw new AssertionError("Missing sequence layers");
                    if(state.scene().cues().stream().noneMatch(q->q.motion()!=null && q.motion().in().ms()>0 &&
                        q.motion().in().curve().ease()==dev.abros.rivet.core.StudioMotion.Ease.CUSTOM))throw new AssertionError("Missing animated transition");
                    // The director JVM starts only after the viewer has joined.
                    // Give the observed show its own bounded timeout after startup.
                    deadline=t+90000;
                    frozen=state.position();shot("watcher-before");next(300);
                }
                if(step==3 && state!=null && state.scene().cues().size()==4){
                    if(state.position()!=frozen || state.phase()!=StudioRun.Phase.PAUSED)throw new AssertionError("Update moved playhead");
                    shot("watcher-after");next(300);
                }
                if(step==4 && state!=null && state.scene().frame(ClientStudio.position(state)).fade()>.35f){
                    shot("watcher-dimming");step=39;after=t+180;
                }
                if(step==39 && state!=null && state.position()>0 && state.scene().frame(ClientStudio.position(state)).fade()>.999f){
                    var top=state.scene().cues().getLast();
                    if(top.keys()==null || top.keys().get(1).ms()!=1200)throw new AssertionError("Missing fade settings");
                    shot("watcher-black");step=40;after=t+200;
                }
                if(step==40 && state!=null && state.position()==0){step=4;next(200);}
                if(step==5 && state==null)next(200);
                if(step==6 && state!=null){
                    if(state.scene().cues().stream().anyMatch(c->c.command()!=null))throw new AssertionError("Command leaked to viewer");
                    next(200);
                }
                if(step==7 && state==null)finish();
                return;
            }
            if(mode.equals("palette")){
                if(step==1){
                    if(mc.screen!=null || !ServerMenuClient.supports("studio-sequence"))return;
                    mc.options.guiScale().set(2);mc.resizeDisplay();next(13000);
                }else if(step==2){mc.getConnection().sendCommand("rivet studio");next(1200);}
                else if(step==3){
                    if(find(text("fx.RIFT"))==null)return;
                    requireClick(text("fx.RIFT"));
                    var bench=(StudioWorkbench)mc.screen;
                    bench.keyPressed(org.lwjgl.glfw.GLFW.GLFW_KEY_RIGHT,0,0);
                    if(find(text("properties"))!=null)requireClick(text("properties"));
                    UiPalette.preview(0);next(1200);
                }else{
                    int i=step-4;
                    shot("studio-"+(AccessibilityScreen.highContrast()?"contrast-":"palette-")+i);
                    if(i+1==UiPalette.names().size()){UiPalette.reload();finish();}
                    else{UiPalette.preview(i+1);mc.resizeDisplay();next(350);}
                }
                return;
            }
            if(mode.equals("montage")){
                var root=java.nio.file.Path.of(System.getenv("RIVET_TEST_PROJECTS"));
                switch(step){
                    case 1 -> {
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-sequence"))return;
                        mc.options.guiScale().set(2);mc.resizeDisplay();next(1100);
                    }
                    case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1300);}
                    case 3 -> {
                        if(find(text("library"))==null)return;
                        mc.screen.onFilesDrop(java.util.List.of(root.resolve("last-sunset-v2.rivetstudio")));next(750);
                    }
                    case 4 -> {confirm();next(2200);}
                    case 5 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        if(ClientStudio.active()!=null || bench.preview().markers().size()!=15)
                            throw new AssertionError("Imported timeline missing anchors or autoplay");
                        var doc=StudioTemplate.readSequence(root.resolve("last-sunset-v2.rivetstudio"),mc.player.getUUID()).version(1);
                        var run=new StudioRun(doc,0,0);
                        int waits=0;
                        for(long at=0;!run.done() && at<=390000;at+=100){
                            var s=run.snapshot(at);
                            if(s.phase()==StudioRun.Phase.PAUSED){
                                if(s.position()==179000 && s.scene().frame(s.position()).fade()<.99f)
                                    throw new AssertionError("Missing cover at actor hold");
                                if(s.position()==378000 && s.scene().frame(s.position()).title().isBlank())
                                    throw new AssertionError("Missing final title");
                                run.control(s.run(),s.pass(),"resume",at);waits++;
                            }
                        }
                        if(!run.done() || waits!=7 || doc.playback().hasCommands())throw new AssertionError("Timeline rehearsal");
                        shot("sequence-sunset");requireClick(text("anchorList"));step=61;after=t+600;
                    }
                    case 61 -> {
                        shot("sequence-anchors");
                        var jump=mc.screen.children().stream().filter(c->c instanceof Button btn &&
                            btn.getMessage().getString().startsWith(StudioDesk.time(112000)+"   03")).map(Button.class::cast).findFirst().orElseThrow();
                        requireClick(jump.getMessage().getString());
                        if(((StudioWorkbench)mc.screen).position()!=112000)throw new AssertionError("Wrong chapter");
                        requireClick(text("library"));step=6;after=t+650;
                    }
                    case 6 -> {requireClick(text("export"));next(700);}
                    case 7 -> {requireClick(text("onlyMe"));next(1600);}
                    case 8 -> {
                        if(ClientStudio.active()==null || ClientStudio.active().scene().markers().size()!=15)
                            throw new AssertionError("Server project did not start");
                        if(mc.screen!=null || !ClientStudio.controlsBody() || ClientStudio.active().scene().camera()!=null)
                            throw new AssertionError("Private preview captured controls");
                        mc.setScreen(new HudInteractionScreen(false,null));
                        requireClick(text("shortStop"));confirm();next(1500);
                    }
                    case 9 -> {
                        if(!(mc.screen instanceof StudioWorkbench)){mc.getConnection().sendCommand("rivet studio");after=t+1000;return;}
                        mc.screen.onFilesDrop(java.util.List.of(root.resolve("arena-v2.rivetstudio")));next(650);
                    }
                    case 10 -> {confirm();next(2100);}
                    case 11 -> {
                        if(((StudioWorkbench)mc.screen).preview().markers().size()!=3 || ClientStudio.active()!=null)
                            throw new AssertionError("Independent arena timeline");
                        shot("sequence-arena");finish();
                    }
                }
                return;
            }
            if(mode.equals("soundedit")){
                String wav=java.util.Objects.requireNonNull(System.getenv("RIVET_TEST_SOUND"));
                switch(step){
                    case 1 -> {
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-sequence"))return;
                        mc.options.guiScale().set(2);mc.resizeDisplay();next(1200);
                    }
                    case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1500);}
                    case 3 -> {
                        if(find(text("library"))==null)return;
                        edit(0,wav);next(500);
                    }
                    case 4 -> {requireClick(wav);next(1800);}
                    case 5 -> {
                        requireClick(text("transformTime"));
                        edit(1,"4000");edit(2,"75");edit(3,"125");edit(4,"65");edit(5,"Voice");edit(6,"32");
                        requireClick(text("audioListener"));requireClick(text("music"));next(600);
                    }
                    case 6 -> {
                        shot("sequence-mixer");requireClick(text("acceptEdit"));
                        var bench=(StudioWorkbench)mc.screen;
                        var mix=bench.preview().cues().getFirst().mixer();
                        if(mix.origin()==null || mix.settings().speed()!=125 || mix.settings().duck()!=65 ||
                            !mix.speech() || mix.gain()!=75 || mix.settings().radius()!=32)throw new AssertionError("Sound settings");
                        bench.onClose();requireClick(text("transport"));next(850);
                    }
                    case 7 -> {
                        if(StudioAudio.playing()!=1)throw new AssertionError("Missing voice");
                        shot("sequence-waveform");finish();
                    }
                }
                return;
            }
            if(mode.equals("reopen")){
                String project=java.util.Objects.requireNonNull(System.getenv("RIVET_TEST_MONTAGE"));
                switch(step){
                    case 1 -> {
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-sequence"))return;
                        mc.options.guiScale().set(2);mc.resizeDisplay();next(1200);
                    }
                    case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1200);}
                    case 3 -> {if(find(text("library"))!=null){requireClick(text("library"));next(800);}}
                    case 4 -> {
                        if(find(project)==null){mc.screen.mouseScrolled(35,110,0,-1);after=t+200;return;}
                        requireClick(project);next(900);
                    }
                    case 5 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        var scene=bench.preview();
                        if(!project.equals(scene.name()) || scene.markers().isEmpty()
                            || scene.cues().stream().noneMatch(q->q.command()!=null)
                            || scene.cues().stream().noneMatch(q->Integer.valueOf(1).equals(q.pad()))
                            || scene.cues().stream().noneMatch(q->q.motion()!=null &&
                               q.motion().in().curve().ease()==dev.abros.rivet.core.StudioMotion.Ease.CUSTOM)
                            || ClientStudio.active()!=null)throw new AssertionError("Reopened montage differs");
                        requireClick(text("transport"));next(2100);
                    }
                    case 6 -> {
                        shot("sequence-reopen");requireClick(text("showTo"));requireClick(text("specific"));
                        if(find(text("goLive")).active)throw new AssertionError("Live before preparation");
                        step=73;
                    }
                    case 73 -> {
                        if(!prepared("goLive"))return;
                        if(!find(text("rehearse")).active || !find(text("goLive")).active)
                            throw new AssertionError("Host-only rehearsal or live disabled");
                        shot("host-only");requireClick(text("goLive"));confirm();step=70;after=t+2000;
                    }
                    case 70 -> {
                        if(ClientStudio.active()==null || ClientStudio.audience!=1 || !ClientStudio.commands.endsWith("1/1"))
                            throw new AssertionError("Host-only live command failed: "+ClientStudio.commands);
                        requireClick(text("editor"));step=71;after=t+500;
                    }
                    case 71 -> {StudioConsole.control("stop");step=72;after=t+900;}
                    case 72 -> {requireClick(text("library"));step=7;after=t+800;}
                    case 7 -> {
                        if(find(text("new"))==null)return;
                        requireClick(text("new"));requireClick(text("camCreate"));
                        requireClick(text("flight"));next(1300);
                    }
                    case 8 -> {
                        if(!(mc.screen instanceof StudioFlight flight) || flight.pose()==null)throw new AssertionError("Camera flight refused");
                        flight.mouseDragged(100,120,0,13.4,6.7);
                        flight.keyPressed(75,0,0);flight.keyReleased(75,0,0);
                        flight.onClose();
                        var pose=((StudioWorkbench)mc.screen).preview().camera().shots().getFirst().pose();
                        if(pose.yaw()==mc.player.getYRot())throw new AssertionError("Camera capture");
                        requireClick(text("showTo"));
                        requireClick(text("specific"));step=74;
                    }
                    case 74 -> {if(!prepared("startShow"))return;requireClick(text("startShow"));confirm();step=8;next(1800);
                    }
                    case 9 -> {
                        var run=ClientStudio.active();
                        if(run==null)return;
                        if(run.scene().camera()==null || run.scene().camera().shots().size()!=2 ||
                            StudioCamera.current(mc.gameRenderer.getMainCamera())==null)throw new AssertionError("Server camera roundtrip failed "+run.phase()+" "+run.position()+" "+run.scene().camera());
                        requireClick(text("shortStop"));confirm();next(800);
                    }
                    case 10 -> {if(ClientStudio.active()==null)finish();}
                }
                return;
            }
            if(mode.equals("sequence")){
                switch(step){
                    case 1 -> {
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-sequence"))return;
                        mc.options.guiScale().set(2);mc.resizeDisplay();
                        System.out.println("STUDIO_SHOW");
                        // Allow the vanilla server trust toast to clear for visual review.
                        next("1".equals(System.getenv("RIVET_STUDIO_CAPTURE"))?15000:1600);
                    }
                    case 2 -> {
                        if(!ClientStudio.available())return;
                        if("true".equals(System.getenv("RIVET_STUDIO_HUD_MATRIX"))){
                            if(hudFrames==null)hudFrames=VisualMatrixHarness.samples(1,0);
                            hudFrames.get(hudFrame).apply();
                            StudioHud.INSTANCE.reset();
                        }
                        mc.setScreen(new HudInteractionScreen(true,null));
                        step=102;after=t+350;
                    }
                    case 102 -> {
                        var hud=(HudInteractionScreen)mc.screen;
                        initialPanel=StudioHud.INSTANCE.bounds(hud.width,hud.height);
                        if(!hud.children().isEmpty() || !hud.mouseScrolled(initialPanel.x()+10,initialPanel.y()+9,0,-1))
                            throw new AssertionError("Expected inert, resizable director preview");
                        step=103;after=t+350;
                    }
                    case 103 -> {
                        var hud=(HudInteractionScreen)mc.screen;
                        var panel=StudioHud.INSTANCE.bounds(hud.width,hud.height);
                        if(panel.width()>=initialPanel.width())throw new AssertionError("Director scale");
                        int x=panel.x()+12,y=panel.y()+11;
                        hud.mouseClicked(x,y,0);hud.mouseDragged(x+100,y-160,0,100,-160);
                        hud.keyPressed(256,0,0);
                        if(!panel.equals(StudioHud.INSTANCE.bounds(hud.width,hud.height)))throw new AssertionError("Director drag cancellation");
                        hud.mouseClicked(x,y,0);hud.mouseDragged(x+100,y-160,0,100,-160);
                        hud.mouseReleased(x+100,y-160,0);
                        if(panel.equals(StudioHud.INSTANCE.bounds(hud.width,hud.height)))throw new AssertionError("Director drag");
                        hud.onClose();
                        if(ClientStudio.active()!=null)throw new AssertionError("Preview started show");
                        if(hudFrames!=null){
                            System.out.println("STUDIO_HUD_FRAME_OK "+hudFrames.get(hudFrame));
                            if(++hudFrame<hudFrames.size()){step=2;after=t+100;return;}
                            new VisualMatrixHarness.Frame(0,2,false,0).apply();
                        }
                        checkKeyLabels();
                        System.out.println("STUDIO_HUD_LAYOUT_OK");
                        mc.getConnection().sendCommand("rivet studio");step=3;after=t+1200;
                    }
                    case 3 -> {
                        if(find(text("fx.RIFT"))==null)return;
                        verifyStudioMenu(mc);
                        var timeline=(StudioWorkbench)mc.screen;
                        requireClick(text("camCreate"));
                        var camera=timeline.preview().camera();
                        if(camera==null || camera.shots().size()!=2 || !camera.shots().getFirst().pose().equals(StudioCamera.body())
                            || !camera.shots().getFirst().pose().equals(camera.shots().getLast().pose()))
                            throw new AssertionError("Camera endpoints");
                        cameraField(3,"137.1337");
                        if(timeline.preview().camera().shots().getFirst().pose().yaw()!=137.1337f)throw new AssertionError("Camera angle");
                        int cy=timeline.height-timeline.height/3+72;
                        timeline.mouseClicked(190,cy,0);timeline.mouseReleased(190,cy,0);
                        if(find(text("camCreate"))==null || find(text("camOptions"))==null || find(text("camInsert"))!=null)
                            throw new AssertionError("Adding a key must keep the timeline and inspector visible");
                        if(timeline.preview().camera().shots().size()!=3)throw new AssertionError("Missing camera key");
                        int old=timeline.preview().camera().shots().get(1).ms();
                        timeline.mouseClicked(190,cy,0);timeline.mouseDragged(215,cy,0,25,0);timeline.mouseReleased(215,cy,0);
                        if(timeline.preview().camera().shots().get(1).ms()<=old)throw new AssertionError("Camera key drag");
                        requireClick(text("undo"));requireClick(text("undo"));requireClick(text("undo"));requireClick(text("undo"));
                        if(timeline.preview().camera()!=null)throw new AssertionError("Camera undo");
                        edit(0,"");
                        if(!"editor".equals(System.getenv("RIVET_STUDIO_DEMO"))){
                            edit(1,java.util.Objects.requireNonNull(System.getenv("RIVET_TEST_MONTAGE")));
                            requireClick(text("acceptEdit"));
                            requireClick(text("groups"));requireClick(text("newGroup"));edit(0,"Blue");
                            requireClick("StudioGuest");requireClick(text("save"));requireClick("×");
                        }
                        requireClick(text("assetMenu"));requireClick(text("addFolder"));edit(0,"Intro");requireClick(text("addFolder"));
                        requireClick(text("assetMenu"));requireClick(text("addFolder"));edit(0,"Sky");requireClick(text("addFolder"));
                        var rift=find(text("fx.RIFT"));var folder=find("Sky");
                        if(rift==null || folder==null)throw new AssertionError("Missing folders");
                        var screen=mc.screen;
                        screen.mouseClicked(rift.getX()+6,rift.getY()+5,0);
                        screen.mouseDragged(folder.getX()+6,folder.getY()+5,0,0,-38);
                        screen.mouseReleased(folder.getX()+6,folder.getY()+5,0);
                        if(screen.children().stream().filter(c->c instanceof Button button && button.getMessage().getString().equals(text("fx.RIFT"))).count()!=2)
                            throw new AssertionError("Shortcut missing");
                        var shortcut=find(text("fx.RIFT"));
                        screen.mouseClicked(shortcut.getX()+6,shortcut.getY()+5,0);
                        int row=find(text("lane")+" 1").getY()+5;
                        screen.mouseDragged(153,row,0,120,230);
                        screen.mouseReleased(153,row,0);
                        next(400);
                    }
                    case 4 -> {
                        var screen=mc.screen;
                        screen.mouseClicked(screen.width*.35,screen.height*.67+33,0);
                        screen.mouseReleased(screen.width*.35,screen.height*.67+33,0);
                        int row=find(text("lane")+" 1").getY()+5;
                        screen.mouseClicked(screen.width*.28,row,0);
                        screen.mouseReleased(screen.width*.28,row,0);
                        var bench=(StudioWorkbench)screen;
                        var before=bench.preview().cues().getFirst().effect();
                        if(!bench.mouseClicked(305,180,0) || !bench.mouseDragged(274,155,0,-31,-25)
                            || !bench.mouseReleased(274,155,0) || !bench.mouseScrolled(274,155,0,1))
                            throw new AssertionError("Missing world controls");
                        var effect=bench.preview().cues().getFirst().effect();
                        if(effect.anchor().equals(before.anchor()) || effect.placement().width()<=before.placement().width())
                            throw new AssertionError("Effect did not move");
                        requireClick("E");
                        bench.keyPressed(org.lwjgl.glfw.GLFW.GLFW_KEY_Z,0,0);
                        bench.mouseClicked(305,180,0);bench.mouseDragged(322,193,0,17,13);bench.mouseReleased(322,193,0);
                        var rotated=bench.preview().cues().getFirst().effect();
                        if(rotated.placement().roll()!=17 || !rotated.anchor().equals(effect.anchor()))
                            throw new AssertionError("World rotation constraint");
                        step=60;after=t+350;
                    }
                    case 60 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        var screen=mc.screen;
                        shot("sequence-rotate");requireClick(text("undo"));requireClick("W");
                        requireClick("+ "+text("anchor"));
                        var prior=bench.preview().markers().getFirst();
                        double x=screen.width*.35;
                        bench.mouseClicked(x+14,395,0);bench.mouseDragged(x+34,395,0,20,0);bench.mouseReleased(x+34,395,0);
                        var moved=bench.preview().markers().getFirst();
                        if(moved<=prior)throw new AssertionError("Anchor drag failed");
                        requireClick(text("undo"));
                        if(bench.preview().markers().getFirst()!=prior.intValue())throw new AssertionError("Anchor undo");
                        requireClick(text("redo"));
                        if(bench.preview().markers().getFirst()!=moved.intValue())throw new AssertionError("Anchor redo");
                        bench.mouseClicked(x+34,395,0);bench.mouseDragged(x+54,395,0,20,0);
                        bench.keyPressed(org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE,0,0);
                        bench.mouseReleased(x+54,395,0);
                        if(bench.preview().markers().getFirst()!=moved.intValue())throw new AssertionError("Anchor cancellation");
                        step=5;after=t+1600;
                    }
                    case 5 -> {
                        shot("sequence-anchor");
                        if("editor".equals(System.getenv("RIVET_STUDIO_DEMO"))){
                            edit(0,"prism");next(800);return;
                        }
                        var bench=(StudioWorkbench)mc.screen;
                        var original=bench.preview();
                        requireClick(text("split"));
                        var parts=bench.preview();
                        if(parts.cues().size()!=2 || !parts.frame(6000).equals(original.frame(6000)))
                            throw new AssertionError("Discontinuous split");
                        requireClick(text("undo"));
                        if(!bench.preview().equals(original))throw new AssertionError("Cut undo");
                        int row=find(text("lane")+" 1").getY()+5;
                        bench.mouseClicked(181,row+1,0);bench.mouseDragged(274,row+24,0,93,23);bench.mouseReleased(274,row+24,0);
                        if(bench.preview().cues().getFirst().start()!=original.markers().getFirst().intValue())
                            throw new AssertionError("Clip did not snap to anchor");
                        requireClick(text("undo"));
                        if(!bench.preview().equals(original))throw new AssertionError("Move undo");
                        bench.mouseClicked(35,row,1);requireClick(text("removeLane"));confirm();
                        if(!bench.preview().cues().isEmpty())throw new AssertionError("Delete populated track");
                        requireClick(text("undo"));
                        if(!bench.preview().equals(original))throw new AssertionError("Track deletion undo");
                        bench.mouseClicked(10,row,0);bench.mouseDragged(10,row+24,0,0,24);bench.mouseReleased(10,row+24,0);
                        if(find(text("lane")+" 1").getY()<=find(text("lane")+" 2").getY())throw new AssertionError("Track priority");
                        requireClick(text("undo"));
                        bench.mouseClicked(10,row+48,1);requireClick(text("removeLane"));
                        if(find(text("lane")+" 3")!=null)throw new AssertionError("Delete track");
                        requireClick(text("undo"));
                        edit(0,"prism");next(800);
                    }
                    case 6 -> {shot("sequence-filter");requireClick("Призма");edit(0,"");next(1800);}
                    case 7 -> {
                        requireClick(text("entrance"));
                        if(find(text("styleNONE"))!=null){
                            requireClick(text("styleNONE"));requireClick(text("styleFADE"));
                        }
                        requireClick(text("motionCurve"));step=54;after=t+450;
                    }
                    case 54 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        bench.mouseClicked(339,387,0);bench.mouseDragged(246,391,0,-93,4);bench.mouseReleased(246,391,0);
                        if(bench.preview().cues().stream().noneMatch(q->q.motion()!=null &&
                            q.motion().in().curve().ease()==dev.abros.rivet.core.StudioMotion.Ease.CUSTOM))throw new AssertionError("Curve drag");
                        next(450);
                    }
                    case 55 -> {
                        shot("sequence-curve");requireClick(text("toTracks"));
                        var bench=(StudioWorkbench)mc.screen;
                        requireClick(text("setKey"));
                        bench.mouseClicked(258,379,0);bench.mouseReleased(258,379,0);
                        requireClick(text("setKey"));
                        if(bench.preview().cues().stream().noneMatch(q->q.motion()!=null && q.motion().keys().size()==2))
                            throw new AssertionError("Two keys on ruler");
                        requireClick(text("prevKey"));requireClick(text("motionCurve"));
                        requireClick(text("fromClip"));step=59;after=t+450;
                    }
                    case 59 -> {
                        if(find(text("toTracks"))==null)throw new AssertionError("Graph lost key during playback");
                        requireClick(text("pause"));requireClick(text("toTracks"));requireClick(text("nextKey"));
                        shot("sequence-keys");requireClick(text("undo"));requireClick(text("undo"));
                        requireClick(text("transport"));step=8;after=t+1800;
                    }
                    case 8 -> {
                        requireClick(text("pause"));shot("sequence");
                        if("editor".equals(System.getenv("RIVET_STUDIO_DEMO"))){
                            if("1".equals(System.getenv("RIVET_REHEARSAL_TEST"))){
                                var bench=(StudioWorkbench)mc.screen;
                                if(!bench.localPause())throw new AssertionError("Local pause missing");
                                requireClick(text("allLayers"));requireClick(text("playerRehearsal"));
                                if(!bench.running()||!bench.children().isEmpty())throw new AssertionError("Rehearsal chrome");
                                bench.keyPressed(32,0,0);
                                if(!bench.localPause())throw new AssertionError("Rehearsal pause missing");
                                step=101;after=t+500;return;
                            }
                            done=true;
                            System.out.println("RIVET_STUDIO_OK editor");
                            return;
                        }
                        next(600);
                    }
                    case 101 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        if(bench.pausedTime()<300)throw new AssertionError("Rehearsal pause clock");
                        bench.keyPressed(32,0,0);
                        if(!bench.running()||bench.pausedTime()!=0)throw new AssertionError("Rehearsal resume");
                        bench.keyPressed(256,0,0);
                        if(mc.screen!=bench||bench.children().isEmpty()||bench.running())throw new AssertionError("Rehearsal exit");
                        done=true;System.out.println("RIVET_STUDIO_OK editor rehearsal");
                    }
                    case 9 -> {
                        requireClick(text("showTo"));
                        if(find(text("startShow")).active)throw new AssertionError("No start before preflight");
                        requireClick(text("fxAll"));
                        if(find("StudioAuthor")!=null || find("StudioGuest")!=null || find(text("startShow")).active)throw new AssertionError("Open audience");
                        requireClick(text("myRole"));requireClick(text("roleDirector"));
                        requireClick(text("roleViewer"));requireClick(text("roleActor"));
                        requireClick(text("backToCast"));
                        requireClick(text("exceptions"));
                        requireClick("StudioGuest");
                        if(find(text("viewOptions")).active || find(text("startShow")).active)
                            throw new AssertionError("Excluded viewer must be off while late arrivals remain eligible");
                        requireClick("StudioGuest");requireClick(text("specific"));
                        if(find(text("startShow")).active)throw new AssertionError("Host-only preflight skipped");
                        requireClick("StudioGuest");requireClick(text("viewOptions"));requireClick(text("roleActor"));
                        requireClick(text("backToCast"));requireClick(text("fxAll"));requireClick(text("exceptions"));next(600);
                    }
                    case 77 -> {if(ClientStudio.active()!=null)step=10;}
                    case 10 -> {
                        if(ClientStudio.active()==null){
                            if(find(text("startShow"))!=null){if(!prepared("startShow"))return;shot("sequence-audience");requireClick(text("startShow"));confirm();step=77;}
                            after=t+600;return;
                        }
                        if(!ClientStudio.controlsBody() || ClientStudio.active().scene().camera()!=null)
                            throw new AssertionError("Author lost actor control");
                        System.out.println("RIVET_AUTHOR_ACTOR_OK");
                        shot("sequence-hud");
                        mc.screen.onClose();step=52;after=t+400;
                    }
                    case 52 -> {
                        if(mc.screen!=null)throw new AssertionError("Mouse capture");
                        shot("sequence-playfield");
                        var oldKey=RivetHud.INTERACT.getKey();
                        try{
                            RivetHud.INTERACT.setKey(com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM.getOrCreate(72));
                            net.minecraft.client.KeyMapping.resetMapping();
                            net.minecraft.client.KeyMapping.click(RivetHud.INTERACT.getKey());
                            RivetHud.tick();
                            if(!(mc.screen instanceof HudInteractionScreen cursor) || cursor.layoutEditing()
                                || find(text("nextAnchor"))==null)throw new AssertionError("Director cursor");
                            cursor.keyPressed(72,0,0);
                            if(mc.screen!=null)throw new AssertionError("HUD cursor toggle");
                            net.minecraft.client.KeyMapping.click(RivetHud.INTERACT.getKey());
                            RivetHud.tick();
                        }finally{RivetHud.INTERACT.setKey(oldKey);net.minecraft.client.KeyMapping.resetMapping();}
                        step=53;after=t+400;
                    }
                    case 53 -> {
                        requireClick(text("nextAnchor"));requireClick(text("editor"));step=11;after=t+700;
                    }
                    case 11 -> {
                        var state=ClientStudio.active();
                        if(state==null || state.phase()!=StudioRun.Phase.PAUSED || state.position()<=0
                            || state.scene().cues().size()!=3)throw new AssertionError("Sequence anchor");
                        if(ClientStudio.stage.isBlank())throw new AssertionError("Director stage missing");
                        shot("sequence-live");edit(0,text("fade"));requireClick(text("fade"));edit(0,"");
                        edit(2,"500");requireClick(text("acceptEdit"));
                        var fadeFields=mc.screen.children().stream().filter(EditBox.class::isInstance).map(EditBox.class::cast).toList();
                        if(!fadeFields.get(2).getValue().equals("500") || !fadeFields.get(5).getValue().equals("125"))
                            throw new AssertionError("Short fade inspector lost its timing");
                        edit(2,"4000");edit(6,"1000");
                        edit(5,"1200");requireClick(text("acceptEdit"));step=50;after=t+400;
                    }
                    case 50 -> {
                        shot("sequence-fade");
                        requireClick(text("fxAudience")+" · "+text("fxAll"));requireClick("Blue");
                        // Move the fourth track above both the title and the screen effect.
                        mc.options.guiScale().set(1);mc.resizeDisplay();
                        var desk=mc.screen;
                        int y=find(text("lane")+" 4").getY()+5;
                        if(find(text("lane")+" 1")==null || find(text("lane")+" 1").getY()!=y-77)
                            throw new AssertionError("Increasing viewport height must reveal the first track");
                        desk.mouseClicked(10,y,0);desk.mouseDragged(10,y-72,0,0,-72);desk.mouseReleased(10,y-72,0);
                        mc.options.guiScale().set(2);mc.resizeDisplay();
                        step=12;after=t+1600;
                    }
                    case 12 -> {shot("sequence-group");requireClick(text("publishEdit"));next(1300);}
                    case 13 -> {
                        if(ClientStudio.active().scene().cues().size()!=3)throw new AssertionError("Group layer visible to director");
                        requireClick(text("transport"));step=40;after=t+2000;
                    }
                    case 40 -> {requireClick(text("pause"));next(600);}
                    case 41 -> {requireClick(text("prevAnchor"));next(500);}
                    case 42 -> {requireClick(text("prevAnchor"));step=14;after=t+800;}
                    case 14 -> {
                        if(ClientStudio.active().position()!=0)throw new AssertionError("Previous");
                        StudioConsole.control("stop");next(700);
                    }
                    case 15 -> {mc.options.guiScale().set(3);mc.resizeDisplay();next(600);}
                    case 16 -> {shot("sequence-3");mc.options.guiScale().set(1);mc.resizeDisplay();next(600);}
                    case 17 -> {shot("sequence-1");mc.options.guiScale().set(2);mc.resizeDisplay();next(600);}
                    case 18 -> {
                        shot("sequence-2");
                        mc.screen.mouseClicked(271,484,1);
                        requireClick(text("saveComposition"));edit(0,montage);
                        requireClick(text("saveComposition"));step=56;after=t+1300;
                    }
                    case 56 -> {
                        edit(0,montage);
                        requireClick(montage);next(800);
                    }
                    case 57 -> {
                        var bench=(StudioWorkbench)mc.screen;
                        if(bench.preview().cues().size()!=5){
                            shot("failed-reinsert");
                            throw new AssertionError("Reinsert saved material "+bench.preview().cues().size());
                        }
                        shot("sequence-composition");requireClick(text("undo"));edit(0,"");
                        if(bench.preview().cues().size()!=4)throw new AssertionError("Undo composition");
                        bench.mouseClicked(280,484,0);bench.mouseReleased(280,484,0);
                        if(find(text("startMode")+" · "+text("timeline"))==null)requireClick(text("playSettings"));
                        requireClick(text("startMode")+" · "+text("timeline"));
                        requireClick(text("hotAction")+" 1");
                        if(bench.preview().cues().stream().noneMatch(q->Integer.valueOf(1).equals(q.pad())))throw new AssertionError("Missing pad");
                        step=19;after=t+1400;
                    }
                    case 19 -> {
                        mc.screen.onFilesDrop(java.util.List.of(java.nio.file.Path.of(System.getenv("RIVET_TEST_MATERIAL"))));next(900);
                    }
                    case 20 -> {confirm();next(1100);}
                    case 21 -> {
                        var upload=java.nio.file.Path.of(System.getenv("RIVET_TEST_MATERIAL")).getFileName().toString();
                        edit(0,upload);if(find("Призма · "+upload)==null)throw new AssertionError("Uploaded material absent");
                        shot("sequence-upload");
                        edit(0,text("command"));requireClick(text("prevAnchor"));requireClick(text("prevAnchor"));
                        requireClick(text("command"));edit(0,"/sco");
                        mc.screen.keyPressed(org.lwjgl.glfw.GLFW.GLFW_KEY_TAB,0,0);
                        if(mc.screen.children().stream().noneMatch(widget->widget instanceof EditBox box && box.getValue().equals("/scoreboard ")))
                            throw new AssertionError("Tab completion");
                        edit(0,"/sco");step=51;after=t+400;
                    }
                    case 51 -> {
                        shot("sequence-suggest");requireClick("/scoreboard ");
                        edit(0,"/scoreboard players add StudioGuest studio_test 1");requireClick(text("insert"));step=22;after=t+1600;
                    }
                    case 22 -> {requireClick(text("showTo"));requireClick(text("fxAll"));step=76;}
                    case 76 -> {if(!prepared("goLive"))return;requireClick(text("goLive"));step=22;next(800);}
                    case 23 -> {confirm();next(2300);}
                    case 24 -> {
                        if(ClientStudio.active()==null || !ClientStudio.commands.endsWith("1/1"))throw new AssertionError("Command failed: "+ClientStudio.commands);
                        var action=mc.screen.children().stream().filter(c->c instanceof Button button && button.getMessage().getString().startsWith("1 · "))
                            .map(Button.class::cast).findFirst().orElseThrow();
                        shot("sequence-buttons");requireClick(action.getMessage().getString());step=58;after=t+600;
                    }
                    case 58 -> {
                        if(ClientStudio.active().pad()!=1)throw new AssertionError("Pad trigger");
                        requireClick(text("prevAnchor"));step=25;after=t+700;
                    }
                    case 25 -> {requireClick(text("transport"));next(700);}
                    case 26 -> {
                        if(!ClientStudio.commands.endsWith("1/1"))throw new AssertionError("Replay");
                        requireClick(text("shortStop"));confirm();next(1000);
                    }
                    case 27 -> finish();
                }
                return;
            }
            if(mode.equals("show")){
                switch(step){
                    case 1 -> {
                        if(mc.screen!=null || !ServerMenuClient.supports("studio-fx"))return;
                        mc.options.guiScale().set(2);mc.resizeDisplay();
                        System.out.println("STUDIO_SHOW");next(1800);
                    }
                    case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1300);}
                    case 3 -> {
                        if(find(text("new"))==null)return;
                        mc.screen.onFilesDrop(java.util.List.of(java.nio.file.Path.of(System.getenv("RIVET_STUDIO_PILOT"))));
                        next(2000);
                    }
                    case 4 -> {
                        if ("editor".equals(System.getenv("RIVET_STUDIO_DEMO"))) {
                            var desk=new StudioDesk(mc.screen.width,mc.screen.height,2,false);
                            int x=desk.pixel(3500,0,18000);
                            mc.screen.mouseClicked(x,desk.ruler+6,0);
                            mc.screen.mouseReleased(x,desk.ruler+6,0);
                            next(800);
                        } else {requireClick(text("preview"));next(2500);}
                    }
                    case 5 -> {
                        if ("editor".equals(System.getenv("RIVET_STUDIO_DEMO"))) {
                            if (!(mc.screen instanceof StudioScreen))return;
                        } else if(ClientStudio.active()==null)return;
                        shot("show");System.out.println("RIVET_STUDIO_OK show");done=true;
                    }
                }
                return;
            }
            if(mode.equals("arena")){arena(mc);return;}
            if(mode.equals("pilot")){pilot(mc);return;}
            if(mode.equals("worldfx") || mode.equals("observer")){worldFx(mc);return;}
            if(mode.equals("operator")){operator(mc);return;}
            if(mode.equals("cast") || mode.equals("handoff") || mode.equals("spectator")){cast(mc);return;}
            if(mode.equals("desk")){desk(mc);return;}
            if(mode.equals("flight")){flight(mc);return;}
            if(mode.equals("camera")){camera(mc);return;}
            if(mode.equals("timeline")){timeline(mc);return;}
            var state=ClientStudio.active();
            if(mode.equals("guest") || mode.equals("disabled")) {
                if(step==1 && mc.screen==null && ServerMenuClient.supports("studio")){
                    var previous=dev.abros.rivet.network.Protocol.featureState;
                    dev.abros.rivet.network.Protocol.featureState=j->{
                        if("guest-denied".equals(Json.opt(j,"request","")))denied="FORBIDDEN".equals(Json.opt(j,"code",""));
                        previous.accept(j);
                    };
                    var probe=new com.google.gson.JsonObject();
                    probe.addProperty("action","studio");probe.addProperty("op","play");
                    probe.addProperty("request","guest-denied");
                    ServerMenuClient.request(probe);
                    next(100);
                }
                if(step==2 && denied){
                    if(mode.equals("disabled")){
                        if(ServerMenuClient.module("studio"))throw new AssertionError("studio enabled");
                        finish();return;
                    }
                    System.out.println("STUDIO_GUEST_READY");next(100);return;}
                if(step==3 && state!=null && state.phase()==StudioRun.Phase.PLAYING && state.position()<500)next(100);
                if(step==4 && state!=null && state.phase()==StudioRun.Phase.PAUSED){
                    run=state.run();frozen=state.position();mc.level.disconnect();mc.disconnect();
                    rejoin=true;next(800);return;
                }
                if(step==5 && state!=null){
                    if(!run.equals(state.run()) || state.position()!=frozen || state.phase()!=StudioRun.Phase.PAUSED)
                        throw new AssertionError("Rejoin lost pause");
                    System.out.println("STUDIO_REJOIN_OK");next(100);return;
                }
                if(step==6 && state!=null && state.phase()==StudioRun.Phase.WAITING)next(100);
                if(step==7 && state!=null && state.pass()==1 && state.position()>1600){shot("guest");next(500);}
                if(step==8 && state==null)finish();
                return;
            }
            switch(step) {
                case 1 -> {if(mc.screen==null && ServerMenuClient.supports("studio")){
                    mc.getConnection().sendCommand("rivet studio");next(1500);
                }}
                case 2 -> {if(find(text("demo"))!=null){
                    shot("library");
                    if(mode.equals("seed"))build();
                    else {
                        if(!click("Studio 01"))return;
                    }
                    next(2000);
                }}
                case 3 -> {if(find(text("setup"))!=null)requireClick(text("setup"));if(find(text("preview"))!=null) {
                    if(mode.equals("seed")){
                        if(frames==null)frames=VisualMatrixHarness.samples(1,0);
                        if(frame>0){UiGeometryHarness.verify(mc.screen);shot("matrix-"+frame);}
                        if(frame<frames.size()){
                            frames.get(frame++).apply();after=t+300;return;
                        }
                        if(frame==frames.size()){frames.get(2).apply();frame++;after=t+500;return;}
                    }
                    shot("editor");
                    if(mode.equals("seed")) {
                        var first=find("1  "+text("scene")+" 1");
                        if(first==null)throw new AssertionError("first scene");
                        int x=first.getX()+first.getWidth()+10,y=first.getY()+8;
                        for(int i=0;i<2;i++){
                            int a=y+24*i,b=y+24*(1-i);
                            mc.screen.mouseClicked(x,a,0);mc.screen.mouseDragged(x,b,0,0,b-a);mc.screen.mouseReleased(x,b,0);
                        }
                        next(2000);
                    } else {
                        requireClick(text("preview"));next(1200);
                    }
                }}
                case 4 -> {
                    if(mode.equals("seed")) {click(text("library"));next(1200);}
                    else if(state!=null){
                        System.out.println("STUDIO_SOLO");
                        mc.getConnection().sendCommand("rivet studio reset");next(1000);
                    }
                }
                case 5 -> {
                    if(mode.equals("seed")){if(find(text("demo"))!=null)finish();}
                    else if(state==null){mc.getConnection().sendCommand("rivet studio");next(700);}
                }
                case 6 -> {if(click(text("solo")))next(600);}
                case 7 -> {if(click(text("play")))next(1500);}
                case 8 -> {if(state!=null){shot("title");mc.getConnection().sendCommand("rivet studio");next(600);}}
                case 9 -> {if(click(text("pause")))next(7000);}
                case 10 -> {if(state!=null && state.phase()==StudioRun.Phase.PAUSED){shot("pause");click(text("resume"));next(600);}}
                case 11 -> {if(state!=null && state.phase()==StudioRun.Phase.WAITING){click(text("next"));mc.setScreen(null);next(1200);}}
                case 12 -> {if(state!=null && state.pass()==1 && state.position()>1600){shot("second");next(500);}}
                case 13 -> {if(state==null){mc.getConnection().sendCommand("rivet studio");next(800);}}
                case 14 -> {if(click("2  "+text("scene")+" 2"))next(200);}
                case 15 -> {if(find(text("solo"))!=null || click("+ StudioGuest"))next(200);}
                case 16 -> {if(click(text("preview")))next(1500);}
                case 17 -> {if(state!=null && state.pass()==1 && state.position()>1200){
                    mc.getConnection().sendCommand("rivet studio reset");next(600);
                }}
                case 18 -> {
                    if(state!=null)throw new AssertionError("Emergency reset failed");
                    mc.getConnection().sendCommand("rivet studio");next(800);
                }
                case 19 -> {if(click(text("preview")))next(800);}
                case 20 -> {if(state!=null){System.out.println("STUDIO_REVOKE_NOW");next(1200);}}
                case 21 -> {
                    if(state!=null)throw new AssertionError("Revocation did not stop show");
                    finish();
                }
            }
        } catch(Throwable failure) {
            System.out.println("RIVET_STUDIO_FAILED "+step);
            UiCaptureHarness.failure(mode,step);
            failure.printStackTrace();done=true;mc.stop();
        }
    }

    private static StudioProject.Cue originalSpatial,movedSpatial;
    private static int editHead;
    private static void space(Minecraft mc){
        mc.getToasts().clear();
        switch(step){
            case 1 -> {
                if(mc.screen!=null || !ServerMenuClient.supports("studio-sequence"))return;
                mc.options.guiScale().set(2);mc.resizeDisplay();next(800);
            }
            case 2 -> {mc.getConnection().sendCommand("rivet studio");next(1300);}
            case 3 -> {
                if(find(text("fx.RIFT"))==null)return;
                requireClick(text("fx.RIFT"));next(2000);
            }
            case 4 -> {shot("space-timeline");requireClick(text("onlyMe"));next(900);}
            case 5 -> {
                if(ClientStudio.active()==null || mc.screen!=null)return;
                if(!StudioWorldEdit.cursor())throw new AssertionError("Owner walk did not provide editing");
                next(1000);
            }
            case 6 -> {
                if(!(mc.screen instanceof StudioWorldEdit edit))throw new AssertionError("Missing world editor "+mc.screen);
                var b=StudioWorldEdit.editor();
                originalSpatial=b.worldCue();editHead=b.position();
                if(originalSpatial==null || originalSpatial.effect().anchor()==null)throw new AssertionError("Missing selection");
                if((UiKit.text()>>>24)!=255)throw new AssertionError("Transparent playhead in dark theme");
                shot("space-start");
                var marker=edit.projected(originalSpatial);
                if(marker==null)throw new AssertionError("Missing world pivot");
                edit.mouseClicked(marker.x(),marker.y(),0);
                edit.mouseDragged(marker.x()+24,marker.y(),0,24,0);
                edit.mouseReleased(marker.x()+24,marker.y(),0);
                movedSpatial=b.worldCue();
                if(movedSpatial==null || movedSpatial.equals(originalSpatial) || b.position()!=editHead)
                    throw new AssertionError("World drag missed or clock advanced");
                edit.keyPressed(90,0,2);
                if(!originalSpatial.equals(b.worldCue()))throw new AssertionError("One drag one undo");
                edit.keyPressed(89,0,2);
                if(!movedSpatial.equals(b.worldCue()))throw new AssertionError("Redo mismatch");
                requireClick(text("spaceKey"));next(450);
            }
            case 7 -> {
                var b=StudioWorldEdit.editor();var edit=(StudioWorldEdit)mc.screen;
                edit.mouseScrolled(100,120,0,1);
                var q=b.worldCue();
                if(StudioSpatial.times(q).size()!=1 || q.motion().value(StudioMotion.Channel.SCALE,q.sourceTime(editHead))<=100)
                    throw new AssertionError("Unexpected key time or value");
                movedSpatial=q;
                shot("space-key");
                var trim=new StudioSequence.Clip(q,null).resize(q.start()+100,q.duration()-100,true).cue();
                if(!StudioSpatial.times(trim).contains(editHead))throw new AssertionError("Trim displaced key");
                var pivot=edit.projected(q);
                edit.mouseClicked(pivot.x(),pivot.y(),0);
                edit.mouseDragged(pivot.x()+20,pivot.y(),0,20,0);
                edit.keyPressed(256,0,0);
                edit.mouseReleased(pivot.x()+20,pivot.y(),0);
                if(!q.equals(b.worldCue()))throw new AssertionError("Escape committed drag");
                int middle=b.worldScene().length()/2;
                int x=edit.ruler(editHead),y=edit.height-39;
                edit.mouseClicked(x,y,0);
                edit.mouseDragged(edit.ruler(middle),y,0,edit.ruler(middle)-x,0);
                edit.mouseReleased(edit.ruler(middle),y,0);
                if(b.position()!=middle)throw new AssertionError("World timeline drag "+b.position());
                edit.mouseClicked(edit.ruler(0),edit.height-39,0);
                edit.mouseReleased(edit.ruler(0),edit.height-39,0);
                if(b.position()!=0)throw new AssertionError("Scrub");
                requireClick(text("nextKey"));
                if(b.position()!=editHead)throw new AssertionError("Next key");
                edit.keyPressed(68,0,2);
                if(b.worldScene().cues().size()!=2)throw new AssertionError("Duplicate");
                edit.keyPressed(261,0,0);
                if(b.worldScene().cues().size()!=1)throw new AssertionError("Delete");
                edit.keyPressed(256,0,0);
                if(mc.screen!=null || !StudioWorldEdit.cursor())throw new AssertionError("Walk and return");
                requireClick(text("spaceFlight"));next(1400);
            }
            case 8 -> {
                if(StudioWorldEdit.camera()==null)throw new AssertionError("Missing editor camera");
                mc.screen.keyPressed(256,0,0);
                UiPalette.preview(UiPalette.names().indexOf("Sky Light"));
                mc.options.guiScale().set(3);mc.resizeDisplay();next(550);
            }
            case 9 -> {
                if((UiKit.text()>>>24)!=255)throw new AssertionError("Transparent playhead in light theme");
                shot("space-compact");
                requireClick(text("materials"));next(500);
            }
            case 10 -> {
                shot("space-materials");
                requireClick(text("fx.PULSE"));next(800);
            }
            case 11 -> {
                var b=StudioWorldEdit.editor();
                if(b.worldScene().cues().size()!=2 || b.worldCue().effect().type()!=StudioEffect.Type.PULSE)
                    throw new AssertionError("Library insert");
                b.worldHistory(false);b.worldSelect(movedSpatial.id());UiPalette.reload();
                mc.options.guiScale().set(1);mc.resizeDisplay();next(500);
            }
            case 12 -> {shot("space-wide");requireClick(text("editor"));next(1700);}
            case 13 -> {
                var b=(StudioWorkbench)mc.screen;
                if(b.position()!=editHead || !movedSpatial.equals(b.worldCue()) || StudioWorldEdit.local() || ClientStudio.active()!=null)
                    throw new AssertionError("Lost selection, time or edits");
                b.worldHistory(false);
                if(b.worldScene().cues().size()!=2)throw new AssertionError("Undo delete");
                b.worldHistory(false);
                if(b.worldScene().cues().size()!=1 || !movedSpatial.equals(b.worldCue()))throw new AssertionError("Undo duplicate");
                b.worldHistory(false);
                if(movedSpatial.equals(b.worldCue()))throw new AssertionError("Lost history");
                b.worldHistory(true);
                if(!b.worldCue().equals(movedSpatial))throw new AssertionError("Lost redo");
                mc.options.guiScale().set(2);mc.resizeDisplay();next(500);
            }
            case 14 -> {requireClick(text("onlyMe"));next(900);}
            case 15 -> {
                if(ClientStudio.active()==null || mc.screen!=null)return;
                if(!StudioWorldEdit.cursor())throw new AssertionError("Reentry");
                requireClick(text("materials"));next(600);
            }
            case 16 -> {shot("space-files");requireClick("Crystal.glb");next(1700);}
            case 17 -> {
                var b=StudioWorldEdit.editor();var edit=(StudioWorldEdit)mc.screen;
                var q=b.worldCue();
                if(q==null || q.effect()==null || !q.effect().model())throw new AssertionError("Missing model "+b.worldStatus());
                shot("space-model");
                var marker=edit.projected(q);
                edit.keyPressed(82,0,0);edit.keyPressed(90,0,0);
                edit.mouseClicked(marker.x(),marker.y(),0);
                edit.mouseDragged(marker.x()+24,marker.y(),0,24,0);
                edit.mouseReleased(marker.x()+24,marker.y(),0);
                if(StudioSpatial.depth(b.worldCue(),b.position())<=StudioSpatial.depth(q,b.position()))throw new AssertionError("GLB depth");
                movedSpatial=b.worldCue();
                edit.keyPressed(90,0,2);
                if(!q.equals(b.worldCue()))throw new AssertionError("GLB undo");
                edit.keyPressed(89,0,2);
                requireClick(text("materials"));next(800);
            }
            case 18 -> {requireClick(text("chime"));next(1400);}
            case 19 -> {
                var b=StudioWorldEdit.editor();var edit=(StudioWorldEdit)mc.screen;
                var sound=b.worldCue();
                if(sound==null || sound.sound()==null || StudioSpatial.origin(sound)==null)throw new AssertionError("Spatial audio");
                var start=StudioSpatial.center(sound,b.position());
                requireClick(text("spaceKey"));
                var first=b.worldCue();
                int at=b.position()+500;
                var target=start.add(2,0,0);
                var moving=StudioSpatial.move(first,at,target,true);
                if(StudioSpatial.center(moving,at).distanceTo(target)>.001 ||
                    StudioSpatial.center(moving,b.position()).distanceTo(start)>.001)throw new AssertionError("Audio path");
                edit.keyPressed(90,0,2);edit.keyPressed(90,0,2);
                b.worldSelect(movedSpatial.id());
                requireClick(text("editor"));next(2200);
            }
            case 20 -> {
                var b=(StudioWorkbench)mc.screen;
                if(!movedSpatial.equals(b.worldCue()))throw new AssertionError("GLB redo");
                if(!b.worldStatus().equals(text("saved")))throw new AssertionError("GLB save "+b.worldStatus());
                System.out.println("STUDIO_WORLD_EDIT_OK");finish();
            }
        }
    }
    private static void checkKeyLabels(){
        var binding=RivetHud.INTERACT;
        var original=binding.getKey();
        var keys=com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM;
        try{
            for(int code=org.lwjgl.glfw.GLFW.GLFW_KEY_A;code<=org.lwjgl.glfw.GLFW.GLFW_KEY_Z;code++){
                binding.setKey(keys.getOrCreate(code));
                if(!Character.toString((char)code).equals(KeyLabels.label(binding)))throw new AssertionError("Letter "+code);
            }
            for(int code:new int[]{org.lwjgl.glfw.GLFW.GLFW_KEY_F7,org.lwjgl.glfw.GLFW.GLFW_KEY_SPACE,org.lwjgl.glfw.GLFW.GLFW_KEY_UNKNOWN}){
                binding.setKey(keys.getOrCreate(code));
                if(!binding.getTranslatedKeyMessage().getString().equals(KeyLabels.label(binding)))throw new AssertionError("Special key "+code);
            }
        }finally{binding.setKey(original);}
        System.out.println("STUDIO_LATIN_KEYS_OK");
    }
}
