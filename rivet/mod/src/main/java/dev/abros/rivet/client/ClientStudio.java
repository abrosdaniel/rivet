package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.client.event.RenderGuiEvent;

final class ClientStudio {
    private static long epoch=-1, received,until=Long.MAX_VALUE;
    private static StudioRun.Snapshot state;
    private static StudioScreen editor;
    private static StudioWorkbench bench;
    static boolean director;
    private static boolean controlsBody,timeline;
    static long paused(StudioRun.Snapshot run){
        return run.phase()==StudioRun.Phase.PAUSED?run.paused()+elapsed():0;
    }
    static long padTime(StudioRun.Snapshot run){
        return run.padTime()+(!timeline && run.phase()==StudioRun.Phase.PAUSED?0:elapsed());
    }
    static int audience;
    static String readiness="",loading="";
    static String audienceLabel(){return readiness.isEmpty()?Integer.toString(audience):readiness;}
    static boolean muteMovies;
    static String commands="",stage="",nextStage="",outside="";
    static boolean hasDraft(StudioRun.Snapshot run){return bench!=null && bench.changedSince(run);}
    record ActorAction(java.util.UUID run,int pass,java.util.UUID actor,StudioPoint target,StudioRun.MoveStatus status){}
    static ActorAction action;
    static boolean available() {
        return ServerMenuClient.supports("studio") && ServerMenuClient.module("studio") && ServerMenuClient.may("rivet.studio.access");
    }
    static boolean canPreview() {
        var state=ServerMenuClient.state;
        // Older servers omit this capability and decide on the request itself.
        return !state.has("capabilities") || !state.getAsJsonObject("capabilities").has("rivet.studio.preview")
            || ServerMenuClient.may("rivet.studio.preview");
    }
    static void open(Screen parent) {
        StudioWorldEdit.reset();
        if(ServerMenuClient.supports("studio-sequence")){
            if(bench==null)bench=new StudioWorkbench();
            bench.returnTo(parent);
            Minecraft.getInstance().setScreen(bench);
            return;
        }
        openLegacy(parent);
    }
    static void openLegacy(Screen parent){
        if(editor==null) editor=new StudioScreen();
        editor.returnTo(parent);
        Minecraft.getInstance().setScreen(editor);
    }
    static StudioWorkbench visibleWorkbench(){
        Screen screen=Minecraft.getInstance().screen;
        for(int i=0;i<32 && screen instanceof UiParentScreen child;i++)screen=child.parentScreen();
        return screen instanceof StudioWorkbench workbench?workbench:null;
    }
    static void reset() { StudioWorldEdit.reset(); if(bench!=null)bench.updateMonitor(false);StudioReadiness.reset();StudioReport.clear();RivetHud.QUEUE.pin(null,0);readiness=loading="";StudioAudio.stop();StudioTextures.reset();epoch=-1; commands=stage=nextStage=outside="";action=null; director=false; audience=0; state=null; editor=null;bench=null; }
    static long now() { return System.nanoTime()/1_000_000; }
    static boolean controlsBody(){return active()!=null && controlsBody;}
    static StudioRun.Snapshot active() {
        if(state==null || now()-received>2500) return null;
        return switch(state.phase()) { case RESET,FINISHED,HOLD -> null; default -> state; };
    }
    static boolean receive(JsonObject packet) {
        if(StudioWorldEdit.receiveFlight(packet))return true;
        if(Minecraft.getInstance().screen instanceof StudioFlight flight && flight.receive(packet))return true;
        switch(Json.opt(packet,"kind","")) {
            case "studioImage" -> StudioTextures.receive(packet);
            case "studioStatus" -> StudioReport.update(packet);
            case "studioWaiting" -> {
                long time=net.minecraft.Util.getMillis();
                if(!packet.has("state"))RivetHud.QUEUE.pin(null,time);
                else{
                    String key=Json.str(packet,"state");
                    String body=Client.text("studio."+key);
                    if(packet.has("progress"))body+=" "+packet.get("progress").getAsInt()+"%";
                    boolean complete=key.equals("readyAudience");
                    RivetHud.QUEUE.pin(new HudNoticeQueue.Notice("","studio","","studioPreparing",
                        Client.text("studio.preflight"),body,HudNoticeQueue.Priority.IMPORTANT,"",complete?time+2000:0),time);
                }
            }
            case "studioProbe" -> StudioReadiness.respond(packet);
            case "studioOpen" -> open(null);
            case "studioFrame" -> {
                long generation=packet.get("epoch").getAsLong();
                var update=Json.GSON.fromJson(packet.get("state"),StudioRun.Snapshot.class);
                if(packet.has("sameScene")){
                    if(state==null || generation!=epoch || !state.run().equals(update.run()) || state.revision()!=update.revision())return true;
                    update=new StudioRun.Snapshot(update.run(),update.revision(),update.pass(),update.sequence(),
                        update.phase(),state.scene(),update.position(),update.pad(),update.padTime(),update.trigger(),update.paused());
                }
                if(generation>epoch || generation==epoch && state!=null && update.sequence()>state.sequence()) {
                    timeline=packet.has("timeline");
                    muteMovies=packet.has("muteMovies");
                    director=packet.has("director") && packet.get("director").getAsBoolean();
                    nextStage=director?Json.opt(packet,"nextStage",""):"";
                    outside=director?Json.opt(packet,"outside",""):"";
                    stage=director && packet.has("stage")?Json.str(packet,"stage"):"";
                    if(director && packet.has("gate")){
                        String reason=switch(Json.str(packet,"gate")){
                            case "DIRECTOR" -> Client.text("studio.gateDIRECTOR");
                            case "ALL" -> Client.text("studio.gateALL");
                            case "ANY" -> Client.text("studio.gateANY");
                            case "TIMER" -> Client.text("studio.gateTIMER");
                            case "SIGNAL" -> Client.text("studio.gateSIGNAL");
                            case "SCORE" -> Client.text("studio.gateSCORE");
                            default -> Client.text("studio.PAUSED");
                        };
                        if(packet.has("progress"))reason+=" "+Json.str(packet,"progress");
                        if(packet.has("secondsLeft"))reason+=" "+packet.get("secondsLeft").getAsLong()+" "+Client.text("studio.secondUnit");
                        stage=reason+" · "+stage;
                    }
                    controlsBody=packet.has("controlsBody") && packet.get("controlsBody").getAsBoolean();
                    audience=packet.has("audience")?packet.get("audience").getAsInt():1;
                    commands=packet.has("commands")?Client.text("studio."+(packet.get("commandFailed").getAsBoolean()?"commandFailed":"commandCount"))
                        +" "+Json.str(packet,"commands"):"";
                    action=director && packet.has("actor")?new ActorAction(update.run(),update.pass(),
                        java.util.UUID.fromString(Json.str(packet,"actor")),Json.GSON.fromJson(packet.get("target"),StudioPoint.class),
                        StudioRun.MoveStatus.valueOf(Json.str(packet,"moveStatus"))):null;
                    until=packet.has("until")?packet.get("until").getAsLong():Long.MAX_VALUE;
                    Integer drift=null;
                    if(state!=null && generation==epoch && state.pass()==update.pass() && state.phase()==update.phase())
                        drift=(int)(position(state)-update.position()-(packet.has("transit") && update.phase()==StudioRun.Phase.PLAYING?
                            Math.clamp(packet.get("transit").getAsInt(),0,250):0));
                    epoch=generation;
                    state=update;
                    loading=director?Json.opt(packet,"loading",""):"";
                    readiness=director && packet.has("visibleCount")?
                        Client.text("studio.readyCount")+" "+packet.get("visibleCount").getAsInt()+"/"+packet.get("expectedCount").getAsInt():"";
                    received=now()-(packet.has("transit")?Math.clamp(packet.get("transit").getAsInt(),0,250):0);
                    StudioReadiness.report(Json.opt(packet,"syncTicket",Json.opt(packet,"cameraTicket","")),update,drift,controlsBody);
                }
            }
            default -> { return bench!=null && bench.receive(packet) || editor!=null && editor.receive(packet); }
        }
        return true;
    }
    static void install() {
        NeoForge.EVENT_BUS.addListener(StudioWorldEffects::draw);
        NeoForge.EVENT_BUS.addListener(StudioWorldEffects::horizon);
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Pre e)->{
            StudioWorldEdit.update();
            if(bench!=null)bench.updateMonitor(visibleWorkbench()==bench);
        });
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Post e)->{StudioTextures.tick();StudioAudio.tick();});
        NeoForge.EVENT_BUS.addListener((RenderGuiEvent.Pre event)->{
            if(StudioWorldEdit.local()){
                if(Minecraft.getInstance().screen instanceof StudioWorldEdit || StudioWorldEdit.clean()){
                    event.setCanceled(true);
                    UiCanvas.scoped(event.getGuiGraphics(),()->StudioWorldEdit.overlay(event.getGuiGraphics()));
                }
                return;
            }
            if(visibleWorkbench()!=null || Minecraft.getInstance().screen instanceof StudioScreen screen && screen.editingWorld()){event.setCanceled(true);return;}
            if(!imageOnScreen() && StudioCamera.current(Minecraft.getInstance().gameRenderer.getMainCamera())==null)return;
            event.setCanceled(true);
            var snapshot=active();
            if(snapshot!=null)UiCanvas.scoped(event.getGuiGraphics(),()->render(event.getGuiGraphics(),snapshot));
        });
        NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOWEST,(RenderGuiEvent.Post event)->{
            if(StudioWorldEdit.local()){
                UiCanvas.scoped(event.getGuiGraphics(),()->StudioWorldEdit.overlay(event.getGuiGraphics()));
                return;
            }
            var snapshot=active();
            if(snapshot!=null && Minecraft.getInstance().player!=null && Minecraft.getInstance().player.isAlive())
                UiCanvas.scoped(event.getGuiGraphics(),()->render(event.getGuiGraphics(),snapshot));
        });
    }
    static long elapsed(){return now()-received;}
    static long position(StudioRun.Snapshot snapshot) {
        return Math.min(until,snapshot.position()+(snapshot.phase()==StudioRun.Phase.PLAYING ? now()-received : 0));
    }
    static boolean imageOnScreen(){
        var snapshot=active();
        if(snapshot==null)return false;
        if(!controlsBody && snapshot.scene().cinema())return true;
        var frame=snapshot.scene().frame(position(snapshot),snapshot.pad(),padTime(snapshot),paused(snapshot));
        if(frame.fade()>=.999f)return true;
        if(controlsBody)return false;
        var image=frame.image();
        return image!=null && StudioTextures.ready(image);
    }
    private static void render(GuiGraphics g,StudioRun.Snapshot snapshot) {
        StudioFrame.compose(g,snapshot.scene(),position(snapshot),snapshot.pad(),padTime(snapshot),paused(snapshot),0,0,g.guiWidth(),g.guiHeight());
        StudioConsole.draw(g,snapshot);
    }
}
