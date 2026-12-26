package dev.abros.rivet.client;

import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.NativeLayout.Box;
import dev.abros.rivet.core.StudioRun;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Relative coordinates keep the whole director strip on screen after GUI scale changes. */
final class StudioHud {
    static final StudioHud INSTANCE=new StudioHud();
    private double anchorX,anchorY=1;
    float scale=1;
    private double grabX,grabY,priorX,priorY;
    private boolean grabbed;
    private static Path file(){
        return Minecraft.getInstance().gameDirectory.toPath().resolve("rivet/studio-hud.json");
    }
    private StudioHud(){
        try{
            if(!Files.exists(file()))return;
            var data=Json.read(file());
            if(data.has("scale"))scale=HudSettings.clamp(data.get("scale").getAsFloat(),.65f,1.5f);
            double x=data.get("x").getAsDouble(),y=data.get("y").getAsDouble();
            if(x>=0 && x<=1 && y>=0 && y<=1){anchorX=x;anchorY=y;}
        }catch(Exception invalid){ /* Use the default corner. */ }
    }
    private int px(int units){return Math.round(units*scale);}
    private int width(int w){return Math.max(1,Math.min(w-16,px(338)));}
    private int rows(StudioRun.Snapshot run){return run==null?0:(pads(run).size()+2)/3;}
    private int height(StudioRun.Snapshot run){
        return px(46+22*rows(run))+(run!=null&&!ClientStudio.commands.isEmpty()?14:0)
            +(run!=null&&!ClientStudio.stage.isEmpty()?14:0)
            +(run!=null&&(!ClientStudio.nextStage.isEmpty() || ClientStudio.hasDraft(run))?14:0);
    }
    private int travel(int h){return Math.max(0,h-40-height(StudioControls.active()));}
    int x(int w){return 8+(int)Math.round((w-width(w)-16)*anchorX);}
    int y(int h){return 8+(int)Math.round(travel(h)*anchorY);}
    Box bounds(int w,int h){return new Box(x(w),y(h),width(w),height(StudioControls.active()));}
    void place(int w,int h,int left,int top){
        int dx=w-width(w)-16,dy=travel(h);
        if(dx>0)anchorX=Math.clamp((left-8)/(double)dx,0,1);
        if(dy>0)anchorY=Math.clamp((top-8)/(double)dy,0,1);
    }
    void reset(){anchorX=0;anchorY=1;scale=1;save();}
    void save(){
        try{Json.write(file(),Map.of("x",anchorX,"y",anchorY,"scale",scale));}
        catch(Exception failure){HudSettings.INSTANCE.error=Client.text("ui.could_not_save_hud_settings_c3e063a3");}
    }
    boolean begin(int w,int h,double mx,double my){
        grabX=mx-x(w);grabY=my-y(h);
        grabbed=grabX>=0 && grabX<width(w) && grabY>=0 && grabY<26;
        priorX=anchorX;priorY=anchorY;
        return grabbed;
    }
    boolean move(int w,int h,double mx,double my){
        if(!grabbed)return false;
        place(w,h,(int)Math.round(mx-grabX),(int)Math.round(my-grabY));
        return true;
    }
    void cancel(){
        if(grabbed){anchorX=priorX;anchorY=priorY;}
        grabbed=false;
    }
    boolean drop(){
        if(!grabbed)return false;
        try{
            Json.write(file(),Map.of("x",anchorX,"y",anchorY,"scale",scale));
            grabbed=false;
            return true;
        }catch(Exception failed){cancel();return false;}
    }
    private java.util.List<net.minecraft.client.gui.components.Button> buttons=java.util.List.of();
    private int lastX,lastY,lastWidth;
    private boolean lastPaused;
    private float lastScale;
    private java.util.Map<Integer,String> lastPads=java.util.Map.of();
    static java.util.Map<Integer,String> pads(StudioRun.Snapshot state){
        var result=new java.util.TreeMap<Integer,String>();
        for(var q:state.scene().cues())if(q.pad()!=null){
            String name=q.effect()!=null?Client.text("studio.fx."+q.effect().type()):q.asset()!=null?q.asset().name():
                q.text().isBlank()?Client.text("studio.fade"):q.text();
            result.putIfAbsent(q.pad(),name);
        }
        return result;
    }
    java.util.List<net.minecraft.client.gui.components.Button> controls(int width,int height,StudioRun.Snapshot state){
        boolean paused=state!=null && state.phase()==StudioRun.Phase.PAUSED;
        int x=x(width),y=y(height)+px(21),w=width(width);
        Map<Integer,String> pads=state==null?Map.of():pads(state);
        if(!buttons.isEmpty() && pads.equals(lastPads) && x==lastX && y==lastY && lastWidth==w && lastPaused==paused && lastScale==scale)return buttons;
        lastX=x;lastY=y;lastWidth=w;lastPaused=paused;lastScale=scale;
        String[] names={"prevAnchor",paused?"transport":"pause","nextAnchor","shortStop","editor"};
        String[] actions={"previous",paused?"resume":"pause","next","stop",""};
        var list=new java.util.ArrayList<net.minecraft.client.gui.components.Button>();
        int cell=(w-10-px(21))/5;
        for(int i=0;i<5;i++){
            String action=actions[i];
            var tone=i==3?UiActions.Tone.DANGER:i==1?UiActions.Tone.PRIMARY:UiActions.Tone.NORMAL;
            var button=UiActions.button(Client.tr("studio."+names[i]),tone,"",unused->{
                if(action.isEmpty())ClientStudio.open(null);
                else if(action.equals("stop"))StudioConsole.confirmStop();
                else StudioConsole.control(action);
            }).bounds(x+5+cell*i,y,cell-2,px(20)).build();
            list.add(button);
        }
        list.add(UiActions.tool(Client.tr("studio.viewers"),UiIcons.EYE,x+w-5-px(21),y,
            ()->StudioReport.viewers(Minecraft.getInstance().screen)));
        lastPads=pads;
        int n=0,columns=Math.min(3,pads.size());
        for(var entry:pads.entrySet()){
            int slot=entry.getKey(),widthPer=(w-10)/columns;
            var button=UiActions.button(net.minecraft.network.chat.Component.literal(slot+" · "+entry.getValue()),
                UiActions.Tone.NORMAL,UiIcons.STAR,unused->StudioConsole.trigger(slot))
                .bounds(x+5+n%columns*widthPer,y+px(23+n/columns*22),widthPer-2,px(20)).build();
            list.add(button);n++;
        }
        buttons=java.util.List.copyOf(list);
        return buttons;
    }
    void draw(GuiGraphics g,StudioRun.Snapshot active,boolean editing){
        int vw=HudViewport.width(g),vh=HudViewport.height(g);
        var box=bounds(vw,vh);
        int x=box.x(),y=box.y(),w=box.width();
        var font=UiFont.get();
        UiKit.plate(g,x,y,w,box.height(),UiKit.surface());
        int line=y+px(46+rows(active)*22);
        if(active!=null&&!ClientStudio.commands.isEmpty()){
            Ui.text(g,font,UiKit.fit(font,ClientStudio.commands,w-16),x+8,line,UiKit.accent(),false);
            line+=14;
        }
        if(active!=null&&!ClientStudio.stage.isEmpty())
            Ui.text(g,font,UiKit.fit(font,ClientStudio.stage,w-16),x+8,line,UiKit.text(),false);
        if(active!=null){
            String next=ClientStudio.nextStage.isEmpty()?"":Client.text("studio.nextStage")+" · "+ClientStudio.nextStage;
            if(ClientStudio.hasDraft(active))next=Client.text("studio.draftLive")+"  "+next;
            if(!next.isEmpty())Ui.text(g,font,UiKit.fit(font,next,w-16),x+8,line+(ClientStudio.stage.isEmpty()?0:14),UiKit.accent(),false);
        }
        boolean captured=Minecraft.getInstance().screen==null;
        if(captured || editing)for(var button:controls(vw,vh,active))UiTheme.button(button,g);
        if(editing)UiDragHandle.draw(g,x,y+1,grabbed);
        int inset=editing?UiDragHandle.WIDTH:8,ty=y+(px(21)-font.lineHeight)/2;
        String name=active==null?Client.text("studio.hud"):active.scene().name();
        String status="";
        if(active!=null){
            int seconds=(int)Math.min(active.scene().length(),ClientStudio.position(active))/1000;
            String key=RivetHud.INTERACT.isUnbound()?net.minecraft.network.chat.Component.translatable("key.rivet.hudInteract").getString():KeyLabels.label(RivetHud.INTERACT);
            if(captured && StudioWorldEdit.armed(active))status=key+" · "+Client.text("studio.spaceTitle")+"  ·  "+seconds+" s";
            else status=(captured?key+" · ":"")+Client.text("studio."+active.phase().name())+"  ·  "+seconds+" / "+active.scene().length()/1000+" s  ·  "+ClientStudio.audienceLabel();
        }
        int detail=Math.min(w-inset-32,font.width(status));
        Ui.text(g,font,UiKit.fit(font,name,w-inset-detail-16),x+inset,ty,UiKit.text(),false);
        Ui.text(g,font,UiKit.fit(font,status,detail),x+w-detail-8,ty,UiKit.muted(),false);
    }
}
