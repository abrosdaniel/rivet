package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import dev.abros.rivet.core.StudioProject.*;
import dev.abros.rivet.client.StudioPlacement.*;
import java.util.*;
import net.minecraft.client.*;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.*;
import net.minecraft.world.level.ClipContext;
import static org.lwjgl.glfw.GLFW.*;

/** Private on-location editing. Only an acknowledged owner walkthrough can hand off to this screen. */
final class StudioWorldEdit extends Screen implements RivetUiScreen {
    private static StudioWorldEdit session;
    private final StudioWorkbench bench;
    private final UUID run;
    private final Object level,player;
    private boolean local,clean,inspector=true,library,looking,scrub,linked=true;
    private int page,grid;
    private Tool tool=Tool.MOVE;
    private Constraint axis=Constraint.FREE,dragAxis;
    private StudioFlight flight;
    private final StudioGizmo gizmo=new StudioGizmo();
    private StudioPlacement grab;
    private Cue original,draft,displayed;
    private Scene draftScene;
    private String message="";
    private long messageUntil;
    private NavigableSet<Integer> times=Collections.emptyNavigableSet();
    private Button previousKey,nextKey;
    private List<StudioBrowser.Item> items=List.of();
    private final List<EditBox> fields=new ArrayList<>();
    private boolean writing,edited;
    private int panel,top,bottom,side,panelEnd,barX,barWidth,stripX,stripWidth;
    private Button transport;
    private StudioWorldEdit(StudioWorkbench bench,UUID run){
        super(Client.tr("studio.spaceTitle"));
        this.bench=bench;this.run=run;
        level=Minecraft.getInstance().level;player=Minecraft.getInstance().player;
    }
    static void arm(StudioWorkbench bench,StudioRun.Snapshot run){
        reset();
        if(bench.worldWritable() && run.scene().id().equals(bench.worldScene().id()) && ClientStudio.controlsBody() &&
            ClientStudio.director && ClientStudio.audience==1)session=new StudioWorldEdit(bench,run.run());
    }
    static boolean armed(StudioRun.Snapshot active){return session!=null && !session.local && session.run.equals(active.run());}
    static boolean owns(StudioWorkbench bench){return local() && session.bench==bench;}
    static boolean local(){return session!=null && session.local;}
    static StudioWorkbench editor(){return local()?session.bench:null;}
    static boolean clean(){return local() && session.clean;}
    static StudioPath.Pose camera(){return local() && session.flight!=null?session.flight.pose():null;}
    static boolean receiveFlight(JsonObject reply){return local() && session.flight!=null && session.flight.receive(reply);}
    static void reset(){
        var old=session;session=null;
        if(old!=null){old.cancel();old.endFlight();}
    }
    private boolean valid(){
        var mc=Minecraft.getInstance();
        var active=ClientStudio.active();
        return mc.level==level && mc.player==player && mc.player!=null && mc.player.isAlive()
            && ClientStudio.available() && ClientStudio.canPreview() && bench.worldWritable()
            && (active==null?local:run.equals(active.run()) && ClientStudio.director && ClientStudio.controlsBody());
    }
    static boolean cursor(){
        if(session==null || !session.valid())return false;
        var s=session;
        if(!s.local){
            var active=ClientStudio.active();
            if(active==null)return false;
            s.bench.worldSeek((int)ClientStudio.position(active));
            // The server preview has a fixed revision. Release only this private run before editing the draft.
            StudioConsole.control("stop");
            s.local=true;
        }
        s.clean=false;
        Minecraft.getInstance().setScreen(s);
        return true;
    }
    static void update(){
        var s=session;if(s==null)return;
        var mc=Minecraft.getInstance();
        if(!s.valid() || mc.screen==s.bench){
            reset();if(mc.screen==s)mc.setScreen(null);
            return;
        }
        if(!s.local)return;
        s.bench.tick();
        if(mc.screen==s && !s.scrub && (s.displayed!=s.cue() || s.library && !s.items.equals(s.bench.worldLibrary())))s.refresh();
    }
    static Frame frame(){
        var s=session;return s.scene().frame(s.head(),0,0,s.bench.pausedTime());
    }
    static void overlay(GuiGraphics g){
        var s=session;
        if(s==null || Minecraft.getInstance().screen!=null && Minecraft.getInstance().screen!=s)return;
        StudioFrame.compose(g,s.scene(),s.head(),0,0,s.bench.pausedTime(),0,0,g.guiWidth(),g.guiHeight());
        if(Minecraft.getInstance().screen==null && !s.clean){
            String hint=KeyLabels.label(RivetHud.INTERACT)+" · "+tr("spaceTitle")+"    "+StudioDesk.time(s.head());
            Ui.text(g,Minecraft.getInstance().font,hint,9,10,UiKit.text(),true);
        }
    }
    static Cue placeNew(Cue item){
        if(StudioSpatial.origin(item)!=null)return item;
        var mc=Minecraft.getInstance();var camera=mc.gameRenderer.getMainCamera();
        var v=camera.getPosition().add(new Vec3(camera.getLookVector()).scale(7));
        return StudioSpatial.place(item,new StudioPoint(mc.level.dimension().location().toString(),v.x,v.y,v.z));
    }
    private Scene scene(){return draftScene==null?bench.worldScene():draftScene;}
    private String dimension(){return minecraft.level.dimension().location().toString();}
    private int head(){return bench.position();}
    private Cue cue(){
        var q=bench.worldCue();
        return StudioSpatial.active(q,head(),dimension()) && !bench.worldMuted()?q:null;
    }
    private Cue current(){return draft==null?cue():draft;}
    private boolean keyed(){return StudioKeyframe.recording(cue(),head(),bench.autoKey);}
    private static String tr(String id){return Client.text("studio."+id);}
    private void note(String id){message=tr(id);messageUntil=ClientStudio.now()+2600;}
    private void pause(){bench.worldSeek(head());}
    private void cancel(){grab=null;original=draft=null;draftScene=null;scrub=false;}
    private void refresh(){cancel();edited=false;setFocused(null);rebuildWidgets();}
    private void commit(Cue before,Cue after){
        if(before!=null && !before.equals(after)){
            if(after!=null && after.motion()!=null && !after.animation().equals(before.animation()))
                after=after.animate(StudioKeyframe.preserve(before,(int)before.sourceTime(head()),after.animation(),bench.autoKey));
            bench.worldCommit(before,after);
        }
        refresh();
    }
    private void attempt(Runnable action){
        try{action.run();}catch(IllegalArgumentException ex){note("spaceInvalid");}
    }
    private void choose(Tool mode,Constraint constraint){
        cancel();tool=mode;axis=constraint;
        if(cue()!=null && cue().effect()==null)tool=Tool.MOVE;
        if(tool==Tool.SCALE && axis==Constraint.Z && (cue()==null || !cue().effect().model()))axis=Constraint.FREE;
        refresh();
    }
    private void select(UUID id){
        pause();bench.worldSelect(id);library=false;inspector=true;choose(Tool.MOVE,Constraint.FREE);
    }
    private void stepKey(boolean forward){
        Integer ms=forward?times.higher(head()):times.lower(head());
        if(ms!=null){bench.worldSeek(ms);refresh();}
    }
    private void updateSteps(){
        previousKey.active=times.lower(head())!=null;
        nextKey.active=times.higher(head())!=null;
    }
    private void history(boolean forward){pause();bench.worldHistory(forward);refresh();}
    private void duplicate(){if(cue()==null || bench.worldLocked())return;pause();bench.worldDuplicate();refresh();}
    private void remove(){pause();commit(cue(),null);}
    private void key(){
        var q=cue();if(q==null || bench.worldLocked())return;
        pause();commit(q,StudioSpatial.key(q,head()));
    }
    private void back(){
        if(edited && !applyFields())return;
        reset();bench.worldReturn();
    }
    private void toggleFlight(){
        if(flight!=null){endFlight();return;}
        if(ClientStudio.active()!=null){note("preparing");return;}
        if(!ServerMenuClient.may("rivet.studio.cameras")){note("camDenied");return;}
        flight=new StudioFlight(this);flight.init(minecraft,width,height);refresh();
    }
    void endFlight(){
        if(flight==null)return;
        var old=flight;flight=null;looking=false;old.removed();
        if(session==this && minecraft.screen==this)refresh();
    }
    @Override public boolean isPauseScreen(){return false;}
    @Override public void tick(){
        if(flight!=null)flight.tick();
        if(transport!=null)updateSteps();
        if(transport!=null)transport.setMessage(Component.literal(tr(bench.running()?"pause":"transport")));
        if(bench.running() && displayed==cue() && !fields.isEmpty())fillFields();
    }
    @Override public void removed(){cancel();endFlight();super.removed();}
    @Override public void onClose(){
        if(edited && !applyFields())return;
        clean=false;cancel();minecraft.setScreen(null);
    }
    StudioGizmo.Dot projected(Cue q){return gizmo.project(StudioSpatial.center(q,head()));}
    void projection(Camera camera){gizmo.capture(camera,width,height);}
    private Button button(int x,int y,int w,String label,String hint,Runnable action){
        var b=UiActions.button(Component.literal(UiKit.fit(font,label,w-9)),UiActions.Tone.NORMAL,"",unused->attempt(action))
            .bounds(x,y,w,20).build();
        b.setTooltip(Tooltip.create(Component.literal(hint)));
        return addRenderableWidget(b);
    }
    private Button action(int x,int y,int w,String id,Runnable action){
        return button(x,y,w,tr(id),tr(id),action);
    }
    private void toggle(int x,String name,String hint,boolean state,Runnable action){
        UiActions.quiet(button(x,6,23,name,hint,action),state);
    }
    @Override protected void init(){
        cancel();edited=false;fields.clear();transport=null;displayed=cue();times=StudioSpatial.times(bench.worldCue());
        side=Math.clamp(width/3,136,166);panel=width-side-6;top=36;bottom=height-61;
        panelEnd=top+35;
        barWidth=Math.min(476,width-8);barX=(width-barWidth)/2;
        stripWidth=Math.min(436,width-8);stripX=(width-stripWidth)/2;
        if(clean)return;
        int x=barX+4;
        for(var mode:Tool.values()){
            toggle(x,"WER".substring(mode.ordinal(),mode.ordinal()+1),tr("world"+mode),tool==mode,()->choose(mode,Constraint.FREE));x+=24;
        }
        for(var a:List.of(Constraint.X,Constraint.Y,Constraint.Z)){
            toggle(x,a.name(),tr("spaceAxis")+" "+a,axis==a,()->choose(tool,axis==a?Constraint.FREE:a));x+=24;
        }
        boolean inline=barWidth>=454;
        int w=(barX+barWidth-x-8-(inline?88:0))/3;
        UiActions.quiet(action(x,6,w,"materials",()->{library=!library;page=0;refresh();}),library);
        UiActions.quiet(button(x+w+2,6,w,tr("spaceFlight"),tr("flight"),this::toggleFlight),flight!=null);
        UiActions.quiet(action(x+2*w+4,6,w,"spaceInspect",()->{library=false;inspector=!inspector;refresh();}),inspector&&!library);
        int toolsX=inline?barX+barWidth-90:width-91,toolsY=inline?6:bottom-23;
        if(!inline && (library || inspector && displayed!=null))toolsX=panel-91;
        addRenderableWidget(UiActions.tool(Client.tr("studio.undo"),UiIcons.UNDO,toolsX,toolsY,()->history(false))).active=bench.worldCanUndo(false);
        addRenderableWidget(UiActions.tool(Client.tr("studio.redo"),UiIcons.REDO,toolsX+22,toolsY,()->history(true))).active=bench.worldCanUndo(true);
        previousKey=addRenderableWidget(UiActions.tool(Client.tr("studio.prevKey"),UiIcons.PREV,toolsX+44,toolsY,()->stepKey(false)));
        nextKey=addRenderableWidget(UiActions.tool(Client.tr("studio.nextKey"),UiIcons.NEXT,toolsX+66,toolsY,()->stepKey(true)));
        updateSteps();
        int y=height-28;
        int unit=(stripWidth-16)/5;
        int left=stripX+(stripWidth-5*unit-8)/2;
        transport=action(left,y,unit,"transport",()->{bench.worldPlay();refresh();});
        action(left+2+unit,y,unit,"spaceKey",this::key).active=displayed!=null && !bench.worldLocked();
        UiActions.quiet(action(left+4+2*unit,y,unit,"spaceAuto",()->{bench.autoKey=!bench.autoKey;refresh();}),bench.autoKey);
        button(left+6+3*unit,y,unit,tr("spaceHide"),tr("spaceClose"),()->{clean=true;refresh();});
        action(left+8+4*unit,y,unit,"editor",this::back);
        if(library)library();
        else if(inspector && displayed!=null)inspector();
    }
    private void library(){
        items=bench.worldLibrary();
        int n=Math.clamp((bottom-top-48)/22,1,10);
        panelEnd=top+46+22*Math.clamp(items.size(),1,n);
        int last=Math.max(0,(items.size()-1)/n);page=Math.clamp(page,0,last);
        for(int i=page*n;i<Math.min(items.size(),(page+1)*n);i++){
            var item=items.get(i);
            button(panel+4,top+19+(i-page*n)*22,side-8,item.name(),item.name(),()->{
                bench.worldInsert(item);library=false;inspector=true;refresh();
            });
        }
        int half=(side-10)/2;
        button(panel+4,panelEnd-25,half,"‹",tr("spacePrev"),()->{page--;refresh();}).active=page>0;
        button(panel+6+half,panelEnd-25,half,"›",tr("next"),()->{page++;refresh();}).active=page<last;
    }
    private int rowSize(){return Math.clamp((bottom-top-121)/3,22,32);}
    private void inspector(){
        if(bench.worldLocked())return;
        int col=(side-12)/3;
        for(int i=0;i<(displayed.effect()==null?3:displayed.effect().model()?9:8);i++){
            int row=i/3;
            var field=UiFields.text(font,panel+4+(col+2)*(i%3),top+28+row*rowSize(),col,18,
                Component.literal(tr("spaceRow"+row)+" "+"XYZ".charAt(i%3)));
            field.setMaxLength(20);field.setResponder(value->{if(!writing)edited=true;});
            fields.add(addRenderableWidget(field));
        }
        fillFields();
        int y=top+30+rowSize()*(displayed.effect()==null?1:3);
        int half=(side-10)/2;
        action(panel+4,y,half,"spaceApply",()->applyFields());
        UiActions.quiet(action(panel+6+half,y,half,"spaceLink",()->{linked=!linked;refresh();}),linked).active=displayed.effect()!=null;
        y+=22;
        action(panel+4,y,half,"spaceHere",()->move(minecraft.player.position()));
        action(panel+6+half,y,half,"spaceSurface",this::surface);
        y+=22;
        button(panel+4,y,half,tr("duplicate"),tr("duplicateClip"),this::duplicate);
        action(panel+6+half,y,half,"delete",this::remove);
        y+=22;
        if(y+24<=bottom){
            action(panel+4,y,side-8,"spaceGrid"+grid,()->{grid=(grid+1)%3;refresh();});
            y+=22;
        }
        panelEnd=y+2;
    }
    private void fillFields(){
        if(displayed==null || current()==null)return;
        var v=StudioSpatial.values(current(),head());
        writing=true;
        for(int i=0;i<fields.size();i++){
            var field=fields.get(i);
            field.setValue(Double.toString(Math.round(v[i]*1000)/1000d));
            field.setCursorPosition(0);field.setHighlightPos(0);
        }
        writing=false;
    }
    private boolean applyFields(){
        if(!edited)return true;
        try{
            var q=cue();if(q==null || bench.worldLocked())return false;
            double[] v=StudioSpatial.values(q,head());
            int scale=-1;
            for(int i=0;i<fields.size();i++){
                double n=Double.parseDouble(fields.get(i).getValue().trim().replace(',','.'));
                if(!Double.isFinite(n))throw new IllegalArgumentException();
                if(n==Math.round(v[i]*1000)/1000d)continue;
                if(i>=6 && linked && scale<0)scale=i;
                v[i]=n;
            }
            if(scale>=0){
                var old=StudioSpatial.values(q,head());double ratio=v[scale]/old[scale];
                for(int i=6;i<fields.size();i++)v[i]=old[i]*ratio;
            }
            commit(q,StudioSpatial.set(q,head(),v,keyed()));return true;
        }catch(IllegalArgumentException ex){note("spaceInvalid");return false;}
    }
    private void move(Vec3 p){pause();commit(cue(),StudioSpatial.move(cue(),head(),p,keyed()));}
    private void surface(){
        var cam=minecraft.gameRenderer.getMainCamera();
        var from=cam.getPosition();
        var hit=minecraft.level.clip(new ClipContext(from,from.add(new Vec3(cam.getLookVector()).scale(96)),
            ClipContext.Block.OUTLINE,ClipContext.Fluid.NONE,minecraft.player));
        if(hit.getType()==HitResult.Type.MISS){note("spaceMiss");return;}
        var p=hit.getLocation();
        if(grid==1)p=Vec3.atCenterOf(hit.getBlockPos()).add(Vec3.atLowerCornerOf(hit.getDirection().getNormal()).scale(.5));
        if(grid==2)p=new Vec3(Math.rint(p.x),Math.rint(p.y),Math.rint(p.z));
        move(p);
    }
    private boolean inPanel(double x,double y){
        return (library || inspector && displayed!=null) && x>=panel && y>=top && y<panelEnd;
    }
    int ruler(int ms){return stripX+12+(int)Math.round((stripWidth-24)*(double)ms/scene().length());}
    private void scrub(double x){
        int at=(int)Math.clamp(Math.round((x-stripX-12)*scene().length()/(stripWidth-24)),0,scene().length());
        int best=7;
        for(int ms:times){int gap=(int)Math.abs(x-ruler(ms));if(gap<best){at=ms;best=gap;}}
        bench.worldSeek(at);
        if(cue()==displayed && displayed!=null)fillFields();
    }
    private void text(GuiGraphics g,String value,int x,int y,int w,int color){
        Ui.text(g,font,UiKit.fit(font,value,w),x,y,color,true);
    }
    @Override public void renderBackground(GuiGraphics g,int x,int y,float dt){}
    @Override public void render(GuiGraphics g,int mx,int my,float dt){
        if(clean)return;
        gizmo.begin();
        for(var q:scene().cues()){
            if(StudioSpatial.active(q,head(),dimension()))
                gizmo.marker(g,q,head());
        }
        var q=current();
        if(q!=null){
            if(q.motion()!=null){
                StudioGizmo.Dot prev=null;
                int stride=Math.max(1,(times.size()+127)/128),i=0;
                for(int ms:times){
                    if(i++%stride!=0)continue;
                    var dot=gizmo.project(StudioSpatial.center(q,ms));
                    StudioGizmo.link(g,prev,dot);prev=dot;
                    if(dot!=null)UiKit.control(g,dot.x()-2,dot.y()-2,5,5,UiKit.accent());
                }
            }
            if(!bench.worldLocked())gizmo.axes(g,font,StudioSpatial.center(q,head()),axis,
                tool==Tool.SCALE && q.effect()!=null && !q.effect().model());
        }
        UiKit.plate(g,barX,2,barWidth,28,UiKit.surface());
        UiKit.plate(g,stripX,bottom+1,stripWidth,height-bottom-5,UiKit.surface());
        if(library || inspector && displayed!=null){
            UiKit.plate(g,panel,top,side,panelEnd-top,UiKit.surface());
            if(library)text(g,tr("materials")+" · "+(page+1),panel+6,top+6,side-12,UiKit.text());
            else{
                String name=displayed.resource()!=null?displayed.resource().name():tr("fx."+displayed.effect().type());
                text(g,name,panel+6,top+5,side-12,UiKit.text());
                if(bench.worldLocked())text(g,tr("lockedTrack"),panel+6,top+19,side-12,UiKit.muted());
                else for(int i=0;i<fields.size();i+=3)
                    text(g,tr("spaceRow"+i/3)+" · "+(fields.size()-i==2?"X Y":"X Y Z"),panel+5,top+18+i/3*rowSize(),side-10,UiKit.muted());
            }
        }
        String info=ClientStudio.now()<messageUntil?message:flight!=null?
            (flight.hint().isEmpty()?tr("spaceFly"):flight.hint()):tr(q==null?"spacePick":keyed()?"spaceEditingKey":"spaceWhole");
        int room=library || inspector && displayed!=null?panel-12:width-16;
        String status=bench.worldStatus();
        int caption=Math.min(room,Math.max(font.width(info),font.width(status))+14);
        UiKit.plate(g,4,top,caption,status.isBlank()?18:31,UiKit.surface());
        text(g,info,10,top+5,caption-10,UiKit.text());
        text(g,status,10,top+18,caption-10,UiKit.muted());
        int cy=bottom+22;
        text(g,StudioDesk.time(head())+" / "+StudioDesk.time(scene().length()),stripX+10,bottom+5,stripWidth-20,UiKit.text());
        UiKit.surface(g,ruler(0),cy-1,stripWidth-24,3,UiKit.border());
        var clip=bench.worldCue();
        if(clip!=null)UiKit.surface(g,ruler(clip.start()),cy-1,Math.max(1,ruler(clip.start()+clip.duration())-ruler(clip.start())),3,UiKit.muted());
        int cursor=ruler(head());
        UiKit.surface(g,ruler(0),cy-1,cursor-ruler(0),3,UiKit.accent());
        int last=-20;
        for(int ms:times){
            int x=ruler(ms);if(x-last<4)continue;last=x;
            UiKit.control(g,x-3,cy-3,7,7,UiKit.accent());
        }
        int r=scrub || Math.abs(mx-cursor)<=8 && Math.abs(my-cy)<=8?7:6;
        UiKit.rounded(g,cursor-r,cy-r,2*r+1,2*r+1,r,UiKit.surface());
        UiKit.rounded(g,cursor-r+1,cy-r+1,2*r-1,2*r-1,r-1,UiKit.text());
        UiKit.surface(g,cursor-1,cy-3,3,7,UiKit.surface());
        super.render(g,mx,my,dt);
    }
    @Override public boolean mouseClicked(double x,double y,int button){
        if(clean){clean=false;refresh();return true;}
        if(button==1 && flight!=null){looking=true;return true;}
        if(button!=0)return super.mouseClicked(x,y,button);
        boolean field=fields.stream().anyMatch(f->f.isMouseOver(x,y));
        if(field)pause();
        if(!field && edited && !applyFields())return true;
        if(!field && getFocused() instanceof EditBox)setFocused(null);
        if(super.mouseClicked(x,y,button))return true;
        if(x>=stripX && x<stripX+stripWidth && y>=bottom && y<height-29){scrub=true;scrub(x);return true;}
        if(inPanel(x,y) || y<top && x>=barX && x<barX+barWidth ||
            y>=bottom && x>=stripX && x<stripX+stripWidth)return true;
        var hit=gizmo.hit(x,y);
        if(hit==null || hasAltDown()){
            UUID id=gizmo.pick(x,y,bench.worldCue()==null?null:bench.worldCue().id());
            select(id);if(id==null || hasAltDown())return true;
            hit=Constraint.FREE;
        }
        var q=cue();if(q==null || bench.worldLocked())return true;
        pause();original=q;
        dragAxis=hit==Constraint.FREE?axis:hit;
        grab=gizmo.grab(StudioSpatial.center(q,head()),dimension(),x,y);
        return true;
    }
    private static double snap(double value){return Math.rint(value);}
    private Cue drag(double x,double y){
        if(hasShiftDown()){x=grab.x()+(x-grab.x())*.1;y=grab.y()+(y-grab.y())*.1;}
        if(tool==Tool.MOVE || original.effect()==null){
            var p=grab.move(x,y,dragAxis);
            double a=p.x(),b=p.y(),c=p.z();
            if(hasControlDown() || grid!=0 || com.mojang.blaze3d.platform.InputConstants.isKeyDown(minecraft.getWindow().getWindow(),GLFW_KEY_LEFT_CONTROL)){
                double k=grid==1?.5:0;
                if(dragAxis==Constraint.X || dragAxis==Constraint.FREE)a=snap(a-k)+k;
                if(dragAxis==Constraint.Y || dragAxis==Constraint.FREE)b=snap(b-k)+k;
                if(dragAxis==Constraint.Z || dragAxis==Constraint.FREE)c=snap(c-k)+k;
            }
            return StudioSpatial.move(original,head(),new Vec3(a,b,c),keyed());
        }
        if(tool==Tool.SCALE && dragAxis==Constraint.Z && original.effect().model())
            return StudioSpatial.depth(original,head(),StudioSpatial.depth(original,head())*Math.exp((x-grab.x()+grab.y()-y)/100),keyed());
        var rotation=tool==Tool.ROTATE && StudioSkyShader.follows(original.effect(),(int)original.sourceTime(head()));
        var fx=grab.drag(original.effect(),x,y,tool,rotation?Constraint.Z:dragAxis);
        var result=StudioSpatial.transform(original,head(),fx,keyed());
        if(tool==Tool.SCALE && dragAxis==Constraint.X && fx.model()){
            double factor=original.effect().placement().width()/fx.placement().width();
            result=StudioSpatial.depth(result,head(),StudioSpatial.depth(original,head())*factor,keyed());
        }
        return result;
    }
    @Override public boolean mouseDragged(double x,double y,int button,double dx,double dy){
        if(looking && flight!=null)return flight.mouseDragged(x,y,0,dx,dy);
        if(scrub){scrub(x);return true;}
        if(grab==null || button!=0)return super.mouseDragged(x,y,button,dx,dy);
        attempt(()->{
            var result=drag(x,y);
            var base=bench.worldScene();
            var cues=new ArrayList<>(base.cues());
            int index=cues.indexOf(original);if(index<0){cancel();return;}
            cues.set(index,result);
            draftScene=new Scene(base.id(),base.name(),base.length(),false,cues,base.markers(),base.camera());
            draft=result;fillFields();
        });
        return true;
    }
    @Override public boolean mouseReleased(double x,double y,int button){
        if(button==1 && looking){looking=false;if(flight!=null)flight.releaseMovement();return true;}
        if(button==0 && scrub){scrub(x);refresh();return true;}
        if(button==0 && grab!=null){
            if(draft!=null)commit(original,draft);else cancel();
            return true;
        }
        return super.mouseReleased(x,y,button);
    }
    @Override public boolean mouseScrolled(double x,double y,double dx,double dy){
        if(clean || grab!=null || edited)return true;
        if(library && inPanel(x,y)){page-=Math.signum(dy);refresh();return true;}
        if(looking && flight!=null)return flight.mouseScrolled(x,y,dx,dy);
        var q=cue();
        if(q==null || q.effect()==null || bench.worldLocked() || dy==0 || y<top || y>=bottom || inPanel(x,y))return true;
        pause();
        attempt(()->{
            var fx=q.effect();var t=StudioPlacement.adjust(fx.placement(),dy,hasShiftDown());
            commit(q,StudioSpatial.transform(q,head(),StudioSpatial.shape(fx,t.width(),t.height(),t.yaw(),t.pitch(),t.roll()),keyed()));
        });
        return true;
    }
    @Override public boolean keyReleased(int key,int scan,int mods){
        if(flight!=null)flight.keyReleased(key,scan,mods);
        return super.keyReleased(key,scan,mods);
    }
    @Override public boolean keyPressed(int key,int scan,int mods){
        if(clean){if(key==GLFW_KEY_ESCAPE || key==GLFW_KEY_F1){clean=false;refresh();}return true;}
        if(key==GLFW_KEY_ESCAPE){
            if(grab!=null || edited || scrub)refresh();
            else if(library){library=false;refresh();}
            else if(flight!=null)endFlight();
            else onClose();
            return true;
        }
        if(getFocused() instanceof EditBox){
            if(key==GLFW_KEY_ENTER || key==GLFW_KEY_KP_ENTER){applyFields();setFocused(null);return true;}
            return super.keyPressed(key,scan,mods);
        }
        if(looking && flight!=null)return flight.keyPressed(key,scan,mods);
        if(grab!=null || scrub)return true;
        if(RivetHud.INTERACT.matches(key,scan)){onClose();return true;}
        if((mods&GLFW_MOD_CONTROL)!=0 || hasControlDown()){
            if(key==GLFW_KEY_Z || key==GLFW_KEY_Y)history(key==GLFW_KEY_Y);
            else if(key==GLFW_KEY_D)duplicate();
            else return super.keyPressed(key,scan,mods);
            return true;
        }
        switch(key){
            case GLFW_KEY_W -> choose(Tool.MOVE,Constraint.FREE);
            case GLFW_KEY_E -> choose(Tool.ROTATE,Constraint.FREE);
            case GLFW_KEY_R -> choose(Tool.SCALE,Constraint.FREE);
            case GLFW_KEY_X,GLFW_KEY_Y,GLFW_KEY_Z -> {
                var a=Constraint.values()[key-GLFW_KEY_X+1];choose(tool,axis==a?Constraint.FREE:a);
            }
            case GLFW_KEY_DELETE -> remove();
            case GLFW_KEY_SPACE -> {bench.worldPlay();refresh();}
            case GLFW_KEY_F1 -> {clean=true;refresh();}
            default -> {return super.keyPressed(key,scan,mods);}
        }
        return true;
    }
}
