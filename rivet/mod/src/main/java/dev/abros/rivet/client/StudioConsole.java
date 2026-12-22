package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.util.UUID;
import net.minecraft.client.*;
import net.minecraft.client.gui.GuiGraphics;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import org.lwjgl.glfw.GLFW;

/** Direction bindings are unbound until the director chooses keys that do not conflict with other mods. */
final class StudioConsole {
    private static final KeyMapping NEXT=key("next"),PAUSE=key("pause"),STOP=key("stop");
    private static final KeyMapping[] PADS=java.util.stream.IntStream.rangeClosed(1,9)
        .mapToObj(i->key("pad"+i)).toArray(KeyMapping[]::new);
    private static KeyMapping key(String id) {return new KeyMapping("key.rivet.studio."+id,GLFW.GLFW_KEY_UNKNOWN,"key.categories.rivet");}
    static void install(IEventBus bus) {
        bus.addListener((RegisterKeyMappingsEvent e)->{e.register(NEXT);e.register(PAUSE);e.register(STOP);for(var binding:PADS)e.register(binding);});
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Post event)->{
            boolean stop=consume(STOP),pause=consume(PAUSE),next=consume(NEXT);
            int slot=0;
            for(int i=0;i<PADS.length;i++)if(consume(PADS[i]) && slot==0)slot=i+1;
            var active=ClientStudio.active();
            if(active==null || !ClientStudio.director)return;
            if(stop)confirmStop();
            else if(Minecraft.getInstance().screen==null){
                if(pause)control(active.phase()==StudioRun.Phase.PAUSED?"resume":"pause");
                else if(next)control("next");
                else if(slot!=0)trigger(slot);
            }
        });
    }
    private static boolean consume(KeyMapping key) {
        boolean any=false;
        while(key.consumeClick())any=true;
        return any;
    }
    static void move(ClientStudio.ActorAction action){
        if(!action.equals(ClientStudio.action) || ClientStudio.active()==null || !ClientStudio.director)return;
        var q=new JsonObject();
        q.addProperty("action","studio");q.addProperty("op","moveActor");
        q.addProperty("request",UUID.randomUUID().toString());
        q.addProperty("run",action.run().toString());q.addProperty("pass",action.pass());
        q.addProperty("actor",action.actor().toString());
        ServerMenuClient.request(q);
    }
    static void confirmStop(){
        var run=ClientStudio.active();
        if(run==null || !ClientStudio.director)return;
        var mc=Minecraft.getInstance();
        var parent=mc.screen;
        mc.setScreen(new UiConfirmDialog(ok->{
            mc.setScreen(parent);
            var active=ClientStudio.active();
            if(ok && active!=null && active.run().equals(run.run()) && ClientStudio.director)control("stop");
        },Client.tr("studio.stop"),Client.tr("studio.stopAsk")));
    }
    static void control(String command) {send(command,0);}
    static void trigger(int slot) {send("trigger",slot);}
    private static void send(String command,int slot) {
        var active=ClientStudio.active();
        if(active==null || !ClientStudio.director)return;
        var q=new JsonObject();
        q.addProperty("action","studio");q.addProperty("op",command);
        q.addProperty("request",UUID.randomUUID().toString());
        q.addProperty("run",active.run().toString());q.addProperty("pass",active.pass());
        if(slot!=0){
            q.addProperty("slot",slot);
            q.addProperty("previous",active.trigger());
        }
        ServerMenuClient.request(q);
    }
    static void draw(GuiGraphics g,StudioRun.Snapshot active) {
        if(!ClientStudio.director || Minecraft.getInstance().screen!=null)return;
        StudioHud.INSTANCE.draw(g,active,false);
    }
}
