package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.util.*;
import net.minecraft.client.*;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import org.lwjgl.glfw.GLFW;

/** The editor owns all held keys. Neither the camera entity nor the local player's position is changed. */
final class StudioFlight extends Screen implements RivetUiScreen {
    private static final KeyMapping CAPTURE=new KeyMapping("key.rivet.studio.capture",GLFW.GLFW_KEY_K,"key.categories.rivet");
    private static final KeyMapping PLAY=new KeyMapping("key.rivet.studio.play",GLFW.GLFW_KEY_P,"key.categories.rivet");
    static void install(IEventBus bus) {
        bus.addListener((RegisterKeyMappingsEvent e)->{e.register(CAPTURE);e.register(PLAY);});
    }
    private final Screen owner;
    private final Object level=Minecraft.getInstance().level;
    private final Object player=Minecraft.getInstance().player;
    private final Set<Integer> held=new HashSet<>();
    private StudioPath.Pose pose=StudioCamera.body();
    private long expires,refresh;
    private String pending="",message="";
    StudioFlight(Screen owner) {
        super(Client.tr("studio.flight"));
        this.owner=owner;
        var mc=Minecraft.getInstance();
        if(owner instanceof StudioWorkbench bench && bench.flightKey()!=null){
            var key=bench.flightKey().pose();
            if(mc.player.distanceToSqr(key.x(),key.y(),key.z())<96*96 && mc.level.hasChunkAt(BlockPos.containing(key.x(),key.y(),key.z())))pose=key;
        }
        expires=ClientStudio.now()+2400;
    }
    private boolean locate;
    StudioFlight(StudioWorkbench bench,StudioPoint point){
        this(bench);
        locate=true;
        double dx=point.x()-pose.x(),dy=point.y()-pose.y(),dz=point.z()-pose.z();
        pose=new StudioPath.Pose(pose.x(),pose.y(),pose.z(),(float)Math.toDegrees(Math.atan2(-dx,dz)),
            (float)-Math.toDegrees(Math.atan2(dy,Math.hypot(dx,dz))),0,pose.fov());
    }
    StudioProject.Frame frame(){
        return pose()!=null && owner instanceof StudioWorkbench bench?
            bench.preview().frame(bench.position(),0,0,bench.pausedTime()):null;
    }
    private boolean authorized;
    StudioPath.Pose pose() {
        var mc=Minecraft.getInstance();
        return authorized && ClientStudio.now()<expires && mc.level==level && mc.player==player && mc.player.isAlive()?pose:null;
    }
    boolean receive(JsonObject reply) {
        if(pending.isEmpty() || !pending.equals(Json.opt(reply,"request","")))return false;
        pending="";
        if(!"studioFlight".equals(Json.opt(reply,"kind",""))){if(owner instanceof StudioWorkbench bench)bench.flightError("camOther");onClose();return true;}
        authorized=true;
        expires=ClientStudio.now()+2000;
        return true;
    }
    @Override public void tick() {
        long now=ClientStudio.now();
        if(now>=expires || level!=minecraft.level || player!=minecraft.player || !minecraft.player.isAlive() || ClientStudio.active()!=null) {
            if(owner instanceof StudioWorkbench bench)bench.flightError(now>=expires?"timeout":"camBusy");
            onClose();return;
        }
        if(now>=refresh && pending.isEmpty()) {
            var q=new JsonObject();
            pending=UUID.randomUUID().toString();
            q.addProperty("action","studio");q.addProperty("op","flight");q.addProperty("request",pending);
            ServerMenuClient.request(q);
            refresh=now+850;
        }
        if(!authorized)return;
        var o=minecraft.options;
        var dir=Vec3.directionFromRotation(pose.pitch(),pose.yaw()).scale(axis(o.keyUp,o.keyDown))
            .add(Vec3.directionFromRotation(0,pose.yaw()+90).scale(axis(o.keyRight,o.keyLeft)))
            .add(0,axis(o.keyJump,o.keyShift),0).normalize().scale(.35);
        var dest=new Vec3(pose.x(),pose.y(),pose.z()).add(dir);
        if(minecraft.player.distanceToSqr(dest)<96*96 && minecraft.level.hasChunkAt(BlockPos.containing(dest)))
            pose=new StudioPath.Pose(dest.x,dest.y,dest.z,pose.yaw(),pose.pitch(),pose.roll(),pose.fov());
        else if(dir.lengthSqr()>0)message=Client.text(minecraft.player.distanceToSqr(dest)>=96*96?"studio.camRange":"studio.camChunk");
    }
    private int axis(KeyMapping positive,KeyMapping negative) {
        return (held.contains(positive.getKey().getValue())?1:0)-(held.contains(negative.getKey().getValue())?1:0);
    }
    @Override public boolean keyPressed(int key,int scan,int mods) {
        if(key==GLFW.GLFW_KEY_ESCAPE)return super.keyPressed(key,scan,mods);
        if(!held.add(key) || pose()==null)return true;
        if(locate)return true;
        if(CAPTURE.matches(key,scan))message=owner instanceof StudioWorkbench bench?bench.capture(pose):((StudioScreen)owner).capture(pose);
        else if(PLAY.matches(key,scan)){onClose();if(owner instanceof StudioWorkbench bench)bench.previewFlight();else ((StudioScreen)owner).previewFlight();}
        return true;
    }
    @Override public boolean keyReleased(int key,int scan,int mods){held.remove(key);return true;}
    @Override public boolean mouseDragged(double x,double y,int button,double dx,double dy) {
        if(button==0 && pose()!=null)pose=new StudioPath.Pose(pose.x(),pose.y(),pose.z(),pose.yaw()+(float)dx*.4f,
            Math.clamp(pose.pitch()+(float)dy*.4f,-90f,90f),pose.roll(),pose.fov());
        return true;
    }
    @Override public void removed(){held.clear();authorized=false;pending="";}
    @Override public void onClose(){minecraft.setScreen(minecraft.level==level && minecraft.player==player?owner:null);}
    @Override public void renderBackground(GuiGraphics g,int mx,int my,float delta){}
    @Override public void render(GuiGraphics g,int mx,int my,float delta) {
        UiKit.plate(g,8,height-48,width-16,40,UiKit.surface());
        var shot=owner instanceof StudioWorkbench bench?bench.flightKey():null;
        String stats=(shot==null?"":StudioDesk.time(shot.ms())+"   ")+(int)Math.sqrt(minecraft.player.distanceToSqr(pose.x(),pose.y(),pose.z()))+
            " / 96   ·   "+Client.text("studio.camDrag")+"   ·   Esc";
        Ui.text(g,font,UiKit.fit(font,stats,width-32),16,height-42,UiKit.muted(),false);
        String hint=CAPTURE.getTranslatedKeyMessage().getString()+" · "+Client.text(shot==null?"studio.shot":"studio.camReplace")+"    "+
            PLAY.getTranslatedKeyMessage().getString()+" · "+Client.text("studio.preview")+"   "+message;
        if(locate)hint=Client.text("studio.focusWorld")+"   "+message;
        Ui.text(g,font,UiKit.fit(font,hint,width-32),16,height-26,UiKit.text(),false);
    }
}
