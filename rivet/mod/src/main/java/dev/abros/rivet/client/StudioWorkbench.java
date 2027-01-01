package dev.abros.rivet.client;

import com.google.gson.*;
import dev.abros.rivet.core.*;
import dev.abros.rivet.core.StudioProject.*;
import dev.abros.rivet.core.StudioSequence.*;
import java.util.*;
import java.util.function.*;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

/** The sequence is the only editing clock. All selections refer to project time. */
final class StudioWorkbench extends Screen implements RivetUiScreen {
    private Screen parent;
    void returnTo(Screen screen){parent=screen;}
    private StudioSequence doc;
    boolean changedSince(StudioRun.Snapshot run){
        return doc!=null && doc.id().equals(run.scene().id()) && (dirty || doc.revision()!=run.revision());
    }
    private Scene output;
    private final Deque<StudioSequence> undo=new ArrayDeque<>(),redo=new ArrayDeque<>();
    private UUID selected;
    private long frozenPosition=-1,shownRevision=-1;
    private int lane,mark=-1,head,first,zoom=1,offset,rail,properties,deck,lanes,rows,scroll;
    private int leftSize,rightSize,deckSize;
    private String tab="",status="",pending="",operation="";
    private StudioStore.Entry[] projects={};
    private long clock=-1,pausedAt=-1,due,deadline;
    private boolean dirty,drawer,hidden,live,paused;
    private Runnable saved;
    private StudioSequence saving;
    private UUID opening;
    private StudioStore.Entry managing;
    private boolean archived,hasArchive;
    private StudioSequence localCopy;
    private Runnable leaveAfterSave;
    private final List<Consumer<GuiGraphics>> labels=new ArrayList<>();
    private int guide=-1,dragTime=-1;
    private boolean invalidDrop;
    private Clip clipboard;
    private final Set<UUID> multi=new LinkedHashSet<>();
    private boolean copying;
    private int boxX,boxY;
    private String materialDraft="";
    private List<Cue> selection(){
        return doc.tracks().stream().flatMap(t->t.clips().stream()).map(Clip::cue)
            .filter(q->q.id().equals(selected) || multi.contains(q.id())).toList();
    }
    private void erase(){
        if(multi.size()>1){
            var next=doc.batch(multi,0,0,false,true);multi.clear();selected=null;change(next);
        }else if(mark>=0)deleteAnchor();else if(clip()!=null)replace(null);else deleteTrack(lane);
    }
    private void composePanel(int x,int y,int w,int bottom){
        var items=selection();
        var input=addRenderableWidget(UiFields.text(font,x,y,w,20,tr("compositionName"),tr("compositionName"),41,materialDraft,s->materialDraft=s));
        label(tr("clipCount")+" "+items.size()+" / 12",x,y+30,w);
        label(tr("composeHint"),x,y+47,w);
        label(tr("composeVisibility"),x,y+63,w);
        primary(button(x,bottom,w,tr("saveComposition"),()->{
            var name=input.getValue().strip();
            if(!name.matches("[\\p{L}0-9_-][\\p{L}0-9 _-]{0,40}")){status="invalidName";return;}
            var source=StudioMaterial.export(name,items);
            request("installMaterial",name+".json",source);
        }));
    }
    private void clipMenu(int x,int y){
        var options=new ArrayList<UiContextPopup.Item>();
        options.add(new UiContextPopup.Item(Client.tr("studio.transformTime"),()->{drawer=true;basic=true;rebuildWidgets();},false));
        options.add(new UiContextPopup.Item(Client.tr("studio.findClip"),()->{first=Math.max(0,lane-rows/2);seek(clip().cue().start());},false));
        if(!live && clip().cue().effect()!=null && clip().cue().effect().anchor()!=null && ServerMenuClient.may("rivet.studio.cameras"))
            options.add(new UiContextPopup.Item(Client.tr("studio.focusWorld"),()->{
                var a=clip().cue().effect().anchor();
                if(!dimension().equals(a.dimension())){status="camDimension";return;}
                if(!minecraft.level.hasChunkAt(net.minecraft.core.BlockPos.containing(a.x(),a.y(),a.z()))){status="camFar";return;}
                seek(clip().cue().start()+clip().cue().duration()/2);
                minecraft.setScreen(new StudioFlight(this,a));
            },false));
        options.add(new UiContextPopup.Item(Client.tr("studio.copyClip"),()->clipboard=clip(),false));
        if(clipboard!=null && clipboard.cue().motion()!=null && clip().cue().command()==null)
            options.add(new UiContextPopup.Item(Client.tr("studio.pasteMotion"),()->guard(()->animate(clipboard.cue().motion())),false));
        if(ServerMenuClient.may("rivet.studio.assets") && ServerMenuClient.may("rivet.studio.create"))
            options.add(new UiContextPopup.Item(Client.tr("studio.saveComposition"),()->{materialDraft="";tab("compose");},false));
        options.add(new UiContextPopup.Item(Client.tr("studio.delete"),()->guard(this::erase),true));
        minecraft.setScreen(new UiContextPopup(this,x,y,options));
    }
    private Clip underHead(){
        var track=doc.tracks().get(lane);
        for(var clip:track.clips()){
            var q=clip.cue();
            if(q.start()<=head && head<q.start()+q.duration())return clip;
        }
        return null;
    }
    private void split(){
        var target=selected==null?underHead():clip();
        if(target==null || target.cue().command()!=null){status="cutHint";return;}
        var cue=target.cue();
        if(doc.tracks().get(lane).locked()){status="lockedTrack";return;}
        if(head<cue.start()+1 || head>cue.start()+cue.duration()-1){status="cutHint";return;}
        var result=StudioSequence.decode(doc.split(lane,cue.id(),head).json());
        selected=result.tracks().get(lane).clips().stream().map(Clip::cue).filter(q->q.start()==head)
            .findFirst().orElseThrow().id();
        mark=-1;change(result);
    }
    private void paste(Clip source,int ms){
        if(source==null)return;
        var track=doc.tracks().get(lane);
        if(track.locked()){status="lockedTrack";return;}
        int duration=source.cue().duration();
        if(!track.fits(ms,ms+duration)){status="overlap";return;}
        var copy=source.at(ms,duration,true);
        var clips=new ArrayList<>(track.clips());clips.add(copy);
        var tracks=new ArrayList<>(doc.tracks());tracks.set(lane,new Track(track.name(),false,track.muted(),clips));
        var result=StudioSequence.decode(new StudioSequence(2,doc.id(),doc.owner(),doc.revision(),doc.name(),
            Math.max(doc.length(),ms+duration),doc.anchored(),doc.anchors(),tracks,doc.camera(),doc.organization()).json());
        selected=copy.cue().id();mark=-1;head=ms;change(result);reveal();
    }
    private String applyReason(){
        var run=ClientStudio.active();
        if(run==null || run.phase()!=StudioRun.Phase.PAUSED)return "pauseFirst";
        if(!doc.id().equals(run.scene().id()))return "applyProject";
        if(!Objects.equals(doc.camera(),run.scene().camera()))return "camLive";
        if(output.cues().stream().anyMatch(c->c.command()!=null))return "commandsLive";
        if(doc.length()<=run.position())return "applyShort";
        if(!dirty && doc.revision()<=run.revision())return "applySame";
        return "";
    }
    private void seek(int target){
        clock=-1;pausedAt=-1;head=Math.clamp(target,0,doc.length());reveal();rebuildWidgets();
    }
    private void previewDrag(double x,double y){
        ghost=null;guide=dragTime=-1;invalidDrop=false;
        if(y<lanes || y>=height || x<rail || x>=width)return;
        int dest=drag==5?first+(int)(y-lanes)/24:lane;
        if(dest>=doc.tracks().size()){invalidDrop=true;return;}
        var q=clip().cue();
        var grip=drag==5?StudioTimeline.Grip.BODY:drag==6?StudioTimeline.Grip.START:StudioTimeline.Grip.END;
        int raw=time(x)-origin;
        var snap=doc.snap(q,grip,raw,head,!snapping || hasAltDown()?-1:Math.max(1,5*span()/timelineWidth()));
        for(int shift:new int[]{snap.delta(),raw}){
            int start=q.start()+(drag==7?0:shift),duration=q.duration()+(drag==5?0:drag==6?-shift:shift);
            if(start<0 || duration<1 || start+duration>doc.length())continue;
            try{
                ghost=drag==5 && (multi.size()>1 || copying)
                    ?doc.batch(multi.size()>1?multi:Set.of(selected),shift,dest-lane,copying,false)
                    :doc.move(selected,dest,start,duration,false);
                guide=shift==snap.delta()?snap.guide():-1;
                dragTime=drag==7?start+duration:start;
                return;
            }catch(IllegalArgumentException ignored){ /* Try the raw pointer if a snap collides. */ }
        }
        invalidDrop=true;
    }
    private int drag,origin;
    private double anchorGrab;
    private int anchorTime;
    private int anchorAt(double x,double y){
        if(y<deck+46 || y>=deck+64)return -1;
        for(int i=doc.anchors().size()-1;i>=0;i--){
            var a=doc.anchors().get(i);
            int px=pixel(a.ms());
            if(px<rail+6 || px>width-8)continue;
            int end=Math.min(px+14+font.width(a.name()),pixel(doc.next(a.ms(),false))-4);
            if(x>=px-4 && x<=Math.max(px+8,end))return i;
        }
        return -1;
    }
    private void moveAnchor(double x,double y){
        int ms=doc.anchors().get(mark).ms();
        anchorTime=ms;
        if(Math.abs(x-anchorGrab)<2 || x<rail+4 || x>width-6 || y<deck+24 || y>=height)return;
        int target=ms+(int)Math.round((x-anchorGrab)*span()/timelineWidth());
        if(snapping && !hasAltDown()){
            int gap=Math.max(1,5*span()/timelineWidth());
            int closest=target;
            for(var track:doc.tracks())for(var c:track.clips()){
                var q=c.cue();
                for(int edge:new int[]{q.start(),q.start()+q.duration()}){
                    int d=Math.abs(edge-target);
                    if(edge>0 && edge<doc.length() && d<gap){gap=d;closest=edge;}
                }
            }
            target=closest;
        }
        if(doc.relocateAnchor(mark,target)!=doc)anchorTime=target;
    }
    private void deleteAnchor(){
        var values=new ArrayList<>(doc.anchors());
        var deleted=values.remove(mark);
        values.replaceAll(a->a.gate()!=null && Objects.equals(a.gate().target(),deleted.ms())
            ?new Anchor(a.ms(),a.name(),a.stop(),a.gate().target(null)):a);
        mark=-1;drawer=false;
        change(doc.edit(doc.tracks(),values));
    }
    private StudioPlacement placement;
    private StudioPlacement.Tool worldTool=StudioPlacement.Tool.MOVE;
    private StudioPlacement.Constraint axis=StudioPlacement.Constraint.FREE;
    private boolean worldSelection(){
        return !live && clip()!=null && clip().cue().effect()!=null && clip().cue().effect().anchor()!=null &&
            !doc.tracks().get(lane).locked();
    }
    private void selectTool(StudioPlacement.Tool mode){
        worldTool=mode;axis=StudioPlacement.Constraint.FREE;rebuildWidgets();
    }
    private void constrain(StudioPlacement.Constraint next){
        if(worldTool==StudioPlacement.Tool.SCALE && next==StudioPlacement.Constraint.Z)return;
        axis=axis==next?StudioPlacement.Constraint.FREE:next;rebuildWidgets();
    }
    private void worldTools(int x,int end){
        var tools=StudioPlacement.Tool.values();
        for(int i=0;i<tools.length;i++){
            var mode=tools[i];
            var option=button(x+22*i,34,21,"WER".substring(i,i+1),()->selectTool(mode));
            UiActions.quiet(option,worldTool==mode);
            option.setTooltip(Tooltip.create(Component.literal(tr("world"+mode))));
        }
        if(end-x<94)return;
        var constraint=button(x+67,34,26,axis==StudioPlacement.Constraint.FREE?"—":axis.name(),()->{
            var axes=StudioPlacement.Constraint.values();
            choices(x+67,55,Arrays.stream(axes).limit(worldTool==StudioPlacement.Tool.SCALE?3:4)
                .map(v->v==StudioPlacement.Constraint.FREE?tr("axisFree"):v.name()).toList(),i->constrain(axes[i]));
        });
        constraint.setTooltip(Tooltip.create(Client.tr("studio.axisLock")));
    }
    private StudioEffect draftEffect;
    private void updateEffect(StudioEffect effect){
        var c=clip();
        if(c==null || doc.tracks().get(lane).locked())return;
        var data=Json.GSON.toJsonTree(c.cue()).getAsJsonObject();
        data.add("effect",Json.GSON.toJsonTree(effect));
        replace(new Clip(Json.GSON.fromJson(data,Cue.class),c.audience()));
    }
    private StudioEffect placed(StudioEffect fx){
        var camera=minecraft.gameRenderer.getMainCamera();
        var v=camera.getPosition().add(new net.minecraft.world.phys.Vec3(camera.getLookVector()).scale(18));
        if(StudioWorldEdit.owns(this))v=camera.getPosition().add(new net.minecraft.world.phys.Vec3(camera.getLookVector()).scale(7));
        // The live world extends behind the timeline. Aim at the visible monitor centre.
        double unit=36*Math.tan(Math.toRadians(minecraft.options.fov().get())*.5)/height;
        if(!StudioWorldEdit.owns(this))v=v.add(new net.minecraft.world.phys.Vec3(camera.getUpVector()).scale((height-deck-26)*.5*unit))
            .add(new net.minecraft.world.phys.Vec3(camera.getLeftVector()).scale((properties-rail)*.5*unit));
        var point=new StudioPoint(minecraft.level.dimension().location().toString(),v.x,v.y,v.z);
        var def=StudioSkyShader.definition(fx);
        return new StudioEffect(fx.type(),fx.size(),point,fx.audience(),
            new StudioEffect.Transform(def==null?10:def.width(),def==null?9:def.height(),Math.IEEEremainder(camera.getYRot(),360),camera.getXRot(),0),fx.shape(),fx.binding());
    }
    private final StudioMonitor monitor=new StudioMonitor();
    private StudioMonitor.Area area(){return StudioMonitor.fit(rail,58,width-properties-rail,deck-90,width,height);}
    StudioPath.Pose monitorPose(){
        if(doc==null || live || ClientStudio.active()!=null || minecraft==null || minecraft.level==null ||
            minecraft.player==null || !minecraft.player.isAlive() || minecraft.getCameraEntity()!=minecraft.player ||
            !ServerMenuClient.may("rivet.studio.cameras"))return null;
        if(sample!=null && sample.camera()!=null)return sample.camera().sample(samplePosition(),sample.length(),StudioCamera.body());
        var path=doc.camera();
        if(path==null || head>=doc.length() || !path.dimension().equals(dimension()) ||
            path.at(head,doc.length())==null || previewViewer!=null &&
            views.getOrDefault(previewViewer,Set.of()).contains(StudioCast.Option.FREE))return null;
        return path.sample(head,doc.length(),StudioCamera.body());
    }
    @Override public void removed(){
        stopSample();motionDraft=null;super.removed();
    }
    private double grabXOverlay,grabYOverlay;
    private StudioOverlayBox grabBox;
    private double priorDirection,rotation;
    private StudioOverlayBox.Grip grip=StudioOverlayBox.Grip.MOVE;

    StudioOverlayBox overlayBox(){
        if(live || drawer || popup() || sample!=null || sampling || audienceScreen || selected==null)return null;
        var c=clip();
        if(c==null || !overlay(c.cue()) || !inside(c.cue()) || doc.tracks().get(lane).locked()
            || doc.tracks().get(lane).muted() || Boolean.TRUE.equals(c.cue().locked()))return null;
        var q=preview().cues().stream().filter(item->item.id().equals(selected)).findFirst().orElse(null);
        if(q==null)return null;
        long time=q.clock(head,0,pausedTime());
        if(q.opacity(time)<=.02f)return null;
        return StudioFrame.bounds(q,time,area(),width,height);
    }
    private StudioMotion sized(Cue q,StudioMotion.Channel axis,int at,double value){
        var m=q.animation();
        var old=m.keys().stream().filter(k->k.channel()==axis && k.ms()==at).findFirst().orElse(null);
        return m.key(old,new StudioMotion.Key(axis,at,value,old==null?StudioMotion.Curve.of(StudioMotion.Ease.BOTH):old.curve()));
    }
    private void commitOverlay(StudioMotion value,StudioMotion.Channel axis){
        section=3;graph=false;channel=axis;inspected=selected;
        animate(value);
    }
    private StudioMotion motionDraft;
    private static boolean overlay(Cue q){
        return q.kind()==Kind.TITLE || q.kind()==Kind.IMAGE || q.effect()!=null && q.effect().anchor()==null;
    }
    private boolean startOverlayDrag(double x,double y){
        grabBox=overlayBox();
        if(grabBox==null || !monitor.issue(monitorPose()).isEmpty())return false;
        grip=grabBox.hit(x,y);
        if(grip==null)return false;
        var c=clip();
        head=(int)c.cue().clock(head,0,pausedTime());
        priorDirection=grabBox.direction(x,y);
        rotation=0;
        gestureTime=(int)c.cue().sourceTime(head);grabXOverlay=x;grabYOverlay=y;drag=20;clock=-1;pausedAt=-1;return true;
    }
    private void dragOverlay(double x,double y){
        var q=clip().cue();
        var m=q.animation();
        if(grip==StudioOverlayBox.Grip.ROTATE){
            if(Math.hypot(x-grabBox.cx(),y-grabBox.cy())<3)return;
            double direction=grabBox.direction(x,y);
            rotation+=Math.IEEEremainder(direction-priorDirection,360);
            priorDirection=direction;
            var axis=StudioMotion.Channel.ANGLE;
            double angle=Math.clamp(m.value(axis,gestureTime)+rotation,-3600,3600);
            motionDraft=sized(q,axis,gestureTime,Math.round(angle*10)/10d);
            return;
        }
        if(Math.hypot(x-grabXOverlay,y-grabYOverlay)<2){motionDraft=null;return;}
        int at=gestureTime;
        if(grip!=StudioOverlayBox.Grip.MOVE){
            var axis=grip.channel();
            motionDraft=sized(q,axis,at,grabBox.resize(grip,x-grabXOverlay,y-grabYOverlay,m.value(axis,at)));
            return;
        }
        var area=area();
        boolean snap=!hasAltDown();
        double ox=grabBox.cx()-area.x()-area.w()*.5,oy=grabBox.cy()-area.y()-area.h()*.5;
        double dx=StudioOverlayBox.snap(ox+x-grabXOverlay,snap)-ox;
        double dy=StudioOverlayBox.snap(oy+y-grabYOverlay,snap)-oy;
        motionDraft=m.position(at,Math.clamp(m.value(StudioMotion.Channel.X,at)+100*dx/area.w(),-100,100),
            Math.clamp(m.value(StudioMotion.Channel.Y,at)-100*dy/area.h(),-100,100));
    }
    private boolean monitor(double x,double y){
        var box=area();
        return !live && !drawer && x>=box.x() && x<box.x()+box.w() && y>=box.y() && y<box.y()+box.h();
    }
    private boolean movable(){
        var c=clip();
        return c!=null && !doc.tracks().get(lane).locked() && c.cue().effect()!=null
            && c.cue().effect().anchor()!=null && c.cue().opacity(head)>0;
    }
    private boolean beginPlacement(double x,double y){
        var camera=minecraft.gameRenderer.getMainCamera();
        var fx=clip().cue().effect();var a=fx.anchor();
        if(!minecraft.level.dimension().location().toString().equals(a.dimension()))return false;
        var dir=new net.minecraft.world.phys.Vec3(a.x(),a.y(),a.z()).subtract(camera.getPosition());
        double depth=dir.dot(new net.minecraft.world.phys.Vec3(camera.getLookVector()));
        if(depth<.1)return false;
        var l=camera.getLeftVector();var u=camera.getUpVector();
        placement=new StudioPlacement(x,y,a,new StudioPlacement.Axis(-l.x,-l.y,-l.z),new StudioPlacement.Axis(u.x,u.y,u.z),
            depth*2*Math.tan(Math.toRadians(monitorPose()==null?minecraft.options.fov().get():monitorPose().fov())*.5)/area().h());
        gestureTime=(int)clip().cue().sourceTime(head);draftEffect=fx;clock=-1;pausedAt=-1;
        return true;
    }
    private StudioSequence ghost;

    private String tr(String key){return Client.text("studio."+key);}
    StudioWorkbench(){super(Component.literal("Rivet Studio"));}
    private StudioSequence fresh(){
        return new StudioSequence(2,UUID.randomUUID(),minecraft.player.getUUID(),0,tr("new"),30000,false,List.of(),
            java.util.stream.IntStream.rangeClosed(1,3).mapToObj(i->new Track(tr("lane")+" "+i,false,false,List.of())).toList(),null);
    }
    private Track track(int n){
        var names=new HashSet<String>();
        if(doc!=null)for(var t:doc.tracks())names.add(t.name());
        while(names.contains(tr("lane")+" "+n))n++;
        return new Track(tr("lane")+" "+n,false,false,List.of());
    }
    private boolean warming,preflightReady;
    private Set<UUID> warmed=Set.of();
    private String progress="";
    private List<StudioPackage.Entry> packages=List.of();
    private void load(StudioSequence value){
        rememberAudience();
        warming=preflightReady=false;progress="";
        restored=null;doc=value;output=doc.playback().scenes().getFirst();dirty=false;localCopy=null;
        solo=-1;previewViewer=null;multi.clear();undo.clear();redo.clear();clipboard=null;excluded.clear();picked.clear();views.clear();specific=true;
        var last=audiences.get(value.id());
        if(last!=null){
            picked.addAll(last.members());picked.retainAll(online().keySet());
            views.putAll(last.options());
        }
        stopSample();filter="";browser.selected=browser.query="";browser.top=0;requested.clear();head=offset=lane=first=scroll=0;zoom=1;selected=null;mark=-1;
        tab=status="";drawer=false;clock=-1;pausedAt=-1;
    }
    private void bad(){status="invalid";}
    void replaceCamera(StudioPath path){change(doc.withCamera(path));}
    private void change(StudioSequence value){
        if(value.equals(doc))return;
        int bytes;
        try{
            value.playback();
            bytes=value.json().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if(bytes>StudioSequence.DOCUMENT_BYTES-20){status="projectTooLarge";return;}
        }
        catch(IllegalArgumentException ex){status="projectTooLarge";return;}
        undo.push(doc);
        int budget=Math.clamp(Runtime.getRuntime().maxMemory()/64,4*1024*1024,64*1024*1024);
        while(undo.size()>Math.max(1,budget/Math.max(1024,bytes*4)))undo.removeLast();
        redo.clear();set(value);
    }
    private void set(StudioSequence value){
        if(solo>=0 && solo<doc.tracks().size()){
            var old=doc.tracks().get(solo);
            int moved=value.tracks().indexOf(old);
            if(moved>=0)solo=moved;
            else if(value.tracks().size()!=doc.tracks().size())solo=-1;
        }
        warming=preflightReady=false;progress="";
        doc=value.version(doc.revision());output=doc.playback().scenes().getFirst();
        if(pending.isEmpty())leaveAfterSave=null;
        dirty=true;due=ClientStudio.now()+1100;status="unsaved";clock=-1;pausedAt=-1;
        head=Math.min(doc.length(),head);lane=Math.min(lane,doc.tracks().size()-1);
        if(mark>=doc.anchors().size())mark=-1;
        if(selected!=null && clip()==null)selected=null;
        rebuildWidgets();
    }
    private void history(boolean forward){
        multi.clear();var source=forward?redo:undo;
        if(source.isEmpty())return;
        (forward?undo:redo).push(doc);
        var next=source.pop();
        if(selected!=null)for(int i=0;i<next.tracks().size();i++){
            if(next.tracks().get(i).clips().stream().anyMatch(c->c.cue().id().equals(selected))){lane=i;break;}
        }
        mark=-1;set(next);
    }
    private Clip clip(){
        for(var c:doc.tracks().get(lane).clips())if(c.cue().id().equals(selected))return c;
        return null;
    }
    private boolean reading;
    private StudioAsset preload;
    private final Set<StudioAsset> requested=new HashSet<>();
    private void exportProject(){
        if(reading)return;
        var project=doc;
        var root=minecraft.gameDirectory.toPath();
        reading=true;status="preparing";
        try{
            java.util.concurrent.CompletableFuture.supplyAsync(()->{
                try{return StudioTemplate.export(root,project);}
                catch(java.io.IOException failure){throw new java.util.concurrent.CompletionException(failure);}
            },Client.NETWORK).whenComplete((file,error)->minecraft.execute(()->{
                reading=false;
                if(doc==project)status=error==null?"exportDone":"error";
            }));
        }catch(java.util.concurrent.RejectedExecutionException busy){reading=false;status="error";}
    }
    private void importProject(java.nio.file.Path path){
        if(live || minecraft.player==null){status="importError";return;}
        var player=minecraft.player;
        var owner=player.getUUID();
        reading=true;
        try{
            java.util.concurrent.CompletableFuture.supplyAsync(()->{
                try{return StudioTemplate.readSequence(path,owner);}
                catch(java.io.IOException failure){throw new java.util.concurrent.CompletionException(failure);}
            },Client.NETWORK).whenComplete((project,error)->minecraft.execute(()->{
                reading=false;
                if(minecraft.player!=player || minecraft.screen!=this || live)return;
                if(error!=null){status="importError";return;}
                var playback=project.playback();
                boolean commands=project.tracks().stream().flatMap(t->t.clips().stream()).anyMatch(c->c.cue().command()!=null);
                if(playback.hasCamera() && !ServerMenuClient.may("rivet.studio.cameras")
                    || playback.hasMedia() && !ServerMenuClient.may("rivet.studio.assets")
                    || commands && !ServerMenuClient.may("rivet.studio.execute")){status="importError";return;}
                minecraft.setScreen(new UiConfirmDialog(ok->{
                    if(minecraft.player!=player)return;
                    minecraft.setScreen(this);
                    if(!ok || live)return;
                    Runnable open=()->{load(project);dirty=true;due=ClientStudio.now()+1100;rebuildWidgets();};
                    if(dirty)flush(open);else open.run();
                },Component.literal(project.name()),Client.tr(commands?"studio.importCommands":"studio.importCopy")));
            }));
        }catch(java.util.concurrent.RejectedExecutionException busy){reading=false;status="error";}
    }
    private int videoKiB,packKiB,modelKiB,imagePixels=2097152,mediaKiB=-1,projectMiB=1,projectFiles=8,projectPixels=4194304;
    private String retryHash;
    private Object usageScene;
    private String usage="",usageHint="";
    private String mediaUsage(StudioProject.Scene scene,boolean display){
        var files=StudioAsset.manifest(List.of(scene));
        long bytes=0,pixels=0;
        for(var f:files){bytes+=f.memoryBytes();pixels+=(long)f.width()*f.height();}
        if(display){
            usageScene=scene;
            usage=String.format(java.util.Locale.ROOT,"%.1f/%d MiB · %d/%d",bytes/1048576.0,projectMiB,files.size(),projectFiles);
            usageHint=tr("mediaUsage")+" "+usage+" · "+pixels+"/"+projectPixels+" px";
        }
        if(files.size()>projectFiles)return "tooManyMedia";
        if(bytes>projectMiB*1048576L)return "largeMedia";
        return pixels>projectPixels?"largePixels":"";
    }
    private StudioImport uploading;
    private String uploadToken;
    private long sent;

    private void pickFile(){
        if(reading || !pending.isEmpty()){status="preparing";return;}
        var player=minecraft.player;
        var title=tr("pickMedia");
        reading=true;
        java.util.concurrent.CompletableFuture.supplyAsync(()->StudioImport.choose(title),Client.NETWORK)
            .whenComplete((path,error)->minecraft.execute(()->{
                reading=false;
                if(minecraft.screen!=this || player!=minecraft.player)return;
                if(error!=null)status="importError";
                else if(path!=null)onFilesDrop(List.of(path));
            }));
    }
    private void readMedia(List<java.nio.file.Path> paths){
        var path=paths.getFirst();
        if(!ServerMenuClient.supports("studio-upload") || mediaKiB<=0){
            status=mediaKiB==0?"mediaOff":"mediaUnsupported";return;
        }
        var player=minecraft.player;
        var root=minecraft.gameDirectory.toPath();
        var filename=path.getFileName().toString().toLowerCase(Locale.ROOT);
        int limit=filename.endsWith(".glb")?modelKiB:filename.endsWith(".rivetpack")?packKiB:
            StudioImport.video(filename)?videoKiB:mediaKiB,pixels=imagePixels;
        if((filename.endsWith(".rivetpack") || StudioImport.video(filename) || paths.size()>1) &&
            !ServerMenuClient.supports("studio-pack")){status="mediaUnsupported";return;}
        reading=true;status="preparing";
        java.util.concurrent.CompletableFuture.supplyAsync(()->{
            try{return paths.size()>1?StudioVideo.sequence(paths,Math.min(limit,65536)*1024):StudioImport.read(path,limit,pixels,root);}
            catch(Exception e){throw new java.util.concurrent.CompletionException(e);}
        },Client.NETWORK).whenComplete((file,error)->minecraft.execute(()->{
            reading=false;
            if(minecraft.screen!=this || minecraft.player!=player)return;
            if(error!=null){
                if(error.getCause() instanceof StudioVideo.MissingCodec){
                    var release=StudioCodec.release();
                    if(release==null){status="videoCodec";return;}
                    minecraft.setScreen(new UiConfirmDialog(ok->{
                        minecraft.setScreen(this);
                        if(!ok || player!=minecraft.player)return;
                        status="codecInstalling";reading=true;
                        java.util.concurrent.CompletableFuture.runAsync(()->{
                            try{StudioCodec.install(root,release);}
                            catch(Exception failure){throw new java.util.concurrent.CompletionException(failure);}
                        },Client.NETWORK).whenComplete((nil,failed)->minecraft.execute(()->{
                            reading=false;
                            if(minecraft.screen!=this || player!=minecraft.player)return;
                            if(failed!=null){status="codecFailed";return;}
                            readMedia(paths);
                        }));
                    },Component.literal(tr("codecInstall")+" "+release.version()+"?"),
                        Component.literal("imageio-ffmpeg · PyPI · "+((release.size()+1048575)/1048576)+" MiB\n"+tr("codecHint"))));
                    return;
                }
                status="uploadFailed";
                return;
            }
            if(file.name().endsWith(".rivetpack") && !ServerMenuClient.supports("studio-pack")){status="mediaUnsupported";return;}
            status="";
            minecraft.setScreen(new UiConfirmDialog(ok->{
                if(minecraft.player!=player)return;
                minecraft.setScreen(this);
                if(!ok)return;
                if(!pending.isEmpty()){status="preparing";return;}
                uploading=file;uploadToken=UUID.randomUUID().toString();sent=0;uploadOpened=false;sendPart();
            },Client.tr("studio.upload"),Component.literal(file.name()+" · "+file.details()+" · "+
                ((file.size()+1023)/1024)+" / "+limit+" KiB\n"+tr("uploadHint"))));
        }));
    }
    private void sendPart(){
        var file=uploading;
        long at=sent;
        boolean disk=file.source()!=null || file.name().endsWith(".rivetpack");
        int part=disk?StudioFileWindow.WINDOW:ServerMenuClient.supports("studio-pack")?StudioAsset.PART:5400;
        pending=UUID.randomUUID().toString();operation="uploadMedia";status="preparing";
        deadline=ClientStudio.now()+(disk?300000:22000);
        String ticket=pending;
        var player=minecraft.player;
        java.util.concurrent.CompletableFuture.supplyAsync(()->{
            try{
                if(!disk)return Arrays.copyOfRange(file.bytes(),(int)at,(int)Math.min(at+part,file.size()));
                if(at==0 && !uploadOpened)return new byte[0];
                if(file.source()==null)return Arrays.copyOfRange(file.bytes(),(int)at,(int)Math.min(at+part,file.size()));
                return StudioFileWindow.read(file.source(),at,file.size(),StudioFileWindow.WINDOW);
            }catch(Exception failed){throw new java.util.concurrent.CompletionException(failed);}
        },Client.NETWORK).whenComplete((bytes,error)->minecraft.execute(()->{
            if(minecraft.player!=player || minecraft.screen!=this || file!=uploading || !ticket.equals(pending))return;
            if(error!=null){uploading=null;pending="";status="uploadFailed";return;}
            for(int i=0;i<Math.max(1,bytes.length);i+=part){
                var q=new JsonObject();
                q.addProperty("action","studio");q.addProperty("op","uploadMedia");q.addProperty("sequence",true);
                q.addProperty("name",file.name());q.addProperty("upload",uploadToken);
                q.addProperty("offset",at+i);q.addProperty("length",file.size());
                if(disk)q.addProperty("sha",file.hash());
                q.addProperty("bytes",Base64.getEncoder().encodeToString(Arrays.copyOfRange(bytes,i,Math.min(i+part,bytes.length))));
                q.addProperty("request",ticket);ServerMenuClient.request(q);
            }
            sent=at+bytes.length;
        }));
    }
    private boolean uploadOpened;

    @Override public void onFilesDrop(List<java.nio.file.Path> paths){
        if(!reading && paths.size()==1 && pending.isEmpty() && ServerMenuClient.may("rivet.studio.create")
            && paths.getFirst().getFileName().toString().endsWith(".rivetstudio")){
            importProject(paths.getFirst());return;
        }
        if(reading || paths.isEmpty() || paths.size()>120 || !pending.isEmpty() || !ServerMenuClient.may("rivet.studio.create")
            || !ServerMenuClient.may("rivet.studio.assets")){status="importError";return;}
        var player=minecraft.player;
        var path=paths.getFirst();
        if(paths.size()>1 || StudioImport.accepts(path.getFileName().toString())){readMedia(List.copyOf(paths));return;}
        reading=true;
        try{
            java.util.concurrent.CompletableFuture.supplyAsync(()->{
                try{return StudioMaterial.source(path);}
                catch(java.io.IOException failure){throw new java.util.concurrent.CompletionException(failure);}
            },Client.NETWORK).whenComplete((source,error)->minecraft.execute(()->{
                reading=false;
                if(minecraft.player!=player || minecraft.screen!=this)return;
                if(error!=null){status="importError";return;}
                String file=path.getFileName().toString();
                minecraft.setScreen(new UiConfirmDialog(ok->{
                    if(minecraft.player!=player)return;
                    minecraft.setScreen(this);
                    if(ok)request("installMaterial",file,source);
                },Client.tr("studio.upload"),Component.literal(file+" · "+tr("uploadHint"))));
            }));
        }catch(java.util.concurrent.RejectedExecutionException busy){reading=false;status="error";}
    }
    private void leave(Runnable next){
        if(!dirty){leaveAfterSave=null;next.run();return;}
        if(!pending.isEmpty() && !operation.equals("save")){status="preparing";return;}
        leaveAfterSave=next;
        if(due==Long.MAX_VALUE && pending.isEmpty()){recoveryMenu();return;}
        flush(this::finishLeaving);
    }
    private void finishLeaving(){
        var next=leaveAfterSave;
        leaveAfterSave=null;
        if(next!=null && minecraft.screen==this)next.run();
    }
    private StudioDrafts drafts;
    private List<StudioSequence> recoverable=List.of();
    private UUID restored;
    private static java.util.concurrent.CompletableFuture<Void> writes=java.util.concurrent.CompletableFuture.completedFuture(null);
    private void draftIO(StudioSequence write,UUID remove,boolean prompt){
        var store=drafts;
        var client=minecraft;
        writes=writes.handleAsync((unused,previous)->{
            try{
                if(write!=null)store.write(write);
                if(remove!=null)store.remove(remove);
                var list=store.list();
                client.execute(()->{
                    recoverable=list;
                    if(write!=null && doc==write && dirty)localCopy=write;
                    if(prompt && !list.isEmpty() && client.screen==this && !dirty && pending.isEmpty())draftMenu();
                    else if(tab.equals("list") && client.screen==this)rebuildWidgets();
                    if(write!=null && doc==write && due==Long.MAX_VALUE)recoveryMenu();
                });
            }catch(Exception failure){
                client.execute(()->{if(write==doc || prompt){status="draftFailed";if(due==Long.MAX_VALUE)recoveryMenu();}});
            }
            return null;
        },Client.NETWORK);
    }
    private void draftMenu(){
        if(dirty || !pending.isEmpty() || live)return;
        var items=new ArrayList<UiContextPopup.Item>();
        for(var draft:recoverable)items.add(new UiContextPopup.Item(Component.literal(tr("restoreCopy")+" · "+draft.name()),()->{
            if(dirty || !pending.isEmpty() || live)return;
            var copy=new StudioSequence(2,UUID.randomUUID(),draft.owner(),0,draft.name(),draft.length(),draft.anchored(),
                draft.anchors(),draft.tracks(),draft.camera(),draft.organization());
            load(copy);restored=draft.id();set(copy);
            due=Long.MAX_VALUE;localCopy=doc;status="localCopy";
        },false));
        minecraft.setScreen(new UiContextPopup(this,8,30,items,Client.tr("studio.draftFound")));
    }
    private void saveFailed(){
        due=Long.MAX_VALUE;
        saved=null;
        if(!dirty || localCopy==doc){recoveryMenu();return;}
        draftIO(doc,null,false);
    }
    private void recoveryMenu(){
        if(minecraft.screen!=this || !dirty || !pending.isEmpty())return;
        var snapshot=doc;
        var items=new ArrayList<UiContextPopup.Item>();
        var heading=Component.literal(restored!=null && status.equals("localCopy")?tr("draftRecovered"):
            tr(status)+" · "+tr(localCopy==doc?"localCopy":"noCopy"));
        items.add(new UiContextPopup.Item(Client.tr("studio.retry"),()->flush(this::finishLeaving),false));
        items.add(new UiContextPopup.Item(Client.tr("studio.export"),this::exportProject,false));
        items.add(new UiContextPopup.Item(Client.tr("studio.discard"),()->minecraft.setScreen(new UiConfirmDialog(ok->{
            minecraft.setScreen(this);
            if(!ok || doc!=snapshot || !pending.isEmpty())return;
            draftIO(null,doc.id(),false);
            load(fresh());
            if(leaveAfterSave==null)tab("list");else finishLeaving();
        },Client.tr("studio.discard"),Client.tr("studio.discardHint"))),true));
        minecraft.setScreen(new UiContextPopup(this,8,30,items,heading));
    }
    private void manage(StudioStore.Entry entry,String action){
        if(dirty || !pending.isEmpty()){status=dirty?"unsaved":"preparing";return;}
        var dialog=new UiConfirmDialog(ok->{
            minecraft.setScreen(this);
            if(!ok || dirty || !pending.isEmpty())return;
            managing=entry;
            request(action,null);
        },Client.tr("studio."+action),Component.literal(entry.name()+" · "+tr(action+"Hint")));
        minecraft.setScreen(action.equals("delete")?dialog.dangerous():dialog);
    }
    private void request(String op,String file){request(op,file,null);}
    private void request(String op,String file,JsonObject source){
        if(!pending.isEmpty()){status="preparing";return;}
        var q=new JsonObject();
        q.addProperty("action","studio");q.addProperty("sequence",true);q.addProperty("op",op);
        q.addProperty("id",(op.equals("open")?opening:doc.id()).toString());
        if(op.equals("list") && archived)q.addProperty("archived",true);
        if(Set.of("archive","restore","delete").contains(op)){
            q.addProperty("id",managing.id().toString());
            q.addProperty("revision",managing.revision());
            if(op.equals("delete") && !archived)q.addProperty("activeProject",true);
        }
        if(file!=null && !op.equals("play"))q.addProperty("name",file);
        if(source!=null)q.add("source",source);
        if(op.equals("image")){
            q.addProperty("largeMedia",true);
            if(retryHash!=null)q.addProperty("hash",retryHash);
            else if(preload==null && ServerMenuClient.supports("studio-stream"))q.addProperty("describe",true);
        }
        if(op.equals("image") && preload!=null)q.addProperty("hash",preload.hash());
        if(op.equals("image") && q.has("hash"))StudioTextures.offsets(q,List.of(Json.str(q,"hash")));
        if(op.equals("save") && !ServerMenuClient.supports("studio-text") &&
            output.cues().stream().anyMatch(c->c.styles()!=null || c.text().length()>160)){
            status="mediaUnsupported";saveFailed();return;
        }
        if(op.equals("save")){if(localCopy!=doc)draftIO(doc,null,false);saving=doc;q.add("project",doc.storage());}
        if(op.equals("apply")){
            var run=ClientStudio.active();
            if(!applyReason().isEmpty()){status=applyReason();return;}
            q.addProperty("run",run.run().toString());
        }
        boolean warm=op.equals("prepare");
        if(op.equals("apply") || op.equals("play") || warm){
            q.addProperty("revision",doc.revision());q.addProperty("index",0);q.addProperty("position",0);
            if(op.equals("play") && !ServerMenuClient.supports("studio-motion")){status="mediaUnsupported";return;}
            walkingPreview=op.equals("play") && "walk".equals(file);
            if(walkingPreview){
                // Private viewing keeps the author's body free, independently of saved cast roles.
                q.addProperty("position",head>=doc.length()?0:head);
                q.add("views",Json.GSON.toJsonTree(Map.of(minecraft.player.getUUID(),Set.of(StudioCast.Option.FREE))));
            }else if(warm || op.equals("play") && file!=null){
                var cast=new LinkedHashMap<UUID,Set<StudioCast.Role>>();
                boolean open=!specific && ServerMenuClient.supports("studio-rfx");
                var current=audienceNow();
                if(open)q.add("exceptions",Json.GSON.toJsonTree(excluded));
                else{
                    for(var id:specific?picked:current)cast.put(id,Set.of(StudioCast.Role.PARTICIPANT));
                    cast.put(minecraft.player.getUUID(),Set.of(StudioCast.Role.PARTICIPANT));
                    q.add("cast",Json.GSON.toJsonTree(cast));
                }
                warming=warm;preflightReady=false;if(warm)StudioReport.clear();progress="";
                if(warm)warmed=Set.copyOf(current);
                var options=new HashMap<>(views);
                options.keySet().removeIf(id->!inAudience(id));
                if(!options.isEmpty())q.add("views",Json.GSON.toJsonTree(options));
            }
            if(file!=null && file.equals("live"))q.addProperty("live",true);
        }
        pending=UUID.randomUUID().toString();operation=op;deadline=ClientStudio.now()+StudioTextures.timeout();
        q.addProperty("request",pending);status=op.equals("save")?"saving":"preparing";
        ServerMenuClient.request(q);
        if(warm && tab.equals("cast"))rebuildWidgets();
    }
    private void flush(Runnable then){
        if(!pending.isEmpty()){if(operation.equals("save"))saved=then;else status="preparing";return;}
        if(!dirty && doc.revision()>0){then.run();return;}
        saved=then;request("save",null);
    }
    boolean receive(JsonObject packet){
        if(monitor.receive(packet))return true;
        if(!rosterTicket.isEmpty() && rosterTicket.equals(Json.opt(packet,"request",""))){
            rosterTicket="";
            if(packet.has("roster")){
                var page=packet.getAsJsonObject("roster");
                for(var row:page.getAsJsonArray("entries")){
                    var entry=row.getAsJsonObject();var id=UUID.fromString(Json.str(entry,"uuid"));
                    if(!id.equals(minecraft.player.getUUID()))directory.put(id,Json.str(entry,"name"));
                }
                rosterCursor=Json.opt(page,"nextCursor","");
                if(tab.equals("cast") && editingViewer==null)rebuildWidgets();
            }
            return true;
        }
        if(catalogReply(packet))return true;
        if(pending.isEmpty() || !pending.equals(Json.opt(packet,"request","")))return false;
        if(operation.equals("prepare") && packet.has("waiting") && !packet.has("error")){
            deadline=ClientStudio.now()+StudioTextures.timeout();
            var names=Json.GSON.fromJson(packet.get("waiting"),String[].class);
            int total=packet.get("total").getAsInt();
            progress=tr("readyCount")+" "+(total-names.length)+" / "+total+(names.length==0?"":" · "+String.join(", ",names));
            if(packet.has("materials"))progress+=" · "+tr("camMedia")+" "+packet.get("materials").getAsInt()+"/"+total;
            preflightReady=!packet.get("progress").getAsBoolean();
            if(preflightReady){if(!ServerMenuClient.supports("studio-models"))pending="";status="";}
            if(tab.equals("cast"))rebuildWidgets();
            return true;
        }
        pending="";status="";
        if(packet.has("error")){
            if(operation.equals("prepare") || operation.equals("play")){
                warming=preflightReady=false;progress=Json.opt(packet,"participant","");
                if(tab.equals("cast"))rebuildWidgets();
            }
            status=packet.has("conflict") && packet.get("conflict").getAsBoolean()?"conflict":Json.opt(packet,"reason",operation.equals("apply")?"applyFailed":"error");
            sampling=false;sampleTicket="";uploading=null;dropLane=-1;preload=null;saved=null;if(operation.equals("save"))saveFailed();return true;
        }
        try{
            switch(operation){
                case "uploadMedia" -> {
                    if(uploading==null)return true;
                    if(packet.has("resume") && !uploadOpened && uploading.hash()!=null){
                        sent=packet.get("resume").getAsLong();uploadOpened=true;
                        if(sent<0 || sent>=uploading.size()){uploading=null;status="uploadFailed";return true;}
                        sendPart();return true;
                    }
                    if(packet.has("next")){
                        if(packet.get("next").getAsLong()!=sent || sent>=uploading.size()){uploading=null;status="uploadFailed";return true;}
                        sendPart();return true;
                    }
                    String file=uploading.name();uploading=null;
                    hidden=false;filter="";browser.query=file.endsWith(".rivetpack")?"":file;browser.top=0;
                    if(file.endsWith(".rivetpack")){
                        browser.expand("serverFiles");browser.expand("videoBin");browser.expand("particlesBin");
                    }
                    tab("");refreshFiles();status="uploaded";return true;
                }
                case "installMaterial" -> {
                    filter="";
                    hidden=false;browser.query="";browser.top=0;browser.expand("serverFiles");tab("");refreshFiles();return true;
                }
                case "open" -> {
                    if(dirty){status="unsaved";return true;}
                    load(StudioSequence.decode(packet.getAsJsonObject("project")));
                    var id=doc.id();
                    if(!audiences.containsKey(id))writes=writes.handleAsync((unused,previous)->{
                        try{
                            var members=drafts.audience(id);
                            minecraft.execute(()->{
                                if(doc.id().equals(id) && tab.isEmpty() && specific && picked.isEmpty()){
                                    picked.addAll(members);picked.retainAll(online().keySet());
                                }
                            });
                        }catch(Exception ex){minecraft.execute(()->{if(doc.id().equals(id))status="audienceError";});}
                        return null;
                    },Client.NETWORK);
                }
                case "archive","restore","delete" -> {
                    if(doc.id().equals(managing.id()) && !dirty)load(fresh());
                    projects=Arrays.stream(projects).filter(entry->!entry.id().equals(managing.id()))
                        .toArray(StudioStore.Entry[]::new);
                    managing=null;
                    scroll=0;tab="list";
                }
                case "save" -> {
                    var stored=StudioSequence.decode(packet.getAsJsonObject("project"));
                    dirty=!doc.equals(saving);doc=doc.version(stored.revision());
                    status=dirty?"unsaved":"saved";
                    if(!dirty){
                        if(restored!=null)draftIO(null,restored,false);
                        restored=null;localCopy=null;draftIO(null,stored.id(),false);
                    }
                    var next=saved;saved=null;
                    if(next!=null)flush(next);
                    return true;
                }
                case "list" -> {
                    projects=Json.GSON.fromJson(packet.get("list"),StudioStore.Entry[].class);
                    hasArchive=archived || !packet.has("hasArchive") || packet.get("hasArchive").getAsBoolean();
                }
                case "material" -> insert(Json.GSON.fromJson(packet.get("material"),StudioMaterial.class));
                case "image" -> {
                    var asset=Json.GSON.fromJson(packet.get("image"),StudioAsset.class);
                    var ticket=Json.str(packet,"request");
                    boolean inserting=preload==null;
                    preload=null;pending=ticket;
                    java.util.function.Consumer<Boolean> loaded=ok->{
                        if(!pending.equals(ticket))return;
                        pending="";
                        if(!ok){sampling=false;sampleTicket="";dropLane=-1;status="mediaInvalid";return;}
                        if(!inserting){rebuildWidgets();return;}
                        if(asset.program() || asset.model() || asset.video()){
                            guard(()->addFx(new StudioEffect(StudioEffect.Type.PACKAGE,70,null,null,null,null,new StudioBinding(asset))));
                            return;
                        }
                        try{
                            var cue=new Cue(UUID.randomUUID(),asset.audio()?Kind.SOUND:Kind.IMAGE,0,
                                asset.audio()?(int)((asset.size()-44)*500L/asset.rate()):4000,"",null,null,null,null,null,asset);
                            if(StudioAsset.CHIME.equals(asset.name()))cue=StudioStarters.chime(asset);
                            insert(new StudioMaterial(asset.name().substring(0,Math.min(48,asset.name().length())),List.of(cue)));
                        }catch(RuntimeException invalid){bad();}
                    };
                    if(packet.has("describe"))StudioTextures.restore(asset,hit->{
                        if(!pending.equals(ticket))return;
                        if(hit){loaded.accept(true);return;}
                        pending="";retryHash=asset.hash();
                        try{request("image",asset.name());if(sampling)sampleTicket=pending;}
                        finally{retryHash=null;}
                    });
                    else StudioTextures.expect(ticket,List.of(asset),false,loaded);
                }
                case "play","apply" -> {
                    tab="";drawer=false;scroll=0;
                    if(operation.equals("play") && minecraft.screen==this && ClientStudio.active()!=null && ClientStudio.director)
                        {
                            if(walkingPreview)StudioWorldEdit.arm(this,ClientStudio.active());
                            minecraft.setScreen(walkingPreview?null:new HudInteractionScreen(false,null));
                        }
                }
            }
        }catch(RuntimeException invalid){bad();if(operation.equals("save"))saveFailed();}
        if(minecraft.screen==this)rebuildWidgets();
        return true;
    }
    @Override public void tick(){
        long now=ClientStudio.now();
        scrollBrowser(now);
        if(!catalogs.isEmpty() && now>catalogDue){catalogs.clear();catalogFailed=true;}
        if(!pending.isEmpty() && ("image".equals(operation) || "prepare".equals(operation) || "play".equals(operation)))
            deadline=Math.max(deadline,StudioTextures.activity+StudioTextures.timeout());
        if(!pending.isEmpty() && now>deadline){
            dropLane=-1;
            sampling=false;sampleTicket="";uploading=null;status="timeout";saved=null;preload=null;pending="";warming=preflightReady=false;progress="";rebuildWidgets();
            if(operation.equals("save"))saveFailed();
        }
        if((sample!=null || !dirty) && pending.isEmpty() && !live && ServerMenuClient.may("rivet.studio.assets")){
            for(var cue:(sample==null?output:sample).cues()){
                var asset=cue.resource();
                if(asset!=null && !StudioTextures.ready(asset) && requested.add(asset)){
                    String ticket=UUID.randomUUID().toString();
                    pending=ticket;operation="restoreAsset";deadline=now+(asset.video()?300000:15000);
                    var connection=minecraft.getConnection();
                    StudioTextures.restore(asset,ok->{
                        if(!pending.equals(ticket) || minecraft.getConnection()!=connection)return;
                        pending="";
                        if(ok){if(minecraft.screen==this)rebuildWidgets();}
                        else{preload=asset;request("image",asset.name());}
                    });
                    break;
                }
            }
        }
        if(warming && !dirty && tab.equals("cast") && !live){
            var current=audienceNow();
            if(!current.equals(warmed)){cancelWarm(false);status="castChanged";rebuildWidgets();}
        }
        if(dirty && now>=due && pending.isEmpty())request("save",null);
        var run=ClientStudio.active();
        boolean playing=run!=null && ClientStudio.director && !StudioWorldEdit.owns(this);
        boolean stopped=playing && run.phase()==StudioRun.Phase.PAUSED;
        if(playing && drag==0 && (!stopped || !paused || frozenPosition!=run.position())){
            frozenPosition=run.position();
            head=(int)ClientStudio.position(run);
            reveal();
        }
        if(live!=playing || paused!=stopped || playing && shownRevision!=run.revision()){
            shownRevision=playing?run.revision():-1;
            if(playing)audienceScreen=false;
            live=playing;paused=stopped;clock=-1;pausedAt=-1;rebuildWidgets();
        }
        if(clock>=0){
            int stop=doc.next(head,true);
            head=(int)Math.min(now-clock,stop);
            if(head==stop){
                if(repeat && stop==doc.length()){head=0;clock=now;}else {clock=-1;pausedAt=stop<doc.length()?now:-1;}
                rebuildWidgets();
            }
            reveal();
        }
    }
    // Minecraft removes this screen before installing even a modal child. Decide ownership
    // on the next client tick, before a separate flight can acquire the terrain stream.
    void updateMonitor(boolean visible){
        if(visible)monitor.tick(warming || tab.equals("cast")?null:monitorPose(),ClientStudio.now());
        else monitor.close();
    }
    private UUID previewViewer;
    private boolean audienceScreen;
    private void endRehearsal(){
        audienceScreen=false;clock=-1;pausedAt=-1;rebuildWidgets();
    }
    private int solo=-1;
    private boolean thirds;
    private Set<UUID> soloIds=Set.of();
    private void viewerMenu(int x,int y){
        var ids=online();
        ids.put(minecraft.player.getUUID(),tr("myself"));
        var labels=new ArrayList<String>();labels.add(tr("allLayers"));labels.addAll(ids.values());
        var values=new ArrayList<>(ids.keySet());
        labels.add(tr("playerRehearsal"));
        choices(x,y,labels,i->{
            if(i==labels.size()-1){
                if(previewViewer==null)previewViewer=minecraft.player.getUUID();
                solo=-1;audienceScreen=true;transport("resume");
            }else{
                previewViewer=i==0?null:values.get(i-1);rebuildWidgets();
            }
        });
    }
    private void listen(int index){
        solo=index==solo?-1:index;
        rebuildWidgets();
    }
    Scene preview(){
        if(motionDraft==null && (placement==null || draftEffect==null) && previewViewer==null && solo<0)return output;
        var cues=new ArrayList<>(output.cues());
        for(int i=0;i<cues.size();i++){
            var q=cues.get(i);
            if(motionDraft!=null && q.id().equals(selected))cues.set(i,q.animate(motionDraft));
            else if(placement!=null && draftEffect!=null && q.id().equals(selected))cues.set(i,new Cue(q.id(),q.kind(),q.start(),q.duration(),q.text(),q.group(),q.locked(),
                q.disabled(),q.keys(),q.pad(),q.image(),q.sound(),q.mix(),draftEffect,null,q.source(),q.motion()));
        }
        if(solo>=0)cues.removeIf(q->!soloIds.contains(q.id()));
        if(previewViewer!=null){
            var cast=new StudioCast(previewViewer,Map.of(),Map.of(previewViewer,views.getOrDefault(previewViewer,Set.of())));
            var roles=Set.of(StudioCast.Role.PARTICIPANT);
            var restricted=doc.restrictedClips();
            cues.removeIf(q->q.command()!=null || restricted.containsKey(q.id()) && !restricted.get(q.id()).contains(previewViewer) || !cast.includes(previewViewer,q)
                || q.effect()!=null && !q.effect().visibleTo(roles));
        }
        return new Scene(output.id(),output.name(),output.length(),false,cues,output.markers(),output.camera());
    }
    boolean muteMovies(){return previewViewer!=null && views.getOrDefault(previewViewer,Set.of()).contains(StudioCast.Option.SILENT);}
    boolean localPause(){return clock<0 && pausedAt>=0 && !live;}
    long pausedTime(){return localPause()?Math.max(0,ClientStudio.now()-pausedAt):0;}
    boolean running(){return clock>=0;}
    int position(){return head;}
    private void reveal(){if(head<offset || head>offset+span())offset=Math.clamp(head-span()/3,0,doc.length()-span());}
    private void transport(String action){
        if(!live && action.equals("resume"))setFocused(null);
        if(live){StudioConsole.control(action);return;}
        clock=-1;pausedAt=-1;
        switch(action){
            case "pause" -> pausedAt=ClientStudio.now();
            case "resume" -> {if(head==doc.length())head=0;clock=ClientStudio.now()-head;}
            case "previous" -> head=doc.previous(head);
            case "next" -> head=doc.next(head,false);
        }
        reveal();rebuildWidgets();
    }
    private final Map<String,String> materialLabels=new HashMap<>();
    private final LinkedHashSet<String> favorites=new LinkedHashSet<>();
    private final Deque<String> recent=new ArrayDeque<>();
    private final Map<StudioEffect.Type,Cue> cinemaPreviews=new EnumMap<>(StudioEffect.Type.class);
    private final Map<String,Integer> lengths=new HashMap<>();
    private String tagId="",tagText="";
    private boolean prefsChanged;
    private void preferences(boolean read){
        if(!read)prefsChanged=true;
        var snapshot=new StudioDrafts.Bookmarks(List.copyOf(favorites),List.copyOf(recent),browser.tags,tiles);
        var store=drafts;var client=minecraft;
        writes=writes.handleAsync((unused,prior)->{
            try{
                if(read){
                    var saved=store.bookmarks();
                    client.execute(()->{
                        if(prefsChanged)return;
                        browser.tags.putAll(saved.tags());recent.addAll(saved.recent());
                        favorites.addAll(saved.favorites());tiles=saved.tiles();
                        if(client.screen==this && search!=null && held==null)populate();
                    });
                }else store.bookmarks(snapshot);
            }catch(Exception e){client.execute(()->status="prefError");}
            return null;
        },Client.NETWORK);
    }
    private String filter="",pickedItem="",sampleTicket="";
    private boolean sampling,tiles;
    private long lastPick,sampleStart;
    private int samplePause=-1;
    private final Map<String,Scene> thumbnails=new LinkedHashMap<>();
    private Scene sample;
    private String sampleLabel="";
    private boolean catalogFailed;

    Scene sampleScene(){return sample;}
    int samplePosition(){
        return samplePause>=0?samplePause:sample==null?0:(int)((ClientStudio.now()-sampleStart)%sample.length());
    }
    boolean samplePlaying(){return sample!=null && samplePause<0;}
    private void stopSample(){
        sample=null;samplePause=-1;lastPick=0;pickedItem="";
        if(!sampleTicket.isEmpty() && sampleTicket.equals(pending)){
            pending="";status="";dropLane=-1;
        }
        sampleTicket="";sampling=false;
    }
    boolean isMaterial(Button button){
        var row=entries.get(button);
        return row!=null && !row.folder();
    }
    private void rememberItem(StudioBrowser.Item item){
        recent.remove(item.id());recent.addFirst(item.id());if(recent.size()>20)recent.removeLast();preferences(false);
    }
    private void chooseItem(StudioBrowser.Item item,boolean force){
        long now=ClientStudio.now();
        if(item.add()==null){dropLane=-1;status="mediaMissing";return;}
        boolean add=force || item.id().equals(pickedItem) && now-lastPick<=400;
        // A second click promotes the pending preview to an insertion without requesting the file twice.
        if(add && item.id().equals(pickedItem) && !sampleTicket.isEmpty() && sampleTicket.equals(pending)){
            sampleTicket="";sampling=false;stopSample();rememberItem(item);return;
        }
        stopSample();
        if(!pending.isEmpty()){status="preparing";dropLane=-1;return;}
        status="";
        if(!add){
            pickedItem=item.id();lastPick=now;sampleLabel=item.name();
            clock=-1;pausedAt=-1;setFocused(null);
            if(item.id().equals("command")){status="actionHint";return;}
            sampling=true;
        }else{
            rememberItem(item);
        }
        try{
            item.add().run();
            if(sampling)sampleTicket=pending;
        }finally{
            if(pending.isEmpty())sampling=false;
        }
    }
    private void showSample(StudioMaterial material){
        sampling=false;sampleTicket="";
        int length=material.layers().stream().mapToInt(c->c.start()+c.duration()).max().orElseThrow();
        lengths.put(pickedItem,length);
        var cues=new ArrayList<Cue>();
        for(var c:material.layers()){
            if(c.command()!=null)continue;
            if(c.effect()!=null && c.effect().anchor()!=null){
                var data=Json.GSON.toJsonTree(c).getAsJsonObject();
                var fx=data.getAsJsonObject("effect");fx.remove("anchor");fx.remove("transform");
                c=Json.GSON.fromJson(data,Cue.class);
            }
            cues.add(c);
        }
        sample=new Scene(UUID.randomUUID(),material.name(),length,false,cues);
        if(thumbnails.size()>=24)thumbnails.remove(thumbnails.keySet().iterator().next());
        thumbnails.put(pickedItem,sample);
        sampleStart=ClientStudio.now();samplePause=-1;status="";
        sampleLabel+=" · "+StudioDesk.time(length);
        if(material.layers().size()>1)sampleLabel+=" · "+material.layers().size()+" "+tr("layersUnit");
        if(cues.size()!=material.layers().size())sampleLabel+=" · "+tr("actionHint");
        if(tiles && search!=null && held==null)populate();
    }
    private void drawSample(GuiGraphics g,StudioMonitor.Area a,boolean onWorld){
        int w=a.w(),h=a.h(),x=a.x(),y=a.y();
        if(w<24 || h<24)return;
        int t=samplePosition();
        if(!onWorld){
            line(g,x,y,w,h,UiKit.surface(UiKit.Surface.INPUT));
            StudioFrame.compose(g,sample,t,0,0,0,x,y,w,h);
        }
        if(sample.cues().size()==1 && sample.cues().getFirst().sound()!=null){
            var pcm=StudioTextures.samples(sample.cues().getFirst().sound());
            if(pcm!=null)for(int i=0;i<w;i+=3){
                int ms=i*sample.length()/w;
                int bar=1+pcm.normalizedPeak(ms)*h/32;
                line(g,x+i,y+h/2-bar,2,bar*2,ms<=t?UiKit.accent():UiKit.muted());
            }
        }
        line(g,x,y,w,16,UiKit.surface(UiKit.Surface.INPUT));
        text(g,sampleLabel,x+4,y+4,w-8,UiKit.text());
        line(g,x,y+h-17,w,17,UiKit.surface(UiKit.Surface.INPUT));
        text(g,tr(samplePlaying()?"sampleKeys":"samplePaused"),x+4,y+h-12,w-8,UiKit.muted());
        line(g,x,y+h-2,(int)((long)w*t/sample.length()),2,UiKit.accent());
    }
    private void libraryMenu(){
        var items=new ArrayList<UiContextPopup.Item>();
        if(ServerMenuClient.may("rivet.studio.create")){
            items.add(option("pickMedia",this::pickFile));
            if(ServerMenuClient.may("rivet.studio.assets"))
                items.add(option("makeShape",()->minecraft.setScreen(new StudioDrawing(this,(name,data)->request("installMaterial",name+".json",data)))));
        }
        items.add(option("addFolder",()->tab("folder")));
        items.add(option(tiles?"asList":"asTiles",()->{tiles=!tiles;preferences(false);populate();}));
        for(String mode:List.of("allAssets","favorites","recent"))
            items.add(option(mode,()->{filter=mode.equals("allAssets")?"":mode;browser.top=0;populate();}));
        minecraft.setScreen(new UiContextPopup(this,5,50,items));
    }
    private UiContextPopup.Item option(String key,Runnable action){
        return new UiContextPopup.Item(Client.tr("studio."+key),()->guard(action),false);
    }
    private void itemMenu(StudioBrowser.Row row,int x,int y){
        var item=row.item();var options=new ArrayList<UiContextPopup.Item>();
        options.add(option("sampleAsset",()->{stopSample();chooseItem(item,false);}));
        options.add(option("insertAsset",()->chooseItem(item,true)));
        options.add(option(favorites.contains(item.id())?"unfavorite":"favorite",()->{
            if(!favorites.remove(item.id()) && favorites.size()<400)favorites.add(item.id());preferences(false);populate();
        }));
        options.add(option("tags",()->{tagId=item.id();tagText=browser.tags.getOrDefault(tagId,"");tab("tags");}));
        if(row.custom())options.add(option("unlink",()->{
            var org=doc.library();var folders=new TreeMap<>(org.folders());
            String path=row.path().substring(1);
            var refs=new ArrayList<>(folders.get(path));
            refs.remove(item.id());folders.put(path,refs);
            change(doc.organize(new Organization(org.groups(),folders)));
        }));
        minecraft.setScreen(new UiContextPopup(this,x,y,options));
    }
    private void insert(StudioMaterial material){
        if(sampling){showSample(material);return;}
        if(StudioWorldEdit.owns(this) && material.layers().stream().anyMatch(c->c.pad()!=null ||
            (c.sound()==null && (c.effect()==null || c.effect().type().screenOnly())))){
            dropLane=-1;status="spaceFullEditor";return;
        }
        stopSample();
        var tracks=new ArrayList<>(doc.tracks());
        int at=dropLane>=0?dropTime:head;
        int dest=dropLane>=0?dropLane:lane,end=doc.length(),chosen=-1;
        dropLane=-1;
        while(tracks.size()<dest)tracks.add(track(tracks.size()+1));
        UUID id=null;
        for(var item:material.layers()){
            if(item.command()!=null && !ServerMenuClient.may("rivet.studio.execute"))throw new IllegalArgumentException();
            var c=new Clip(item,null).at(at+item.start(),item.duration(),true);
            if(StudioWorldEdit.owns(this))c=new Clip(StudioWorldEdit.placeNew(c.cue()),c.audience());
            int start=c.cue().start(),finish=start+c.cue().duration();
            end=Math.max(end,finish);
            while(dest<tracks.size() && (!tracks.get(dest).fits(start,finish) || StudioWorldEdit.owns(this) && tracks.get(dest).muted()))dest++;
            if(dest==tracks.size())tracks.add(track(dest+1));
            var t=tracks.get(dest);var items=new ArrayList<>(t.clips());items.add(c);
            tracks.set(dest,new Track(t.name(),false,t.muted(),items));
            if(id==null){id=c.cue().id();chosen=dest;}
        }
        var result=new StudioSequence(2,doc.id(),doc.owner(),doc.revision(),doc.name(),end,doc.anchored(),doc.anchors(),tracks,doc.camera(),doc.organization());
        StudioSequence.decode(result.json());
        String issue=mediaUsage(result.playback().scenes().getFirst(),false);
        if(!issue.isEmpty()){status=issue;return;}
        head=at;selected=id;lane=chosen;mark=-1;tab="";scroll=0;first=Math.max(0,lane-rows+1);
        if(material.layers().size()==1 && overlay(material.layers().getFirst()))
            head+=material.layers().getFirst().duration()/2;
        change(result);
    }
    private void addFx(StudioEffect fx){
        var def=StudioSkyShader.definition(fx);
        var cue=new Cue(UUID.randomUUID(),Kind.EFFECT,0,def==null?8000:def.duration(),"",null,null,null,null,null,null,null,null,placed(fx));
        insert(new StudioMaterial(tr("materials"),List.of(cue)));
    }
    private void add(Kind kind,StudioEffect.Type type){
        if(type!=null){addFx(new StudioEffect(type,70,null));return;}
        var data=new JsonObject();data.addProperty("kind",kind.name());data.addProperty("id",UUID.randomUUID().toString());
        data.addProperty("duration",kind==Kind.EFFECT?8000:4000);data.addProperty("text",kind==Kind.TITLE?tr("title"):"");
        insert(new StudioMaterial(tr("materials"),List.of(Json.GSON.fromJson(data,Cue.class))));
    }
    private void anchor(){
        if(head<=0 || head>=doc.length()){status="anchorInside";return;}
        var marks=new ArrayList<>(doc.anchors());
        if(marks.stream().noneMatch(a->a.ms()==head))marks.add(new Anchor(head,tr("anchor")+" "+(marks.size()+1),Stop.DEFAULT));
        marks.sort(Comparator.comparingInt(Anchor::ms));
        var next=StudioSequence.decode(doc.edit(doc.tracks(),marks).json());
        selected=null;mark=0;while(marks.get(mark).ms()!=head)mark++;
        drawer=properties==0;change(next);rebuildWidgets();
    }
    private void replace(Clip value){
        var tracks=new ArrayList<>(doc.tracks());var t=tracks.get(lane);
        if(t.locked())return;
        var list=new ArrayList<>(t.clips());list.remove(clip());if(value!=null)list.add(value);
        tracks.set(lane,new Track(t.name(),false,t.muted(),list));change(doc.edit(tracks,doc.anchors()));
    }
    private void guard(Runnable run){try{run.run();}catch(RuntimeException invalid){bad();}}
    private Button button(int x,int y,int w,String text,Runnable run){
        var b=UiActions.button(Component.literal(text),UiActions.Tone.NORMAL,"",unused->guard(run)).bounds(x,y,w,20).build();
        if(font.width(text)>w-10)b.setTooltip(Tooltip.create(Component.literal(text)));
        return addRenderableWidget(b);
    }
    private void primary(Button b){UiActions.style(b,UiActions.Tone.PRIMARY,"");}
    private void label(String s,int x,int y,int w){
        labels.add(g->Ui.text(g,font,UiKit.fit(font,s,w),x,y,UiKit.muted(),false));
    }
    private EditBox field(int x,int y,int w,String key,String value,int max){
        label(tr(key),x,y-11,w);
        return addRenderableWidget(UiFields.text(font,x,y,w,20,tr(key),"",max,value,s->{}));
    }
    private void tab(String id){
        tab=id;scroll=0;drawer=false;clock=-1;pausedAt=-1;
        if(id.equals("folder")){folderDraft="";childFolder=!browser.selected.isEmpty();}
        if(id.equals("cast") && warming)cancelWarm(false);
        if(id.equals("cast")){editingViewer=null;expanded=specific;rosterQuery="";if(specific)roster(false);}
        if(id.equals("list"))request(id,null);
        rebuildWidgets();
    }
    private int timelineWidth(){return Math.max(1,width-rail-14);}
    static int cameraKeyPixel(int px,int left,int right){
        // The visible part of a clipped interval can be a single pixel.
        if(px<left || px>right || right-left<5)return -1;
        return Math.clamp(px,left+2,right-3);
    }
    private int maxZoom(){return Math.max(64,Integer.highestOneBit(Math.max(1,doc.length()/128)));}
    private int span(){return Math.max(1,doc.length()/zoom);}
    int pixel(long ms){return rail+6+Math.clamp((ms-offset)*timelineWidth()/span(),-100000000,100000000);}
    private int time(double x){return Math.clamp(offset+Math.round((x-rail-6)*span()/timelineWidth()),0,doc.length());}
    private void clipSurface(GuiGraphics g,int left,int top,int right,int color,boolean active){
        if(right-left<5){line(g,left,top,right-left,20,color);return;}
        UiKit.control(g,left,top,right-left,20,UiTheme.mix(UiKit.surface(),color,active?.46f:.24f));
        line(g,left,top+2,2,16,color);
    }
    private void clipOutline(GuiGraphics g,int left,int top,int right){
        if(right-left>=5)UiKit.ring(g,left,top,right-left,20,4,UiKit.text());
    }
    private int clipColor(Cue q){
        return switch(q.kind()){
            case EFFECT -> UiPalette.color(0xFFB88AEC);
            case TITLE -> UiPalette.color(0xFFE59968);
            case COMMAND -> UiKit.accent();
            case SOUND -> UiPalette.color(0xFF53CDAE);
            case IMAGE -> UiPalette.color(0xFF74AFF4);
            case FADE -> UiKit.muted();
        };
    }
    private String title(Cue c){
        if(c.effect()!=null && c.effect().type()==StudioEffect.Type.PACKAGE){
            var def=StudioSkyShader.definition(c.effect());
            return def==null?c.effect().binding().file().name():def.name();
        }
        if(c.effect()!=null)return tr(c.effect().shape()!=null?"custom":"fx."+c.effect().type());
        if(c.asset()!=null)return StudioAsset.CHIME.equals(c.asset().name())?tr("chime"):c.asset().name();
        if(c.command()!=null)return "/"+c.command().line();
        if(c.kind()==Kind.TITLE)return c.text().replace('\n',' ');
        var fade=StudioFade.read(c);
        return tr(fade!=null && fade.color()==0xffffff?"flash":"fade");
    }
    private void listItem(int index,String name,String icon,Runnable action){
        int y=60+(index-scroll)*23;
        if(y<60 || y+20>deck-6)return;
        var b=button(6,y,rail-12,name,action);
        UiActions.style(b,UiActions.Tone.NORMAL,icon);
        UiActions.leading(UiActions.quiet(b,false));
    }
    private int count;
    private final StudioBrowser browser=new StudioBrowser();
    private final Map<Button,StudioBrowser.Row> entries=new LinkedHashMap<>();
    private List<StudioBrowser.Row> visibleRows=List.of();
    private EditBox search;
    private String[] mediaNames={},materialNames={};
    private final Map<String,String> catalogs=new HashMap<>();
    private long catalogDue;
    private int capacity,edgeScroll;
    private long scrollAt;
    private void scrollBrowser(long now){
        if(!carrying || edgeScroll==0 || now<scrollAt || search==null)return;
        scrollAt=now+120;
        browser.top+=edgeScroll;
        populate();
    }
    private StudioBrowser.Row held;
    private double grabX,grabY;
    private boolean carrying;
    private int dropLane=-1,dropTime;
    private void refreshFiles(){
        requested.clear();
        if(!ServerMenuClient.may("rivet.studio.assets"))return;
        catalogs.clear();catalogFailed=false;thumbnails.clear();lengths.clear();
        for(String op:List.of("materials","catalog")){
            String id=UUID.randomUUID().toString();
            catalogs.put(id,op);
            var q=new JsonObject();q.addProperty("action","studio");q.addProperty("op",op);
            q.addProperty("sequence",true);q.addProperty("request",id);
            ServerMenuClient.request(q);
        }
        catalogDue=ClientStudio.now()+15000;
    }
    private boolean catalogReply(JsonObject packet){
        String op=catalogs.remove(Json.opt(packet,"request",""));
        if(op==null)return false;
        if(packet.has("mediaKiB")){
            imagePixels=packet.has("maxImagePixels")?packet.get("maxImagePixels").getAsInt():2097152;
            mediaKiB=packet.get("mediaKiB").getAsInt();
            packKiB=packet.has("uploadBufferMiB")?Math.min(64,packet.get("uploadBufferMiB").getAsInt())*1024:mediaKiB;
            videoKiB=packet.has("videoFileMiB")?Math.clamp(packet.get("videoFileMiB").getAsInt(),1,16384)*1024:0;
            packKiB=videoKiB+65536;
            modelKiB=packet.has("modelFileMiB")?packet.get("modelFileMiB").getAsInt()*1024:0;
            StudioTextures.policy(packet);
            if(packet.has("maxProjectMediaMiB")){
                projectMiB=packet.get("maxProjectMediaMiB").getAsInt();
                projectFiles=packet.get("maxProjectFiles").getAsInt();
                projectPixels=packet.get("maxProjectPixels").getAsInt();
                usageScene=null;
            }
        }
        if(packet.has("error")){catalogFailed=true;return true;}
        if(op.equals("materials")){
            materialLabels.clear();
            if(packet.has("labels"))packet.getAsJsonObject("labels").entrySet().forEach(e->materialLabels.put(e.getKey(),e.getValue().getAsString()));
        }
        var data=packet.get(op.equals("materials")?"files":"catalog");
        var names=data==null?new String[0]:Json.GSON.fromJson(data,String[].class);
        if(op.equals("catalog")){
            if(!packet.has("offset"))mediaNames=names;
            else if(packet.get("offset").getAsInt()==mediaNames.length)
                mediaNames=java.util.stream.Stream.concat(java.util.Arrays.stream(mediaNames),java.util.Arrays.stream(names)).toArray(String[]::new);
            else{catalogFailed=true;return true;}
            if(packet.has("next") && mediaNames.length>0 && mediaNames.length<4096 && packet.get("next").getAsInt()==mediaNames.length){
                String id=UUID.randomUUID().toString();
                catalogs.put(id,op);catalogDue=ClientStudio.now()+15000;
                var q=new JsonObject();q.addProperty("action","studio");q.addProperty("op",op);
                q.addProperty("sequence",true);q.addProperty("request",id);q.addProperty("offset",mediaNames.length);
                ServerMenuClient.request(q);
            }
        }
        else{
            materialNames=names;
            packages=packet.has("packages")?List.of(Json.GSON.fromJson(packet.get("packages"),StudioPackage.Entry[].class)):List.of();
        }
        if(minecraft.screen==this && search!=null && held==null)populate();
        return true;
    }
    private void populate(){
        entries.keySet().forEach(this::removeWidget);entries.clear();
        browser.clear();
        browser.add("effects",new StudioBrowser.Item("fx.RIFT",tr("fx.RIFT"),UiIcons.DIMENSION,()->add(Kind.EFFECT,StudioEffect.Type.RIFT)));
        browser.add("effects",new StudioBrowser.Item("fx.PULSE",tr("fx.PULSE"),UiIcons.TARGET,()->add(Kind.EFFECT,StudioEffect.Type.PULSE)));
        if(ServerMenuClient.supports("studio-sky"))
            browser.add("effects",new StudioBrowser.Item("fx.AURORA",tr("fx.AURORA"),UiIcons.CURVE,()->add(Kind.EFFECT,StudioEffect.Type.AURORA)));
        for(var pack:packages)browser.add(pack.id().startsWith("clip_")?"videoBin":pack.id().startsWith("emitter_")?"particlesBin":"effects",new StudioBrowser.Item("package/"+pack.id(),pack.name(),UiIcons.STAR,()->request("image",pack.file())));
        if(ServerMenuClient.supports("studio-live-v2"))for(var type:StudioEffect.Type.values())if(type.screenOnly()){
            String id="fx."+type;
            lengths.put(id,type.duration);
            browser.add(StudioOptics.spec(type).folder(),new StudioBrowser.Item(id,tr(id),UiIcons.STAR,
                ()->insert(new StudioMaterial(tr(id),List.of(StudioStarters.cinema(type))))));
        }
        if(ServerMenuClient.supports("studio-live-v2"))for(String preset:StudioStarters.PRESETS){
            String id="preset."+preset;
            var layers=StudioStarters.preset(preset);
            lengths.put(id,layers.stream().mapToInt(q->q.start()+q.duration()).max().orElseThrow());
            browser.add(Set.of("dawn","frost","cinders").contains(preset)?"environmentBin":"presetBin",new StudioBrowser.Item(id,tr(id),UiIcons.STAR,()->insert(new StudioMaterial(tr(id),layers))));
        }
        if(ServerMenuClient.may("rivet.studio.cameras"))for(String move:List.of("orbit","push","shake")){
            String id="move."+move;
            lengths.put(id,move.equals("shake")?1800:move.equals("push")?4000:10000);
            browser.add("camera",new StudioBrowser.Item(id,tr(id),UiIcons.CURVE,()->openCamera(move,lengths.get(id))));
        }
        browser.add("titles",new StudioBrowser.Item("title",tr("textClip"),UiIcons.BRUSH,()->add(Kind.TITLE,null)));
        browser.add("titles",new StudioBrowser.Item("introTitle",tr("introTitle"),UiIcons.CURVE,
            ()->insert(new StudioMaterial(tr("introTitle"),List.of(StudioStarters.intro(tr("introText")))))));
        browser.add("transitions",new StudioBrowser.Item("fade",tr("fade"),UiIcons.EYE_OFF,()->add(Kind.FADE,null)));
        browser.add("transitions",new StudioBrowser.Item("flash",tr("flash"),UiIcons.STAR,
            ()->insert(new StudioMaterial(tr("flash"),List.of(StudioStarters.flash())))));
        if(ServerMenuClient.may("rivet.studio.assets"))
            browser.add("audioBin",new StudioBrowser.Item("chime",tr("chime"),UiIcons.PLAY,()->request("image",StudioAsset.CHIME)));
        for(String file:mediaNames){
            boolean audio=file.endsWith(".wav");
            browser.add(StudioAsset.video(file)?"videoBin":file.endsWith(".glb")?"modelsBin":audio?"audioBin":"imagesBin",new StudioBrowser.Item("media/"+file,file,UiIcons.CHEST,()->request("image",file)));
        }
        var counts=new HashMap<String,Integer>();
        for(String f:materialNames)counts.merge(materialLabels.getOrDefault(f,f),1,Integer::sum);
        for(String f:materialNames){
            String name=materialLabels.getOrDefault(f,f);
            if(counts.get(name)>1)name+=" · "+f;
            browser.add("serverFiles",new StudioBrowser.Item("json/"+f,name,UiIcons.STAR,()->request("material",f)));
        }
        if(ServerMenuClient.may("rivet.studio.execute"))
            browser.add("actionsBin",new StudioBrowser.Item("command",tr("command"),UiIcons.RIGHT,()->{command=true;drawer=true;rebuildWidgets();}));
        visibleRows=filter.isEmpty()?browser.rows(doc.library()):browser.subset(filter.equals("recent")?recent:favorites);
        lengths.put("introTitle",5000);lengths.put("flash",900);lengths.put("chime",2000);
        int rowHeight=tiles?44:22;
        capacity=Math.max(1,(deck-99)/rowHeight);
        browser.top=Math.clamp(browser.top,0,Math.max(0,visibleRows.size()-capacity));
        for(int i=browser.top;i<Math.min(visibleRows.size(),browser.top+capacity);i++){
            var row=visibleRows.get(i);
            int x=5+Math.min(rail/4,row.depth()*11);
            int y=81+(i-browser.top)*rowHeight;
            boolean thumbnail=rail>=125 && !row.folder() && (row.item().id().startsWith("fx.") ||
                tiles && thumbnails.containsKey(row.item().id()));
            if(thumbnail)x+=28;
            var b=button(x,y,rail-x-(row.folder()?23:8),row.label(),()->{
                if(row.folder()){
                    browser.toggle(row.path());
                    populate();
                }else chooseItem(row.item(),true);
            });
            if(tiles)b.setHeight(41);
            UiActions.style(b,UiActions.Tone.NORMAL,row.folder()?row.open()?UiIcons.DOWN:UiIcons.FOLDER:thumbnail?"":row.item().icon());
            UiActions.leading(UiActions.quiet(b,row.folder() && row.custom() && row.path().equals("/"+browser.selected)));
            UiActions.iconColor(b,row.folder()?UiKit.muted():row.item().id().startsWith("fx.")?UiPalette.color(0xFFB88AEC):UiKit.accent());
            String hint=row.folder()?row.label():row.label()+" "+browser.tags.getOrDefault(row.item().id(),"")+(row.item().id().startsWith("json/")?" · "+row.item().id().substring(5):"")+" · "+tr("dragMaterial");
            b.setTooltip(Tooltip.create(Component.literal(hint)));
            entries.put(b,row);
        }
    }
    private void materials(){
        if(tab.equals("list")){
            count=0;
            boolean supported=ServerMenuClient.supports("studio-archive");
            boolean canEdit=supported && (archived || ServerMenuClient.supports("studio-delete")) && ServerMenuClient.may("rivet.studio.edit");
            button(6,35,rail-12,"‹  "+tr("materials"),()->tab(""));
            if(!archived)listItem(count++,tr("new"),UiIcons.PLUS,()->{
                if(pending.isEmpty())leave(()->{load(fresh());rebuildWidgets();});
            });
            if(!recoverable.isEmpty())listItem(count++,tr("drafts"),UiIcons.SAVE,this::draftMenu);
            listItem(count++,tr("export"),UiIcons.SAVE,this::exportProject);
            if(supported && (archived || hasArchive))listItem(count++,tr(archived?"activeProjects":"archived"),UiIcons.FOLDER,()->{
                if(!pending.isEmpty())return;
                archived=!archived;projects=new StudioStore.Entry[0];tab("list");
            });
            for(var entry:projects){
                int y=60+(count++-scroll)*23;
                if(y<60 || y+20>deck-6)continue;
                var row=button(6,y,rail-(canEdit?35:12),entry.name(),()->{
                    if(!pending.isEmpty())return;
                    if(archived){manage(entry,"restore");return;}
                    leave(()->{opening=entry.id();request("open",null);});
                });
                row.active=!archived || canEdit;
                UiActions.leading(UiActions.quiet(row,false));
                if(canEdit){
                    addRenderableWidget(UiActions.tool(Client.tr("studio.delete"),
                        UiIcons.DELETE,rail-27,y,()->manage(entry,"delete")));
                }
            }
            return;
        }
        label(tr(filter.isEmpty()?rail<125?"shortBin":"materials":filter),8,41,rail-53);
        addRenderableWidget(UiActions.tool(Client.tr("studio.assetMenu"),UiIcons.PLUS,rail-47,34,this::libraryMenu));
        addRenderableWidget(UiActions.tool(Client.tr("studio.reloadFiles"),UiIcons.REFRESH,rail-24,34,this::refreshFiles));
        search=addRenderableWidget(UiFields.text(font,6,57,rail-12,20,tr("findAsset"),tr(rail<125?"shortSearch":"findAsset"),48,browser.query,value->{
            browser.query=value;browser.top=0;populate();
        }));
        populate();
        if(catalogDue==0)refreshFiles();
    }
    private void drawBrowser(GuiGraphics g,int mx,int my){
        if(search==null)return;
        if(catalogFailed || !catalogs.isEmpty())text(g,tr(catalogFailed?"retryCatalog":"catalogWait"),6,deck-10,rail-12,UiKit.muted());
        else if(mediaKiB>=0){
            if(usageScene!=output)mediaUsage(output,true);
            text(g,usage,6,deck-12,rail-12,UiKit.muted());
            if(mx<rail && my>=deck-15 && my<deck)setTooltipForNextRenderPass(Component.literal(usageHint));
        }
        if(entries.isEmpty() && catalogs.isEmpty())text(g,tr("noResults"),9,88,rail-18,UiKit.muted());
        entries.forEach((b,row)->{
            if(!row.folder()){
                var mini=thumbnails.get(row.item().id());
                if(tiles && mini!=null && b.getWidth()>42){
                    text(g,StudioDesk.time(mini.length()),b.getX()+3,b.getY()+30,b.getWidth()-6,UiKit.muted());
                    if(rail>=125 && !row.item().id().startsWith("fx.") && b.getX()>=32){
                        int ms=b.isMouseOver(mx,my)?(int)(ClientStudio.now()%mini.length()):mini.length()/2;
                        if(mini.cues().size()==1 && mini.cues().getFirst().sound()!=null){
                            var pcm=StudioTextures.samples(mini.cues().getFirst().sound());
                            if(pcm!=null)for(int j=0;j<24;j+=2){
                                int amp=pcm.normalizedPeak(j*mini.length()/24)+1;
                                line(g,b.getX()-26+j,b.getY()+20-amp,1,2*amp,UiKit.accent());
                            }
                        }else StudioFrame.compose(g,mini,ms,0,0,0,b.getX()-28,b.getY()+8,26,24);
                    }
                }
                if(favorites.contains(row.item().id()))UiIcons.draw(g,UiIcons.STAR,4,b.getY()+3,UiKit.accent());
                if(row.item().id().equals(pickedItem))UiKit.ring(g,b.getX(),b.getY(),b.getWidth(),b.getHeight(),3,UiKit.accent());
                if(rail>=125 && row.item().id().startsWith("fx.")){
                    int left=b.getX()-28,top=b.getY()+(tiles?11:1);
                    var type=StudioEffect.Type.valueOf(row.item().id().substring(3));
                    UiKit.rounded(g,left,top,27,18,3,UiKit.surface(UiKit.Surface.INPUT));
                    UiCanvas.flush(g);
                    boolean rift=type==StudioEffect.Type.RIFT;
                    int tint=type==StudioEffect.Type.PULSE?(UiPalette.light()?0x813700:0xffbc68):0xb086ff;
                    int ms=b.isMouseOver(mx,my)?(int)(ClientStudio.now()%5000):rift?1300:900;
                    if(type.screenOnly()){
                        var cue=cinemaPreviews.computeIfAbsent(type,StudioStarters::cinema);
                        int at=b.isMouseOver(mx,my)?(int)(ClientStudio.now()%type.duration):type.duration/3;
                        g.fill(left,top,left+27,top+18,0xff818998);
                        StudioEffects.draw(g,new StudioEffect.Sample(cue.effect(),at,cue.opacity(at),tint),left,top,27,18);
                    }else StudioEffects.draw(g,new StudioEffect.Sample(new StudioEffect(type,88,null),ms,1,tint),left,top,27,18);
                }
                return;
            }
            text(g,""+row.count(),rail-22,b.getY()+6,20,UiKit.muted());
            if(carrying && row.custom() && b.isMouseOver(mx,my))UiKit.ring(g,4,b.getY(),rail-10,20,3,UiKit.accent());
        });
        if(visibleRows.size()>capacity){
            int h=capacity*(tiles?44:22),n=visibleRows.size();
            line(g,rail-4,81,2,h,UiKit.border());
            line(g,rail-4,81+h*browser.top/n,2,Math.max(5,h*capacity/n),UiKit.muted());
        }
        if(carrying && held!=null){
            if(my>=lanes && my<height && mx>rail){
                int y=lanes+24*((my-lanes)/24);
                int ms=lengths.getOrDefault(held.item().id(),held.item().id().startsWith("fx.")?8000:4000);
                int start=time(mx),index=first+(y-lanes)/24;
                boolean blocked=index<doc.tracks().size() && !doc.tracks().get(index).fits(start,start+ms);
                int color=blocked?UiKit.muted():UiKit.accent();
                line(g,mx,y,Math.max(1,Math.min(width-8,pixel(start+ms))-mx),20,(color&0xffffff)|0x55000000);
                line(g,mx,y,2,20,color);
                text(g,StudioDesk.time(time(mx)),Math.min(mx+6,width-70),y+5,66,UiKit.accent());
            }else text(g,held.label(),Math.min(mx+10,width-100),my+8,92,UiKit.accent());
        }
    }
    private boolean beginItem(double x,double y){
        for(var e:entries.entrySet())if(!e.getValue().folder() && (e.getKey().isMouseOver(x,y)
                || rail>=125 && e.getValue().item().id().startsWith("fx.") && x>=e.getKey().getX()-28 && x<e.getKey().getX()
                && y>=e.getKey().getY() && y<e.getKey().getY()+e.getKey().getHeight())){
            held=e.getValue();grabX=x;grabY=y;carrying=false;setFocused(null);return true;
        }
        return false;
    }
    private void releaseItem(double x,double y){
        var row=held;held=null;edgeScroll=0;
        if(!carrying){chooseItem(row.item(),false);return;}
        carrying=false;
        if(row.item().id().startsWith("move.") && y>=deck+64 && y<height && x>=rail+5 && x<=width-8){
            dropTime=time(x);dropLane=0;chooseItem(row.item(),true);dropLane=-1;return;
        }
        if(y>=lanes && y<height && x>=rail+5 && x<=width-8){
            int index=first+(int)(y-lanes)/24;
            if(index<doc.tracks().size() && doc.tracks().get(index).locked()){status="lockedTrack";return;}
            if(!pending.isEmpty() && !pending.equals(sampleTicket)){status="preparing";return;}
            if(sampling && !row.item().id().equals(pickedItem))stopSample();
            dropLane=index;dropTime=time(x);chooseItem(row.item(),true);return;
        }
        for(var e:entries.entrySet())if(e.getValue().folder() && e.getValue().custom() && e.getKey().isMouseOver(x,y)){
            String path=e.getValue().path().substring(1);
            var org=doc.library();var folders=new TreeMap<>(org.folders());
            var refs=new ArrayList<>(folders.get(path));
            if(!refs.contains(row.item().id()))refs.add(row.item().id());
            folders.put(path,refs);browser.reveal(path);
            change(doc.organize(new Organization(org.groups(),folders)));return;
        }
    }
    private boolean specific=true,expanded,walkingPreview;
    // The directory and saved picks contain other people. The host always receives the show.
    private Set<UUID> audienceNow(){
        var ids=new HashSet<>(online().keySet());
        ids.removeIf(id->!inAudience(id));
        ids.add(minecraft.player.getUUID());
        return ids;
    }
    private int selectedCount(){return picked.size()+1;}
    private record Audience(Set<UUID> members,Map<UUID,Set<StudioCast.Option>> options){}
    private final Map<UUID,Audience> audiences=new HashMap<>();
    private void rememberAudience(){
        if(doc!=null)audiences.put(doc.id(),new Audience(Set.copyOf(picked),Map.copyOf(views)));
    }
    private String routeWarning(){
        var path=doc.camera();
        if(path==null)return "";
        if(!path.dimension().equals(dimension()))return tr("camWorld");
        for(var clip:path.intervals(doc.length())){
            StudioPath.Shot last=null;
            for(var key:path.keys(clip)){
                var pos=key.pose();
                if(!minecraft.level.getWorldBorder().isWithinBounds(net.minecraft.core.BlockPos.containing(pos.x(),pos.y(),pos.z())))
                    return tr("camRange");
                if(last!=null && Math.hypot(pos.x()-last.pose().x(),pos.z()-last.pose().z())*1000>32d*(key.ms()-last.ms()))
                    return tr("camFast")+" "+StudioDesk.time(last.ms());
                last=key;
            }
        }
        return "";
    }
    private void cancelWarm(boolean launch){
        if(operation.equals("prepare") && !pending.isEmpty()){
            var q=new JsonObject();q.addProperty("action","studio");q.addProperty("op","cancelWarm");
            if(launch)q.addProperty("launch",true);
            q.addProperty("request",pending);ServerMenuClient.request(q);
            pending="";status="";
        }
        warming=preflightReady=false;progress="";
    }
    private boolean canLaunch(){
        return !ServerMenuClient.supports("studio-models") || warming && preflightReady && warmed.equals(audienceNow());
    }
    private void reviewShow(boolean commands){
        if(!canLaunch())return;
        if(commands && ServerMenuClient.supports("studio-live-v2") && !ServerMenuClient.may("rivet.studio.console")){
            status="consoleRequired";return;
        }
        var current=audienceNow();
        boolean open=!specific && ServerMenuClient.supports("studio-rfx");
        var snapshot=doc;
        String summary=doc.name()+" · "+StudioDesk.time(doc.length())+"\n"+tr("castTotal")+" "+current.size()
            +(open?" · "+tr("castLater"):"")+(specific && current.size()<selectedCount()?"\n"+tr("castOffline")+" "+(selectedCount()-current.size()):"")
            +"\n"+(commands?tr("castCommands")+" "+output.cues().stream().filter(c->c.command()!=null).count():tr("castSafe"))
            +(doc.camera()==null?"":" · "+tr("camera"))+(doc.playback().hasSound()?" · "+tr("sound"):"");
        String warning=routeWarning();
        if(!warning.isEmpty())summary+="\n"+warning;
        if(commands){
            summary+="\n"+tr("confirmActions");
            for(var cue:output.cues())if(cue.command()!=null && !Boolean.TRUE.equals(cue.disabled()))
                summary+="\n"+StudioDesk.time(cue.start())+"   /"+cue.command().line();
        }
        for(var group:doc.library().groups().entrySet())
            summary+="\n"+group.getKey()+"   "+group.getValue().stream().filter(current::contains).count()+" / "+group.getValue().size();
        minecraft.setScreen(new UiConfirmDialog(ok->{
            minecraft.setScreen(this);
            if(!ok || !snapshot.version(doc.revision()).equals(doc) || ClientStudio.active()!=null)return;
            var checked=audienceNow();
            if(!checked.equals(current) || !canLaunch()){status="castChanged";return;}
            cancelWarm(true);rebuildWidgets();
            rememberAudience();
            var id=doc.id();
            var savedMembers=specific?Set.copyOf(picked):Set.<UUID>of();
            writes=writes.handleAsync((unused,previous)->{
                try{drafts.remember(id,savedMembers);}
                catch(Exception ex){minecraft.execute(()->{if(doc.id().equals(id))status="audienceError";});}
                return null;
            },Client.NETWORK);
            flush(()->request("play",commands?"live":"group"));
        },Client.tr(commands?"studio.goLive":"studio.castReview"),Component.literal(summary)));
    }
    private UUID editingViewer;
    private final Set<UUID> picked=new HashSet<>();
    private final Map<UUID,Set<StudioCast.Option>> views=new HashMap<>();
    private String rosterTicket="",rosterQuery="",rosterCursor="";
    private final Map<UUID,String> directory=new LinkedHashMap<>();
    private boolean hasDirectory(){
        return ServerMenuClient.supports("studio-rfx") && ServerMenuClient.module("players") && ServerMenuClient.supports("players")
            && ServerMenuClient.may("rivet.studio.direct");
    }
    private void roster(boolean next){
        if(!hasDirectory())return;
        if(!next){directory.clear();rosterCursor="";scroll=0;}
        var q=new JsonObject();rosterTicket=UUID.randomUUID().toString();
        q.addProperty("action","studio");q.addProperty("sequence",true);q.addProperty("op","roster");
        q.addProperty("request",rosterTicket);q.addProperty("query",rosterQuery);q.addProperty("cursor",rosterCursor);
        ServerMenuClient.request(q);
    }
    private boolean inAudience(UUID id){
        return id.equals(minecraft.player.getUUID()) || (specific?picked.contains(id):!excluded.contains(id));
    }
    private String viewRole(UUID id){
        var flags=views.getOrDefault(id,Set.of());
        if(flags.contains(StudioCast.Option.FREE))
            return flags.contains(StudioCast.Option.CLEAR_SCREEN)?"roleDirector":"roleActor";
        return flags.contains(StudioCast.Option.CLEAR_SCREEN)?"customView":"roleViewer";
    }
    private void setView(UUID id,Set<StudioCast.Option> flags){
        if(warming)cancelWarm(false);
        if(flags.isEmpty())views.remove(id);else views.put(id,Set.copyOf(flags));
        rebuildWidgets();
    }
    private EnumSet<StudioCast.Option> viewFlags(UUID id){
        var result=EnumSet.noneOf(StudioCast.Option.class);
        result.addAll(views.getOrDefault(id,Set.of()));
        return result;
    }
    private void viewerPanel(int x,int y,int w,int bottom,String name){
        var id=editingViewer;
        label(name,x,y+5,w);
        // Presets only change presentation. They never grant show controls or command rights.
        var roles=List.of("roleViewer","roleActor","roleDirector");
        int cell=(w-4)/3;
        for(int i=0;i<roles.size();i++){
            String role=roles.get(i);
            var preset=button(x+i*(cell+2),y+22,cell,tr(role),()->{
                var flags=viewFlags(id);
                flags.remove(StudioCast.Option.FREE);flags.remove(StudioCast.Option.CLEAR_SCREEN);
                if(!role.equals("roleViewer"))flags.add(StudioCast.Option.FREE);
                if(role.equals("roleDirector"))flags.add(StudioCast.Option.CLEAR_SCREEN);
                setView(id,flags);
            });
            if(role.equals(viewRole(id)))primary(preset);
            preset.setTooltip(Tooltip.create(Client.tr("studio."+role+"Hint")));
        }
        int row=y+46;
        for(var flag:StudioCast.Option.values()){
            boolean on=views.getOrDefault(id,Set.of()).contains(flag);
            var choice=button(x,row,w,tr("view"+flag),()->{
                var flags=viewFlags(id);
                if(!flags.remove(flag))flags.add(flag);
                setView(id,flags);
            });
            UiActions.leading(UiActions.quiet(choice,on));
            UiActions.style(choice,UiActions.Tone.NORMAL,on?UiIcons.CHECK:UiIcons.PLUS);
            row+=24;
        }
        primary(button(x,bottom,w,tr("backToCast"),()->{editingViewer=null;rebuildWidgets();}));
    }
    private final Set<UUID> excluded=new HashSet<>(),members=new HashSet<>();
    private String groupName="",groupDraft="",folderDraft="";
    private boolean childFolder;
    private int pageSize,popupCount;
    private boolean popup(){return Set.of("camKey","cast","groups","members","folder","audience","compose","tags").contains(tab);}
    private void closePanel(){
        if(tab.equals("cast") && editingViewer!=null){editingViewer=null;rebuildWidgets();return;}
        if(tab.equals("cast"))cancelWarm(false);
        saved=null;tab="";scroll=0;rebuildWidgets();
    }
    private LinkedHashMap<UUID,String> online(){
        var out=new LinkedHashMap<UUID,String>();
        minecraft.getConnection().getOnlinePlayers().stream()
            .sorted(Comparator.comparing(p->p.getProfile().getName(),String.CASE_INSENSITIVE_ORDER))
            .forEach(p->{
                var id=p.getProfile().getId();
                if(!id.equals(minecraft.player.getUUID()))out.put(id,p.getProfile().getName());
            });
        return out;
    }
    private void selectGroup(String name){
        groupName=groupDraft=name;
        members.clear();members.addAll(doc.library().groups().getOrDefault(name,Set.of()));
        tab("members");
    }
    private void saveGroup(){
        String name=groupDraft.strip();
        var org=doc.library();var groups=new TreeMap<>(org.groups());
        if(name.isBlank() || !name.equals(groupName) && groups.containsKey(name)){status="invalidName";return;}
        groups.remove(groupName);groups.put(name,Set.copyOf(members));
        var tracks=doc.tracks().stream().map(t->new Track(t.name(),t.locked(),t.muted(),t.clips().stream()
            .map(c->groupName.equals(c.audience())?new Clip(c.cue(),name):c).toList())).toList();
        var value=new StudioSequence(2,doc.id(),doc.owner(),doc.revision(),doc.name(),doc.length(),doc.anchored(),
            doc.anchors(),tracks,doc.camera(),new Organization(groups,org.folders()));
        change(value);tab("groups");
    }
    private void folderPanel(int x,int y,int w,int bottom){
        var org=doc.library();
        String path=browser.selected;
        if(!org.folders().containsKey(path))path="";
        String parent=path;
        addRenderableWidget(UiFields.text(font,x,y,w,20,tr("folderName"),tr("folderName"),32,folderDraft,s->folderDraft=s));
        if(!parent.isEmpty()){
            button(x,y+24,w,tr(childFolder?"nestedIn":"atRoot")+(childFolder?"  /  "+parent:""),()->{
                childFolder=!childFolder;rebuildWidgets();
            });
            button(x,y+50,w,tr("removeFolder")+"  /  "+parent,()->{
                var folders=new TreeMap<>(org.folders());
                folders.remove(parent);browser.selected="";
                change(doc.organize(new Organization(org.groups(),folders)));closePanel();
            }).active=org.folders().keySet().stream().noneMatch(k->k.startsWith(parent+"/"));
        }
        label(tr("folderHint"),x,bottom-30,w);
        primary(button(x,bottom,w,tr("addFolder"),()->{
            String name=folderDraft.strip();
            var folders=new TreeMap<>(org.folders());
            String key=childFolder && !parent.isEmpty()?parent+"/"+name:name;
            if(name.isEmpty() || name.contains("/") || folders.containsKey(key)){status="invalidName";return;}
            folders.put(key,List.of());
            change(doc.organize(new Organization(org.groups(),folders)));
            browser.query="";browser.reveal(key);browser.top=0;closePanel();
        }));
    }
    private int paramIndex;
    private Runnable addParameterKey;
    private void parameterPanel(int x,int y,int w,StudioPackage.Definition def){
        var cue=clip().cue();
        var fx=cue.effect();
        var binding=fx.binding()==null?new StudioBinding(null):fx.binding();
        paramIndex=Math.clamp(paramIndex,0,def.parameters().size()-1);
        var p=def.parameters().get(paramIndex);
        if(!inside(cue)){
            label(tr("insideClip"),x,y+6,w);
            button(x,y+22,w,tr("clipBeginning"),()->seek(cue.start()));
            return;
        }
        int ms=(int)cue.sourceTime(head);
        var keys=binding.keys().stream().filter(k->k.id().equals(p.id())).sorted(Comparator.comparingInt(StudioBinding.Key::ms)).toList();
        var key=keys.stream().filter(k->k.ms()==ms).findFirst().orElse(null);
        double value=binding.value(p,ms);
        boolean color=p.type().equals("color"),toggle=p.type().equals("bool");
        Function<StudioPackage.Parameter,String> caption=param->fx.model()?tr("model."+param.id()):fx.type().screenOnly()?tr("optics."+param.id()):param.label();
        var pick=button(x,y,w-23,caption.apply(p),()->choices(x,y+21,def.parameters().stream().map(caption).toList(),
            i->{paramIndex=i;rebuildWidgets();}));
        UiActions.leading(UiActions.style(pick,UiActions.Tone.NORMAL,UiIcons.DOWN));
        tool(x+w-21,y,"resetParam",UiIcons.REFRESH,()->{
            var values=new TreeMap<>(binding.values());values.remove(p.id());
            var list=new ArrayList<>(binding.keys());list.removeAll(keys);
            updateEffect(fx.bind(new StudioBinding(binding.file(),values,list)));
        });
        var input=UiFields.text(font,x,y+22,w-48,20,tr("fxValue"),"",color?6:16,
            color?String.format("%06X",(int)value):decimal(value),s->{});
        if(!toggle)addRenderableWidget(input);
        var curve=key==null?StudioMotion.Curve.of(StudioMotion.Ease.BOTH):key.curve();
        BiConsumer<Boolean,StudioMotion.Curve> apply=(animate,ease)->{
            double next=toggle?(animate?value:1-value):color?Integer.parseInt(input.getValue(),16):Double.parseDouble(input.getValue().replace(',','.'));
            if(!(next>=p.min() && next<=p.max()))throw new IllegalArgumentException();
            var values=new TreeMap<>(binding.values());
            var list=new ArrayList<>(binding.keys());
            if(animate || !keys.isEmpty()){
                list.remove(key);list.add(new StudioBinding.Key(p.id(),ms,next,ease));
            }else values.put(p.id(),next);
            updateEffect(fx.bind(new StudioBinding(binding.file(),values,list)));
        };
        if(fx.model() && p.id().equals("animation")){
            removeWidget(input);
            var model=StudioMeshes.model(binding.file());
            if(model!=null){
                var names=new ArrayList<String>();
                for(var animation:model.animations)names.add((names.size()+1)+" · "+animation.name());
                button(x,y+22,w-24,names.get(Math.clamp(Math.round(value)-1,0,names.size()-1)),()->
                    choices(x,y+44,names,i->{input.setValue(Integer.toString(i+1));apply.accept(false,StudioMotion.Curve.of(StudioMotion.Ease.STEP));}));
            }
        }else if(toggle)button(x,y+22,w-24,tr(value==0?"switchOff":"switchOn"),()->apply.accept(false,curve));
        else{
            motionInput=input;motionApply=()->apply.accept(false,curve);
            tool(x+w-46,y+22,"acceptEdit",UiIcons.CHECK,motionApply);
        }
        addParameterKey=()->apply.accept(true,curve);
        var diamond=tool(x+w-22,y+22,key==null?"key":"removeKeyProperty",UiIcons.KEY,()->{
            if(key==null)apply.accept(true,curve);
            else if(hasShiftDown())changeFrame(StudioKeyframe.at(cue,ms).remove(cue));
            else{
                var list=new ArrayList<>(binding.keys());list.remove(key);
                updateEffect(fx.bind(new StudioBinding(binding.file(),binding.values(),list)));
            }
        });
        UiActions.iconColor(diamond,key==null?UiKit.muted():UiKit.accent());
        if(color){
            label(tr("color")+" · RRGGBB",x,y+50,w-28);
            labels.add(g->UiKit.control(g,x+w-26,y+48,24,12,UiPalette.color(0xff000000|(int)value)));
        }else if(!toggle && !p.id().equals("animation")){
            var limits=Component.literal(caption.apply(p)+" · "+decimal(p.min())+" – "+decimal(p.max()));
            var slider=addRenderableWidget(UiFields.slider(x,y+44,w,limits,(value-p.min())/(p.max()-p.min()),
                v->input.setValue(decimal(p.min()+v*(p.max()-p.min()))),()->guard(()->apply.accept(false,curve))));
            slider.setTooltip(Tooltip.create(limits));
        }else label(tr("keyHint"),x,y+50,w);
        tool(x,y+66,"prevKey",UiIcons.PREV,()->adjacentKey(-1)).active=neighbor(cue,-1)!=null;
        tool(x+w-20,y+66,"nextKey",UiIcons.NEXT,()->adjacentKey(1)).active=neighbor(cue,1)!=null;
        if(!toggle && key!=null)choice(x+22,y+66,w-44,"ease",curve.ease(),ease->apply.accept(true,StudioMotion.Curve.of(ease)));
        else label(tr("motionKeys")+" · "+StudioKeyframe.times(cue).size(),x+24,y+72,w-48);
    }
    private void panelHeader(int x,int y,int w,int part,String name,String icon){
        boolean active=section==part;
        String caption=tr(name);
        if(active && part==3 && !StudioKeyframe.at(clip().cue(),(int)editTime(clip().cue())).empty()){
            var q=clip().cue();
            String timed=caption+" · "+StudioDesk.time(q.start()+(int)editTime(q)-q.sourceOffset());
            if(font.width(timed)+44<=w)caption=timed;
        }
        var header=button(x,y,w,caption,()->{section=active?0:part;graph=false;rebuildWidgets();});
        UiActions.leading(UiActions.quiet(UiActions.style(header,UiActions.Tone.NORMAL,icon),active));
        UiActions.iconColor(header,active?UiKit.accent():UiKit.muted());
        labels.add(g->{
            if(active)line(g,x-4,y+2,2,16,UiKit.accent());
            else line(g,x,y+20,w,1,UiKit.border());
            UiIcons.draw(g,active?UiIcons.DOWN:UiIcons.RIGHT,x+w-15,y+4,active?UiKit.accent():UiKit.muted());
        });
    }
    private void panel(){
        var d=UiDialog.fit(width,height,354,320);
        int x=d.body().x(),y=d.body().y(),w=d.body().width(),bottom=d.footer().y()+23;
        String title=switch(tab){case "camKey"->"camKey";case "compose"->"composition";case "tags"->"tags";case "folder"->"addFolder";case "groups"->"groups";case "members"->"editGroup";case "audience"->"fxAudience";default->"startShow";};
        label(tr(title),x,y-24,w-40);
        button(x+w-24,y-31,24,"×",this::closePanel);
        if(tab.equals("camKey")){cameraPanel(x,y,w,bottom);return;}
        if(tab.equals("compose")){composePanel(x,y,w,bottom);return;}
        if(tab.equals("tags")){
            var input=addRenderableWidget(UiFields.text(font,x,y,w,20,tr("tags"),tr("tagsHint"),80,tagText,s->tagText=s));
            primary(button(x,bottom,w,tr("acceptEdit"),()->{
                String tags=input.getValue().strip();
                if(tags.isEmpty())browser.tags.remove(tagId);
                else if(browser.tags.containsKey(tagId) || browser.tags.size()<400)browser.tags.put(tagId,tags);
                else{status="prefError";return;}
                preferences(false);closePanel();
            }));
            return;
        }
        if(tab.equals("folder")){folderPanel(x,y,w,bottom);return;}
        if(tab.equals("audience")){
            var options=new ArrayList<>(doc.library().groups().keySet());
            options.addFirst(null);
            pageSize=Math.max(1,(bottom-y-26)/23);
            popupCount=options.size();
            scroll=Math.clamp(scroll,0,Math.max(0,popupCount-pageSize));
            for(int i=scroll;i<Math.min(popupCount,scroll+pageSize);i++){
                String name=options.get(i);
                boolean chosen=Objects.equals(name,clip().audience());
                var b=button(x,y+(i-scroll)*23,w,name==null?tr("fxAll"):name,()->{
                    replace(new Clip(clip().cue(),name));closePanel();
                });
                UiActions.leading(UiActions.quiet(b,chosen));
                if(chosen)UiActions.style(b,UiActions.Tone.NORMAL,UiIcons.CHECK);
            }
            if(popupCount>pageSize)label(tr("scrollList"),x,bottom-16,w);
            button(x,bottom,w,tr("groups"),()->tab("groups"));
            return;
        }
        var users=online();
        boolean show=tab.equals("cast"),groups=tab.equals("groups");
        if(show){
            var self=minecraft.player.getUUID();
            if(self.equals(editingViewer)){viewerPanel(x,y,w,bottom,tr("myself"));return;}
            if(editingViewer!=null && directory.containsKey(editingViewer))users.putIfAbsent(editingViewer,directory.get(editingViewer));
            if(editingViewer!=null && users.containsKey(editingViewer)){
                viewerPanel(x,y,w,bottom,users.get(editingViewer));return;
            }
            boolean open=!specific && ServerMenuClient.supports("studio-rfx");
            int n=specific?selectedCount():audienceNow().size();
            int half=(w-4)/2;
            var all=button(x,y,half,tr("fxAll"),()->{rememberAudience();specific=false;tab("cast");});
            var chosen=button(x+half+4,y,half,tr("specific"),()->{specific=true;tab("cast");});
            primary(specific?chosen:all);
            if(users.isEmpty() && !ServerMenuClient.supports("studio-rfx")){
                label(tr("soloHint"),x,y+36,w);
                primary(button(x,bottom,w,tr("onlyMe"),()->{closePanel();walk();}));
                return;
            }
            if(ServerMenuClient.supports("studio-rfx")){
                var prep=button(x,y+24,half,tr(warming?"stopWarm":"prepare"),()->{
                    if(warming){cancelWarm(false);rebuildWidgets();}
                    else flush(()->request("prepare",null));
                });
                prep.active=warming || pending.isEmpty() || operation.equals("save");
                label(progress,x+half+4,y+30,w-half-26);
                if(warming)tool(x+w-20,y+24,"viewers",UiIcons.EYE,()->StudioReport.viewers(this));
                String tip=progress+(progress.isEmpty()?"":"\n")+routeWarning();
                if(!tip.isBlank())prep.setTooltip(Tooltip.create(Component.literal(tip)));
                y+=24;
            }
            boolean commands=doc.playback().hasCommands() && ServerMenuClient.may("rivet.studio.execute");
            var launch=button(x,bottom,commands?(w-4)/2:w,tr(commands?"rehearse":"startShow"),()->reviewShow(false));
            primary(launch);
            launch.active=canLaunch();
            launch.setTooltip(Tooltip.create(Client.tr(launch.active?"studio.castSafe":"studio.hostWaiting")));
            if(commands){
                var live=button(x+(w+4)/2,bottom,(w-4)/2,tr("goLive"),()->reviewShow(true));
                boolean allowed=!ServerMenuClient.supports("studio-live-v2") || ServerMenuClient.may("rivet.studio.console");
                live.active=launch.active && allowed;
                if(!launch.active)live.setTooltip(Tooltip.create(Client.tr("studio.hostWaiting")));
                else if(!allowed)live.setTooltip(Tooltip.create(Client.tr("studio.consoleRequired")));
            }
            label(open?tr("openAudience"):tr("selectedCount")+" "+n,x,bottom-17,w-76);
            if(!specific){
                int omitted=excluded.size();
                button(x,y+24,w,tr("exceptions")+(omitted>0?"  ·  "+omitted:""),()->{expanded=!expanded;scroll=0;if(expanded)roster(false);rebuildWidgets();});
                if(!expanded)users.clear();
                y+=24;
            }
            if((specific || expanded) && hasDirectory()){
                addRenderableWidget(UiFields.text(font,x,y+24,w-86,20,tr("findViewer"),tr("findViewer"),32,rosterQuery,s->rosterQuery=s));
                tool(x+w-84,y+24,"findViewer",UiIcons.SEARCH,()->roster(false));
                button(x+w-60,y+24,60,tr("next"),()->roster(true)).active=!rosterCursor.isEmpty();
                users.keySet().removeIf(id->!users.get(id).toLowerCase(Locale.ROOT).contains(rosterQuery.toLowerCase(Locale.ROOT)));
                directory.forEach((id,name)->users.putIfAbsent(id,name+" · "+tr("offline")));
                y+=24;
            }
            String author=tr("myself")+" · "+minecraft.player.getGameProfile().getName();
            if(!expanded && !specific || author.toLowerCase(Locale.ROOT).contains(rosterQuery.toLowerCase(Locale.ROOT)))
                users.putFirst(self,author);
        }else if(groups){
            label(tr("groupHint"),x,y+5,w);
            if(doc.library().groups().isEmpty())label(tr("noGroups"),x,y+36,w);
            primary(button(x,bottom,w,tr("newGroup"),()->selectGroup("")));
        }else{
            addRenderableWidget(UiFields.text(font,x,y,w,20,tr("groupName"),tr("groupName"),32,groupDraft,s->groupDraft=s));
            users.put(minecraft.player.getUUID(),tr("myself"));
            primary(button(x,bottom,(w-4)/2,tr("save"),this::saveGroup));
            button(x+(w+4)/2,bottom,(w-4)/2,tr("delete"),()->{
                var org=doc.library();var list=new TreeMap<>(org.groups());list.remove(groupName);
                change(doc.organize(new Organization(list,org.folders())));tab("groups");
            }).active=!groupName.isEmpty() && doc.tracks().stream().flatMap(t->t.clips().stream()).noneMatch(c->groupName.equals(c.audience()));
            label(tr("selectedCount")+" "+members.size(),x,bottom-17,w-76);
        }
        pageSize=Math.max(1,(bottom-y-52)/23);
        popupCount=groups?doc.library().groups().size():users.size();
        scroll=Math.clamp(scroll,0,Math.max(0,popupCount-pageSize));
        int i=0;
        if(groups){
            for(var entry:doc.library().groups().entrySet()){
                int j=i++-scroll;if(j<0 || j>=pageSize)continue;
                UiActions.leading(button(x,y+26+j*23,w,entry.getKey()+"   ·   "+entry.getValue().size(),()->selectGroup(entry.getKey())));
            }
        }else for(var entry:users.entrySet()){
            int j=i++-scroll;if(j<0 || j>=pageSize)continue;
            var ids=show?(specific?picked:excluded):members;
            var id=entry.getKey();boolean on=show?inAudience(id):ids.contains(id);
            if(show){
                boolean author=id.equals(minecraft.player.getUUID());
                String action=author?"myRole":views.containsKey(id)?viewRole(id):"viewOptions";
                var options=button(x+w-100,y+26+j*23,100,tr(action),()->{
                    editingViewer=id;rebuildWidgets();
                });
                options.active=on;
                if(author){
                    var host=button(x,y+26+j*23,w-104,entry.getValue()+" · "+tr(viewRole(id)),()->{
                        editingViewer=id;rebuildWidgets();
                    });
                    UiActions.leading(UiActions.quiet(host,true));
                    UiActions.style(host,UiActions.Tone.NORMAL,UiIcons.CHECK);
                    continue;
                }
            }
            var b=button(x,y+26+j*23,show?w-104:w,entry.getValue(),()->{
                if(!ids.remove(id))ids.add(id);
                rebuildWidgets();
            });
            UiActions.leading(UiActions.quiet(b,on));UiActions.style(b,UiActions.Tone.NORMAL,on?UiIcons.CHECK:UiIcons.PLUS);
        }
        if(popupCount>pageSize){
            button(x+w-64,bottom-24,30,"‹",()->{scroll-=pageSize;rebuildWidgets();}).active=scroll>0;
            button(x+w-32,bottom-24,32,"›",()->{scroll+=pageSize;rebuildWidgets();}).active=scroll+pageSize<popupCount;
        }
    }
    private boolean command;
    private EditBox commandField;
    private final List<Button> choices=new ArrayList<>();
    private int suggestion,suggestionTop;
    private List<String> suggestions=List.of();
    private void suggest(EditBox input,int x,int y,int w){
        commandField=input;
        for(int i=0;i<Math.min(16,((drawer?height:deck)-y)/23);i++){
            int index=i;
            var option=button(x,y+i*23,w,"",()->complete(index));
            UiActions.leading(option);option.visible=false;
            choices.add(option);
        }
        input.setResponder(this::refreshSuggestions);
        refreshSuggestions(input.getValue());
    }
    private void complete(int index){
        String value=choices.get(index).getMessage().getString();
        commandField.setValue(value);
        commandField.moveCursorToEnd(false);
        setFocused(commandField);
    }
    private void refreshSuggestions(String raw){
        var input=commandField;
        String line=raw.startsWith("/")?raw.substring(1):raw;
        suggestion=suggestionTop=0;
        var list=new TreeSet<String>();
        var dispatcher=minecraft.getConnection().getCommands();
        String root=line.split(" ",-1)[0];
        if(!line.contains(" ")){
            for(var node:dispatcher.getRoot().getChildren()){
                String name=node.getName();
                if(name.startsWith(root))list.add("/"+name+(node.getChildren().isEmpty()?"":" "));
            }
            for(var commandName:List.of("weather","time","give","scoreboard","effect","execute","say","playsound","tag","experience","me","stopsound")){
                String name=commandName+" ";
                if(name.startsWith(line) && StudioCommand.allowedPrefix(name))list.add("/"+name);
            }
        }else if(StudioCommand.allowedPrefix(line)){
            if(dispatcher.getRoot().getChild(root)==null){showSuggestions(list);return;}
            var parse=dispatcher.parse(line,minecraft.getConnection().getSuggestionsProvider());
            dispatcher.getCompletionSuggestions(parse).thenAccept(result->minecraft.execute(()->{
                if(commandField!=input || !input.getValue().equals(raw))return;
                for(var entry:result.getList()){
                    String value=entry.apply(line);
                    if(!value.equals(line) && StudioCommand.allowedPrefix(value))list.add("/"+value);
                }
                showSuggestions(list);
            }));
        }
        showSuggestions(list);
    }
    private void showSuggestions(Set<String> list){
        suggestions=List.copyOf(list);
        displayChoices();
    }
    private void moveChoice(int delta){
        if(suggestions.isEmpty() || choices.isEmpty())return;
        int target=suggestionTop+suggestion;
        target=Math.floorMod(target+delta,suggestions.size());
        suggestionTop=Math.clamp(suggestionTop,Math.max(0,target-choices.size()+1),target);
        suggestion=target-suggestionTop;
        displayChoices();
    }
    private void displayChoices(){
        var values=suggestions.listIterator(suggestionTop);
        for(var button:choices){
            button.visible=values.hasNext();
            if(!button.visible)button.setMessage(Component.empty());
            if(button.visible){
                var value=Component.literal(values.next());
                button.setMessage(value);
                String command=value.getString();
                String hint=command.endsWith("@a ")?"audienceTarget":"serverTarget";
                button.setTooltip(Tooltip.create(Component.literal(command+" · "+tr(hint))));
            }
        }
        highlightChoice();
    }
    private void highlightChoice(){
        for(int i=0;i<choices.size();i++)UiActions.quiet(choices.get(i),i==suggestion);
    }
    private boolean graph,basic,repeat,snapping=true;
    private int section=1,controlPoint;
    private UUID inspected;
    private StudioMotion.Channel channel=StudioMotion.Channel.SCALE;
    private StudioMotion.Curve draftCurve;
    private StudioKeyframe movingFrame;
    private void focusFrame(Cue q,StudioKeyframe frame){
        graph=false;
        if(!frame.parameters().isEmpty() && (section==4 || frame.motion().isEmpty())){
            var def=StudioSkyShader.definition(q.effect());
            if(def!=null){
                var params=def.parameters();
                for(int i=0;i<params.size();i++){
                    String id=params.get(i).id();
                    if(frame.parameters().stream().noneMatch(k->k.id().equals(id)))continue;
                    if(section!=4 || paramIndex>=params.size() ||
                        frame.parameters().stream().noneMatch(k->k.id().equals(params.get(paramIndex).id())))paramIndex=i;
                    section=4;return;
                }
            }
        }
        section=3;
        if(!frame.motion().isEmpty() && frame.motion().stream().noneMatch(k->k.channel()==channel))
            channel=frame.motion().getFirst().channel();
    }
    private int draftMs,graphKey;
    private double keyGrab;
    private int gestureTime;
    private int shiftedTime(double x,double grab,int ms){
        if(Math.abs(x-grab)<3)return ms;
        return Math.max(0,ms+(int)Math.round((x-grab)*span()/timelineWidth()));
    }
    private boolean inside(Cue cue){
        return head>=cue.start() && head<=cue.start()+cue.duration();
    }
    private int edgePixel(Cue q,boolean exit,int in,int out){
        int l=pixel(q.start()),r=Math.max(l+5,pixel(q.start()+q.duration()));
        int mid=pixel(q.start()+in),end=pixel(q.start()+q.duration()-out);
        int px=exit?end:mid;
        if(in>0 && out>0 && end-mid<8){
            int center=Math.clamp((mid+end)/2,l+Math.min(6,(r-l)/2),r-Math.min(6,(r-l)/2));
            px=center+(exit?4:-4);
        }
        return Math.clamp(px,l+2,r-2);
    }
    private int keyPixel(Cue q,int ms){
        if(ms<q.sourceOffset() || ms>q.sourceOffset()+q.duration())return -1;
        int left=Math.max(rail+6,pixel(q.start()));
        int right=Math.min(width-8,Math.max(pixel(q.start())+5,pixel(q.start()+q.duration())));
        return cameraKeyPixel(pixel(q.start()+ms-q.sourceOffset()),left,right);
    }
    private boolean selectKey(int row,double x,double y){
        if(row<0 || row>=doc.tracks().size() || x<rail+6 || x>width-8)return false;
        int dy=(int)y-lanes-(row-first)*24;
        if(dy<12 || dy>21)return false;
        var track=doc.tracks().get(row);
        if(track.locked())return false;
        double best=Double.POSITIVE_INFINITY;
        Cue hit=null;
        for(var c:track.clips()){
            var q=c.cue();
            for(int ms:StudioKeyframe.times(q)){
                int px=keyPixel(q,ms);
                if(px<0 || Math.abs(px-x)>4)continue;
                double score=Math.abs(px-x)+(q.id().equals(selected)?0:.1);
                if(score<best){best=score;hit=q;draftMs=ms;}
            }
        }
        if(hit==null)return false;
        setFocused(null);multi.clear();mark=-1;lane=row;selected=hit.id();
        if(!selected.equals(inspected))paramIndex=0;
        inspected=selected;graph=basic=false;
        movingFrame=StudioKeyframe.at(hit,draftMs);
        focusFrame(hit,movingFrame);
        keyGrab=x;clock=-1;pausedAt=-1;head=hit.start()+draftMs-hit.sourceOffset();
        rebuildWidgets();drag=14;
        return true;
    }
    private StudioKeyframe copiedKey;
    private Cue copiedFrom;
    private long editTime(Cue q){
        return graph && section==3?graphKey:q.sourceTime(head);
    }
    private Integer neighbor(Cue q,int direction){
        var times=StudioKeyframe.times(q);
        int ms=(int)editTime(q);
        return direction<0?times.lower(ms):times.higher(ms);
    }
    private void adjacentKey(int direction){
        var q=clip().cue();
        var ms=neighbor(q,direction);
        if(ms==null)return;
        focusFrame(q,StudioKeyframe.at(q,ms));
        seek(q.start()+ms-q.sourceOffset());
    }
    private void changeFrame(Cue value){
        replace(new Clip(value,clip().audience()));
    }
    private Button tool(int x,int y,String name,String icon,Runnable run){
        var b=addRenderableWidget(UiActions.tool(Client.tr("studio."+name),icon,x,y,()->guard(run)));
        return UiActions.quiet(b,false);
    }
    private void choices(int x,int y,List<String> labels,IntConsumer select){
        var items=new ArrayList<UiContextPopup.Item>();
        for(int i=0;i<labels.size();i++){
            int index=i;
            items.add(new UiContextPopup.Item(Component.literal(labels.get(i)),()->guard(()->select.accept(index)),false));
        }
        minecraft.setScreen(new UiContextPopup(this,x,y,items));
    }
    private <T extends Enum<T>> Button choice(int x,int y,int w,String prefix,T current,Consumer<T> select){
        T[] options=current.getDeclaringClass().getEnumConstants();
        var labels=Arrays.stream(options).map(opt->tr(prefix+opt.name())).toList();
        var b=button(x,y,w,labels.get(current.ordinal()),()->choices(x,y+21,labels,i->select.accept(options[i])));
        UiActions.style(b,UiActions.Tone.NORMAL,UiIcons.DOWN);
        return b;
    }
    private void pauseEffects(StudioMotion.Pause mode){
        var tracks=new ArrayList<Track>();
        for(var t:doc.tracks()){
            if(t.locked()){tracks.add(t);continue;}
            var clips=new ArrayList<Clip>();
            for(var c:t.clips()){
                if(c.cue().effect()==null || Boolean.TRUE.equals(c.cue().locked())){clips.add(c);continue;}
                var m=c.cue().animation();
                clips.add(new Clip(c.cue().animate(new StudioMotion(m.in(),m.out(),mode,m.keys())),c.audience()));
            }
            tracks.add(new Track(t.name(),false,t.muted(),clips));
        }
        change(doc.edit(tracks,doc.anchors()));
    }
    private void animate(StudioMotion value){
        var c=clip();
        if(c==null || doc.tracks().get(lane).locked()){status="lockedTrack";return;}
        replace(new Clip(c.cue().animate(value),c.audience()));
    }
    private void edge(boolean exit,StudioMotion.Edge edge){
        if(edge.style()==StudioMotion.Style.NONE || edge.ms()==0)graph=false;
        var c=clip();
        if(c==null || doc.tracks().get(lane).locked()){status="lockedTrack";return;}
        replace(new Clip(c.cue().withTransition(exit,edge),c.audience()));
    }
    private void timing(boolean exit,int ms){
        var q=clip().cue();var motion=q.transitions();
        var e=exit?motion.out():motion.in();
        int max=q.duration();
        int length=Math.clamp(ms,0,max);
        var style=length==0?StudioMotion.Style.NONE:e.style()==StudioMotion.Style.NONE?StudioMotion.Style.FADE:e.style();
        edge(exit,new StudioMotion.Edge(style,length,e.curve()));
    }
    private StudioMotion.Key currentKey(){
        if(clip()==null)return null;
        var q=clip().cue();
        for(var k:q.animation().keys())if(k.ms()==editTime(q) && k.channel()==channel)return k;
        return null;
    }
    private void putKey(double value,StudioMotion.Curve curve){
        var c=clip();
        if(c==null || c.cue().command()!=null)return;
        var q=c.cue();int at=q.start()+(int)editTime(q)-q.sourceOffset();
        if(at<q.start() || at>q.start()+q.duration()){status="cutHint";return;}
        animate(q.animation().key(currentKey(),new StudioMotion.Key(channel,(int)q.sourceTime(at),value,curve)));
    }
    private void keyAtHead(){
        if(clip()==null || clip().cue().command()!=null){status="cutHint";return;}
        if(doc.tracks().get(lane).locked()){status="lockedTrack";return;}
        if(!Objects.equals(inspected,selected)){
            inspected=selected;section=3;paramIndex=0;
            channel=clip().cue().sound()==null?StudioMotion.Channel.SCALE:StudioMotion.Channel.OPACITY;
        }
        if(!inside(clip().cue())){status="insideClip";return;}
        if(section==3 && motionApply!=null && motionInput!=null && !motionInput.getValue().equals(
            decimal(clip().cue().animation().value(channel,editTime(clip().cue()))))){motionApply.run();return;}
        if(section==4){if(addParameterKey!=null)addParameterKey.run();else status="insideClip";return;}
        var q=clip().cue();section=3;graph=false;
        if(currentKey()==null)putKey(q.animation().value(channel,q.sourceTime(head)),StudioMotion.Curve.of(StudioMotion.Ease.BOTH));
        if(properties==0)drawer=true;
        rebuildWidgets();
    }
    private void setCurve(StudioMotion.Curve curve){
        if(section==3){
            var k=currentKey();
            if(k!=null)putKey(k.value(),curve);
            return;
        }
        var e=currentEdge();
        edge(section==2,new StudioMotion.Edge(e.style(),e.ms(),curve));
    }
    private StudioMotion.Edge currentEdge(){
        var m=clip().cue().transitions();
        return section==2?m.out():m.in();
    }
    private StudioMotion.Curve currentCurve(){
        return draftCurve!=null?draftCurve:section==3 && currentKey()!=null?currentKey().curve():currentEdge().curve();
    }
    private void editText(Clip c){
        if(!ServerMenuClient.supports("studio-text")){status="mediaUnsupported";return;}
        if(doc.tracks().get(lane).locked()){status="lockedTrack";return;}
        var cue=c.cue();
        minecraft.setScreen(new StudioTextEditor(this,new StudioText(cue.text(),cue.styles()),value->{
            if(!c.equals(clip()) || doc.tracks().get(lane).locked())return false;
            var updated=cue.withText(value);
            if(!updated.equals(cue))replace(new Clip(updated,c.audience()));
            return clip()!=null && clip().cue().equals(updated);
        }));
    }
    private void motionPanel(int x,int y,int w,Clip c){
        var q=c.cue();var m=q.transitions();
        boolean locked=doc.tracks().get(lane).locked();
        var def=q.effect()==null?null:StudioSkyShader.definition(q.effect());
        boolean parameters=def!=null && !def.parameters().isEmpty() && ServerMenuClient.supports("studio-rfx");
        if(!Objects.equals(inspected,q.id())){
            inspected=q.id();section=parameters && !locked?4:1;paramIndex=0;
            graph=false;channel=q.sound()==null?StudioMotion.Channel.SCALE:StudioMotion.Channel.OPACITY;
        }
        int z=y-6;
        if(q.kind()==Kind.TITLE){
            var titleButton=button(x,z,w,tr("editText"),()->editText(c));
            titleButton.active=!locked;
            titleButton.setTooltip(Tooltip.create(Client.tr("studio.overlayResize")));
            z+=24;
        }
        var open=button(x,z,w,tr("transformTime"),()->{drawer=true;basic=true;graph=false;rebuildWidgets();});
        if(overlay(q))open.setTooltip(Tooltip.create(Client.tr("studio.overlayResize")));
        UiActions.leading(UiActions.style(open,UiActions.Tone.NORMAL,UiIcons.TARGET));z+=24;
        if(parameters){
            panelHeader(x,z,w,4,"parameters",UiIcons.BRUSH);z+=22;
            if(section==4){
                if(locked){label(tr("lockedTrack"),x,z+6,w);z+=22;}
                else{parameterPanel(x+3,z+1,w-6,def);z+=90;}
            }
        }
        for(int i=1;i<=3;i++){
            int part=i;boolean exit=i==2,expanded=section==i;
            var e=exit?m.out():m.in();
            panelHeader(x,z,w,i,i==1?"entrance":i==2?"departure":"motionKeys",i==1?UiIcons.NEXT:i==2?UiIcons.PREV:UiIcons.KEY);
            String summary=i==3?""+StudioKeyframe.times(q).size():seconds(e.ms());
            if(!expanded && font.width(tr(i==1?"entrance":i==2?"departure":"motionKeys"))+font.width(summary)+52<w)
                label(summary,x+w-20-font.width(summary),z+6,font.width(summary)+1);
            z+=22;
            if(!expanded)continue;
            int left=Math.min(60,w/2-2),a=x+left,b=w-left;
            if(i<=2){
                label(tr("transitionKind"),x+3,z+6,left-3);
                choice(a,z,b,"style",e.style(),style->edge(exit,new StudioMotion.Edge(style,
                    style==StudioMotion.Style.NONE?0:e.ms()==0?Math.max(1,q.duration()/4):e.ms(),e.curve()))).active=!locked;
                z+=22;
                label(tr("timeSeconds"),x+3,z+6,left-3);
                var input=addRenderableWidget(UiFields.text(font,a,z,b-23,20,tr("timeSeconds"),"",8,decimal(e.ms()/1000d),s->{}));
                Runnable apply=()->timing(exit,(int)Math.round(1000*Double.parseDouble(input.getValue().replace(',','.'))));
                tool(x+w-21,z,"acceptEdit",UiIcons.CHECK,apply).active=!locked;
                input.setEditable(!locked);
                motionInput=input;motionApply=apply;
                z+=22;
                label(tr("easing"),x+3,z+6,left-3);
                choice(a,z,b,"ease",e.curve().ease(),kind->{
                    if(kind==StudioMotion.Ease.CUSTOM){graph=true;drawer=false;}
                    setCurve(StudioMotion.Curve.of(kind));rebuildWidgets();
                }).active=!locked;
                z+=22;
            }else{
                tool(x,z,"prevKey",UiIcons.PREV,()->adjacentKey(-1)).active=!live && neighbor(q,-1)!=null;
                if(q.sound()==null){
                    var options=Arrays.stream(StudioMotion.Channel.values()).filter(v->!overlay(q) ||
                        switch(v){case Z,YAW,PITCH->m.keys().stream().anyMatch(k->k.channel()==v);default->true;}).toList();
                    if(!options.contains(channel))channel=StudioMotion.Channel.SCALE;
                    var frame=StudioKeyframe.at(q,(int)editTime(q));
                    var names=options.stream().map(v->(frame.motion().stream().anyMatch(key->key.channel()==v)?"◆ ":"")+tr("channel"+v.name())+switch(v){
                        case X,Y,Z->overlay(q)?" %":" "+tr("blockUnit");default->"";}).toList();
                    int yMenu=z+21;
                    var pick=button(x+22,z,w-44,names.get(options.indexOf(channel)),()->choices(x+22,yMenu,names,
                        index->{graph=false;channel=options.get(index);rebuildWidgets();}));
                    UiActions.style(pick,UiActions.Tone.NORMAL,UiIcons.DOWN);
                }
                else label(tr("volume"),x+25,z+6,w-48);
                tool(x+w-20,z,"nextKey",UiIcons.NEXT,()->adjacentKey(1)).active=!live && neighbor(q,1)!=null;
                z+=22;
                var k=currentKey();
                if(!inside(q)){
                    label(tr("insideClip"),x,z+6,w);
                    button(x,z+22,w,tr("clipBeginning"),()->seek(q.start()));
                    z+=44;continue;
                }
                var input=addRenderableWidget(UiFields.text(font,x,z,w-48,20,tr("keyValue"),"",12,
                    decimal(m.value(channel,editTime(q))),s->{}));
                input.setEditable(!locked);
                motionInput=input;
                motionApply=()->putKey(Double.parseDouble(input.getValue().replace(',','.')),k==null?StudioMotion.Curve.of(StudioMotion.Ease.BOTH):k.curve());
                var applyKey=tool(x+w-46,z,k==null?"setKey":"acceptEdit",k==null?UiIcons.KEY:UiIcons.CHECK,motionApply);
                applyKey.active=!locked;
                if(k!=null)UiActions.iconColor(applyKey,UiKit.accent());
                tool(x+w-22,z,"removeKeyProperty",UiIcons.DELETE,()->{
                    if(hasShiftDown())changeFrame(StudioKeyframe.at(q,k.ms()).remove(q));
                    else animate(m.key(k,null));
                }).active=!locked && k!=null;
                z+=22;
                if(k!=null)choice(x,z,w,"ease",k.curve().ease(),v->setCurve(StudioMotion.Curve.of(v))).active=!locked;
                else label(tr("keyHint"),x,z+6,w);
                z+=22;
            }
            var curve=button(x,z,w,tr(graph?"toTracks":"motionCurve"),()->{
                if(!graph && part==3)graphKey=(int)q.sourceTime(head);
                graph=!graph;drawer=false;
                rebuildWidgets();
            });
            UiActions.style(curve,UiActions.Tone.NORMAL,UiIcons.CURVE);UiActions.iconColor(curve,UiKit.accent());
            curve.active=!locked && (i==3?currentKey()!=null:e.ms()>0 && e.style()!=StudioMotion.Style.NONE);
            if(!curve.active && !locked && i!=3)curve.setTooltip(Tooltip.create(Client.tr("studio.transitionFirst")));
            z+=23;
        }
        panelHeader(x,z,w,5,"playSettings",UiIcons.PLAY);z+=22;
        if(section!=5)return;
        var pause=button(x,z,w,tr("pauseMode")+" · "+tr("pause"+m.pause()),()->{
            var modes=StudioMotion.Pause.values();
            var labels=new ArrayList<String>();
            for(var v:modes)labels.add(tr("pause"+v)+" · "+tr("pause"+v+"Hint"));
            if(q.effect()!=null)labels.add(tr("pauseAll")+" · "+tr("pause"+m.pause()));
            choices(x,y,labels,i->{
                if(i<modes.length)animate(new StudioMotion(q.animation().in(),q.animation().out(),modes[i],m.keys()));
                else minecraft.setScreen(new UiConfirmDialog(ok->{
                    minecraft.setScreen(this);
                    if(ok)guard(()->pauseEffects(m.pause()));
                },Client.tr("studio.pauseAll"),Client.tr("studio.pauseAllHint")));
            });
        });
        pause.setTooltip(Tooltip.create(Component.literal(tr("pause"+m.pause()+"Hint"))));
        UiActions.leading(UiActions.quiet(pause,false));pause.active=!locked;z+=22;
        var cast=button(x,z,w,tr("fxAudience")+" · "+(c.audience()==null?tr("fxAll"):c.audience()),()->{graph=false;tab("audience");});
        UiActions.leading(UiActions.quiet(cast,false));cast.active=!locked;z+=22;
        var trigger=button(x,z,w,tr("startMode")+" · "+(q.pad()==null?tr("timeline"):tr("hotAction")+" "+q.pad()),()->{
            var options=new ArrayList<String>();options.add(tr("timeline"));
            for(int i=1;i<=9;i++)options.add(tr("hotAction")+" "+i);
            choices(x,y,options,i->{
                var json=Json.GSON.toJsonTree(q).getAsJsonObject();
                if(i==0)json.remove("pad");else json.addProperty("pad",i);
                replace(new Clip(Json.GSON.fromJson(json,Cue.class),c.audience()));
            });
        });
        UiActions.leading(UiActions.quiet(trigger,false));trigger.active=!locked;
    }
    private EditBox motionInput;
    private Runnable motionApply;
    private String decimal(double v){return java.math.BigDecimal.valueOf(Math.round(v*1000)/1000d).stripTrailingZeros().toPlainString();}
    private String seconds(int ms){return decimal(ms/1000d)+" "+tr("secondUnit");}
    private void curveTools(){
        button(6,deck+4,100,tr("toTracks"),()->{graph=false;rebuildWidgets();});
        button(width-126,deck+4,120,tr("fromClip"),()->{
            var q=clip().cue();
            head=section==2?q.start()+Math.max(0,q.duration()-q.transitions().out().ms()-500):q.start();
            pausedAt=-1;clock=ClientStudio.now()-head;rebuildWidgets();
        }).active=!live;
        int n=Math.max(1,(height-deck-34)/22);
        int i=0;
        if(n<StudioMotion.Ease.values().length){
            choice(6,deck+30,100,"ease",currentCurve().ease(),kind->setCurve(StudioMotion.Curve.of(kind)));
            i++;
        }
        for(var kind:StudioMotion.Ease.values()){
            if(i>=n)break;
            if(n<StudioMotion.Ease.values().length && kind==currentCurve().ease())continue;
            var b=button(6,deck+30+i++*22,100,tr("ease"+kind),()->setCurve(StudioMotion.Curve.of(kind)));
            UiActions.leading(UiActions.quiet(b,currentCurve().ease()==kind));
        }
    }
    private int plotWidth(){return width-171;}
    private int plotHeight(){return height-deck-64;}
    private int plotX(double v){return 144+(int)Math.round(v*plotWidth());}
    private int plotY(double v){return height-20-(int)Math.round(v*plotHeight());}
    private void plot(GuiGraphics g){
        var curve=currentCurve();
        int left=plotX(0),bottom=plotY(0);
        text(g,tr("motionCurve")+"  ·  "+tr("ease"+curve.ease()),116,deck+10,width-250,UiKit.text());
        for(int i=0;i<=4;i++){
            int x=plotX(i*.25),y=plotY(i*.25);
            line(g,x,plotY(1),1,plotHeight(),UiKit.border());
            line(g,left,y,plotWidth(),1,UiKit.border());
            text(g,i*25+"%",111,y-4,31,UiKit.muted());
            int duration=currentEdge().ms();
            if(section==3 && currentKey()!=null){
                int t=currentKey().ms();var q=clip().cue();
                duration=q.animation().keys().stream().filter(k->k.channel()==channel && k.ms()>t).mapToInt(StudioMotion.Key::ms).min().orElse(q.sourceLength())-t;
            }
            text(g,seconds(duration*i/4),x-8,bottom+5,35,UiKit.muted());
        }
        int last=bottom;
        for(int i=1;i<=plotWidth();i++){
            int y=plotY(Math.clamp(curve.at((double)i/plotWidth()),-.1,1.1));
            UiIcons.line(g,left+i-1,last,left+i,y,UiKit.accent());last=y;
        }
        for(int i=0;i<2;i++){
            int x=plotX(i==0?curve.x1():curve.x2()),y=plotY(i==0?curve.y1():curve.y2());
            UiIcons.line(g,plotX(i),plotY(i),x,y,UiKit.muted());
            UiKit.rounded(g,x-4,y-4,9,9,5,UiPalette.color(0xFFBD9DEE));
        }
    }
    private void motionDrag(double x,int mode){
        var q=clip().cue();var m=q.transitions();
        int elapsed=Math.clamp(time(x)-q.start(),0,q.duration());
        draftMs=switch(mode){
            case 12 -> Math.clamp(shiftedTime(x,keyGrab,m.in().ms()),0,q.duration());
            case 13 -> Math.clamp(shiftedTime(keyGrab,x,m.out().ms()),0,q.duration());
            case 14 -> Math.clamp(shiftedTime(x,keyGrab,movingFrame.ms()),
                q.sourceOffset(),q.sourceOffset()+q.duration());
            default -> elapsed+q.sourceOffset();
        };
    }
    private void editCurve(double x,double y){
        var c=currentCurve();
        double a=Math.clamp((x-144)/plotWidth(),0,1),v=Math.clamp((height-20-y)/plotHeight(),0,1);
        draftCurve=controlPoint==0?new StudioMotion.Curve(StudioMotion.Ease.CUSTOM,a,v,c.x2(),c.y2()):
            new StudioMotion.Curve(StudioMotion.Ease.CUSTOM,c.x1(),c.y1(),a,v);
    }
    private void editGate(Anchor a,Gate gate){
        var marks=new ArrayList<>(doc.anchors());
        marks.set(mark,new Anchor(a.ms(),a.name(),a.stop(),gate));
        change(doc.edit(doc.tracks(),marks));
    }
    private void gatePanel(Anchor a,int x,int y,int w){
        var g=a.gate();
        var labels=new ArrayList<String>();labels.add(tr("noGate"));
        for(var test:Condition.values())labels.add(tr("gate"+test));
        button(x,y,w,labels.get(g==null?0:g.condition().ordinal()+1),()->choices(x,y,labels,i->{
            if(i==0){editGate(a,null);return;}
            var test=Condition.values()[i-1];
            var p=minecraft.player;
            var center=test==Condition.ANY || test==Condition.ALL?
                new StudioPoint(p.level().dimension().location().toString(),p.getX(),p.getY(),p.getZ()):null;
            editGate(a,new Gate(test,test==Condition.TIMER?3000:center!=null?6:1,
                test==Condition.SCORE?"studio":test==Condition.SIGNAL?"rivet":null,center,g==null?null:g.target()));
        }));
        if(g==null){label(tr("moveFlag"),x,y+32,w);return;}
        var targets=doc.anchors().stream().filter(t->t.ms()!=a.ms()).toList();
        var options=new ArrayList<String>();options.add(tr("followTimeline"));
        for(var t:targets)options.add(StudioDesk.time(t.ms())+"  "+t.name());
        button(x,y+23,w,g.target()==null?tr("followTimeline"):tr("jumpAnchor")+"  "+StudioDesk.time(g.target()),()->
            choices(x,y,options,i->editGate(a,g.target(i==0?null:targets.get(i-1).ms()))));
        if(g.condition()==Condition.DIRECTOR)return;
        int split=(w-4)/2;
        var source=g.source()==null?null:field(x,y+58,split,"gateSource",g.source(),32);
        var amount=field(source==null?x:x+split+4,y+58,(source==null?w:split)-24,
            g.point()!=null?"radius":g.condition()==Condition.TIMER?"duration":"gateValue",""+g.value(),8);
        tool(x+w-21,y+58,"acceptEdit",UiIcons.CHECK,()->editGate(a,new Gate(g.condition(),Integer.parseInt(amount.getValue()),
            source==null?null:source.getValue(),g.point(),g.target())));
        if(g.point()!=null)button(x,y+82,w,tr("useLocation"),()->{
            var p=minecraft.player;
            editGate(a,new Gate(g.condition(),Integer.parseInt(amount.getValue()),null,new StudioPoint(
                p.level().dimension().location().toString(),p.getX(),p.getY(),p.getZ()),g.target()));
        });
    }
    private void option(int x,int y,int w,boolean[] options,int id,String on,String off){
        var b=UiActions.button(Client.tr("studio."+(options[id]?on:off)),UiActions.Tone.NORMAL,"",button->{
            options[id]=!options[id];
            button.setMessage(Client.tr("studio."+(options[id]?on:off)));
        }).bounds(x,y,w,20).build();
        addRenderableWidget(b);
    }
    private void inspect(int x,int y,int w){
        int half=(w-4)/2;
        if(command){
            var line=field(x,y,w,"command","/",StudioCommand.MAX_LINE+1);
            suggest(line,x,y+48,w);
            setInitialFocus(line);
            button(x,y+24,w,tr("insert"),()->{
                var action=Cue.action(0,200,StudioCommand.parse(line.getValue()));
                insert(new StudioMaterial(tr("command"),List.of(action)));
                command=drawer=false;rebuildWidgets();
            });return;
        }
        if(mark>=0){
            var a=doc.anchors().get(mark);
            var name=field(x,y,w,"anchor",a.name(),48);
            var start=field(x,y+36,w,"start",""+a.ms(),9);
            var mode=new Stop[]{a.stop()};
            final int idx=mark;
            button(x,y+60,w,tr("stop"+a.stop()),()->{
                mode[0]=Stop.values()[(mode[0].ordinal()+1)%3];
                var values=new ArrayList<>(doc.anchors());
                values.set(idx,new Anchor(a.ms(),a.name(),mode[0],a.gate()));
                change(doc.edit(doc.tracks(),values));
            });
            button(x,y+84,half,tr("acceptEdit"),()->{
                int ms=Integer.parseInt(start.getValue());
                var moved=doc.relocateAnchor(idx,ms);
                if(ms!=a.ms() && moved==doc)throw new IllegalArgumentException();
                var list=new ArrayList<>(moved.anchors());
                var updated=new Anchor(ms,name.getValue(),mode[0],a.gate());
                for(int n=0;n<list.size();n++)if(list.get(n).ms()==ms)list.set(n,updated);
                var next=StudioSequence.decode(moved.edit(moved.tracks(),list).json());mark=list.indexOf(updated);head=updated.ms();reveal();change(next);
            });
            button(x+half+4,y+84,half,tr("delete"),this::deleteAnchor);
            gatePanel(a,x,y+109,w);
            return;
        }
        var c=clip();
        if(c==null){
            var name=field(x,y,w,"project",doc.name(),48);
            var length=field(x,y+36,w,"totalMs",""+doc.length(),9);
            Consumer<Boolean> apply=mode->{
                int end;
                try{end=Integer.parseInt(length.getValue());}
                catch(NumberFormatException error){setFocused(length);status="clipTime";return;}
                if(end<1 || end>StudioSequence.MAX_TIME){setFocused(length);status="timeRange";return;}
                if(doc.camera()!=null && doc.camera().minimumLength()>end){
                    setFocused(length);status="camReturn";return;
                }
                if(doc.anchors().stream().anyMatch(a->a.ms()>=end) ||
                    doc.tracks().stream().flatMap(t->t.clips().stream()).anyMatch(entry->entry.cue().start()>end-entry.cue().duration())){
                    setFocused(length);status="shortProject";return;
                }
                change(new StudioSequence(2,doc.id(),doc.owner(),doc.revision(),name.getValue(),end,mode,doc.anchors(),doc.tracks(),doc.camera(),doc.organization()));
            };
            button(x,y+60,w,tr(doc.anchored()?"byAnchor":"freePlay"),()->apply.accept(!doc.anchored()))
                .setTooltip(Tooltip.create(Client.tr("studio.anchorHint")));
            button(x,y+84,w,tr("acceptEdit"),()->apply.accept(doc.anchored()));
            var t=doc.tracks().get(lane);
            if(y+162< (drawer?height:deck)){
                var trackName=field(x,y+120,w,"lane",t.name(),48);
                addRenderableWidget(UiActions.tool(Client.tr("studio.removeLane"),UiIcons.DELETE,x+w-21,y+144,()->deleteTrack(lane))).active=!t.locked();
                button(x,y+144,w-24,tr("rename"),()->{
                    var tracks=new ArrayList<>(doc.tracks());
                    tracks.set(lane,new Track(trackName.getValue(),t.locked(),t.muted(),t.clips()));
                    change(doc.edit(tracks,doc.anchors()));
                });
            }
            return;
        }
        var item=c.cue();boolean locked=doc.tracks().get(lane).locked();
        if(item.command()==null && item.kind()!=Kind.FADE && !basic){
            motionPanel(x,y,w,c);return;
        }
        var start=field(x,y,half,"start",""+item.start(),9);
        var duration=field(x+half+4,y,w-half-4,"duration",""+item.duration(),9);
        int row=y+36;
        EditBox text=item.command()!=null?field(x,row,w,"command","/"+item.command().line(),StudioCommand.MAX_LINE+1):
            null;
        if(item.kind()==Kind.TITLE){
            button(x,row,w,tr("editText"),()->editText(c)).active=!locked;
            row+=24;
        }
        if(text!=null)row+=24;
        var fade=StudioFade.read(item);
        var fields=new ArrayList<EditBox>();
        if(fade!=null){
            fields.add(field(x,row,half,"color",String.format("%06X",fade.color()),6));
            fields.add(field(x+half+4,row,half,"fadeLevel",""+fade.opacity(),3));
            fields.add(field(x,row+36,half,"fadeInMs",""+fade.inMs(),9));
            fields.add(field(x+half+4,row+36,half,"fadeOutMs",""+fade.outMs(),9));
            row+=60;
        }
        var mixer=item.mixer();
        boolean[] sound={mixer.repeat(),mixer.speech(),mixer.origin()!=null};
        if(item.sound()!=null){
            var settings=mixer.settings();
            int third=(w-8)/3;
            fields.add(field(x,row,third,"volume",""+mixer.gain(),3));
            fields.add(field(x+third+4,row,third,"audioSpeed",""+settings.speed(),3));
            fields.add(field(x+2*(third+4),row,third,"audioDuck",""+settings.duck(),3));
            fields.add(field(x,row+36,w,"caption",mixer.caption(),160));
            option(x,row+60,half,sound,0,"loopOn","loopOff");
            option(x+half+4,row+60,half,sound,1,"speech","music");
            option(x,row+94,half,sound,2,"audioPoint","audioListener");
            fields.add(field(x+half+4,row+96,half,"audioRadius",""+settings.radius(),3));
            var p=mixer.origin();
            var pos=minecraft.player.position();
            fields.add(field(x,row+132,third,"axisx",decimal(p==null?pos.x:p.x()),14));
            fields.add(field(x+third+4,row+132,third,"axisy",decimal(p==null?pos.y:p.y()),14));
            fields.add(field(x+2*(third+4),row+132,third,"axisz",decimal(p==null?pos.z:p.z()),14));
            row+=156;
        }
        var effect=item.effect();
        var numbers=new ArrayList<EditBox>();
        if(effect!=null){
            var t=effect.placement();var p=effect.anchor();
            if(p!=null){
                double[] values={p.x(),p.y(),p.z(),t.width(),t.height(),t.roll(),t.yaw(),t.pitch()};
                String[] keys={"x","y","z","width","height","roll","yaw","pitch"};
                int third=(w-8)/3;
                for(int i=0;i<8;i++){
                    numbers.add(field(x+(i%3)*(third+4),row+36*(i/3),third,"axis"+keys[i],
                        String.valueOf(Math.round(values[i]*100)/100d),14));
                }
                row+=96;
            }else{
                numbers.add(field(x,row,w,"fxSize",""+effect.size(),3));row+=24;
            }
        }
        if(item.command()==null){
            String audience=tr("fxAudience")+" · "+(c.audience()==null?tr("fxAll"):c.audience());
            button(x,row,w,audience,()->tab("audience")).active=!locked;
            row+=24;
        }
        primary(button(x,row,half,tr("acceptEdit"),()->{
            int from,ms;
            try{from=Integer.parseInt(start.getValue());}
            catch(NumberFormatException e){setFocused(start);status="clipTime";return;}
            try{ms=Integer.parseInt(duration.getValue());}
            catch(NumberFormatException e){setFocused(duration);status="clipTime";return;}
            if(ms<1){setFocused(duration);status="clipLength";return;}
            if(from<0 || from>doc.length()-ms){setFocused(from<0?start:duration);status="clipOutside";return;}
            for(var other:doc.tracks().get(lane).clips()){
                var q=other.cue();
                if(!q.id().equals(item.id()) && q.start()<from+ms && q.start()+q.duration()>from){
                    setFocused(start);status="overlap";return;
                }
            }
            var resized=c.resize(from,ms,false).cue();
            var json=Json.GSON.toJsonTree(resized).getAsJsonObject();
            if(fade!=null){
                var transition=new StudioFade(Integer.parseInt(fields.get(0).getValue(),16),Integer.parseInt(fields.get(1).getValue()),
                    Integer.parseInt(fields.get(2).getValue()),Integer.parseInt(fields.get(3).getValue()));
                if(!transition.equals(fade)){
                    if(resized.motion()==null)json.remove("source");
                    json.add("keys",Json.GSON.toJsonTree(transition.fit(ms).keys(resized.motion()==null?ms:resized.sourceLength())));
                }
            }
            if(item.command()!=null)json.add("command",Json.GSON.toJsonTree(StudioCommand.parse(text.getValue())));
            if(item.sound()!=null){
                var dimension=mixer.origin()==null?minecraft.level.dimension().location().toString():mixer.origin().dimension();
                var point=sound[2]?new StudioPoint(dimension,Double.parseDouble(fields.get(5).getValue()),
                    Double.parseDouble(fields.get(6).getValue()),Double.parseDouble(fields.get(7).getValue())):null;
                var playback=new StudioMix.Playback(Integer.parseInt(fields.get(1).getValue()),
                    Integer.parseInt(fields.get(4).getValue()),Integer.parseInt(fields.get(2).getValue()));
                json.add("mix",Json.GSON.toJsonTree(new StudioMix(Integer.parseInt(fields.get(0).getValue()),
                    sound[0],sound[1],fields.get(3).getValue(),point,playback.equals(StudioMix.DEFAULT.settings())?null:playback)));
            }
            if(effect!=null){
                var fx=json.getAsJsonObject("effect");
                if(numbers.size()==1)fx.addProperty("size",Integer.parseInt(numbers.getFirst().getValue()));
                else{
                    double[] v=numbers.stream().mapToDouble(box->Double.parseDouble(box.getValue())).toArray();
                    fx.add("anchor",Json.GSON.toJsonTree(new StudioPoint(effect.anchor().dimension(),v[0],v[1],v[2])));
                    fx.add("transform",Json.GSON.toJsonTree(new StudioEffect.Transform(v[3],v[4],v[6],v[7],v[5])));
                }
            }
            replace(new Clip(Json.GSON.fromJson(json,Cue.class),c.audience()));
        }));
        button(x+half+4,row,half,tr("delete"),()->replace(null)).active=!locked;
        if(effect!=null){
            boolean world=effect.anchor()!=null;
            if(!effect.model() && !effect.type().screenOnly())button(x,row+24,w,tr(world?"toScreen":"toWorld"),()->updateEffect(world?
                new StudioEffect(effect.type(),effect.binding()!=null && effect.binding().file()!=null && effect.binding().file().video()?100:effect.size(),null,effect.audience(),null,effect.shape(),effect.binding()):placed(effect)))
                .setTooltip(Tooltip.create(Client.tr("studio.placeHint")));
        }
        if(item.command()!=null && !locked)suggest(text,x,row+24,w);
        if(locked)status="lockedTrack";
    }
    private int movingTrack;
    private int trackAt(double x,double y){
        if(x<0 || x>=width || y<lanes || y>=height)return -1;
        int row=(int)(y-lanes)/24;
        return row<rows && first+row<doc.tracks().size()?first+row:-1;
    }
    private Track selectedTrack;
    private void deleteTrack(int index){
        var t=doc.tracks().get(index);
        if(t.locked()){status="lockedTrack";return;}
        Runnable remove=()->{
            lane=Math.min(index,Math.max(0,doc.tracks().size()-2));
            mark=-1;selected=null;change(doc.removeTrack(index));
        };
        if(t.clips().isEmpty()){remove.run();return;}
        minecraft.setScreen(new UiConfirmDialog(ok->{
            minecraft.setScreen(this);
            if(ok)guard(remove);
        },Client.tr("studio.removeLane"),Component.literal(t.name()+" · "+tr("clipCount")+" "+t.clips().size())));
    }
    private void toggleTrack(int i,boolean lock){
        var items=new ArrayList<>(doc.tracks());var t=items.get(i);
        items.set(i,new Track(t.name(),lock?!t.locked():t.locked(),lock?t.muted():!t.muted(),t.clips()));
        change(doc.edit(items,doc.anchors()));
    }
    @Override protected void init(){
        if(StudioWorldEdit.owns(this) && minecraft.screen!=this)return;
        if(doc==null){
            load(fresh());
            String server=minecraft.getCurrentServer()!=null?"server:"+minecraft.getCurrentServer().ip:
                "local:"+(minecraft.getSingleplayerServer()==null?minecraft.level.dimension().location():minecraft.getSingleplayerServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).toAbsolutePath().normalize());
            drafts=new StudioDrafts(minecraft.gameDirectory.toPath(),server,minecraft.player.getUUID());
            preferences(true);draftIO(null,null,true);
        }
        if(audienceScreen)return;
        if(solo>=doc.tracks().size())solo=-1;
        if(solo>=0)soloIds=doc.tracks().get(solo).clips().stream().map(c->c.cue().id()).collect(java.util.stream.Collectors.toSet());
        if(selected==null || !multi.contains(selected))multi.clear();
        if(!multi.isEmpty())multi.retainAll(selection().stream().map(Cue::id).toList());
        if(!drawer)basic=false;
        if(clip()==null || !Objects.equals(inspected,selected) || drawer || popup() || hidden || section==3 && currentKey()==null)graph=false;
        motionInput=null;motionApply=null;addParameterKey=null;draftCurve=null;
        commandField=null;choices.clear();suggestions=List.of();labels.clear();entries.clear();held=null;search=null;carrying=false;drag=0;ghost=null;guide=dragTime=-1;invalidDrop=false;placement=null;motionDraft=null;draftEffect=null;
        rail=hidden?0:Math.clamp(leftSize==0?width*23/100:leftSize,108,Math.max(108,Math.min(260,width/3+8)));
        deck=height-Math.clamp(deckSize==0?height/3:deckSize,116,Math.max(116,height-175));
        properties=!UiWorkspace.fit(width,height).compact() && width>=580 && deck>=320 && !hidden?Math.clamp(rightSize==0?width/4:rightSize,154,Math.max(154,width-rail-230)):0;
        lanes=deck+88;rows=Math.max(1,(height-lanes-4)/24);
        first=Math.clamp(first,0,Math.max(0,doc.tracks().size()-rows));
        offset=Math.clamp(offset,0,doc.length()-span());
        if(popup()){panel();return;}
        if(drawer){
            int w=Math.min(248,width-20);
            button(width-31,5,24,"×",()->{drawer=command=false;rebuildWidgets();});
            inspect(width-w+10,43,w-20);return;
        }
        if(!hidden)materials();
        if(properties>0)inspect(width-properties+8,68,properties-16);
        boolean narrow=width<500;
        if(narrow)addRenderableWidget(UiActions.tool(Client.tr("server.menu"),UiIcons.HOME,6,5,this::exitToMenu));
        else button(6,5,106,Client.text("server.menu"),this::exitToMenu);
        var projectsButton=button(narrow?30:116,5,narrow?60:76,tr("library"),()->{
            hidden=false;leave(()->{archived=false;projects=new StudioStore.Entry[0];tab("list");});
        });
        UiActions.quiet(projectsButton,false);
        int action=width-(narrow?196:252);
        if(action>=114)tool(action-23,5,"diagnostics",UiIcons.TARGET,()->minecraft.setScreen(new StudioReport(this,output,head)));
        if(narrow)addRenderableWidget(UiActions.tool(Client.tr("studio.save"),UiIcons.SAVE,action,5,()->flush(()->{})));
        else button(action,5,76,tr("save"),()->flush(()->{}));
        var preview=button(width-172,5,82,tr(live?"publishEdit":"onlyMe"),()->{
            if(live)flush(()->request("apply",null));
            else walk();
        });
        String restriction=live?applyReason():"";
        preview.active=live?restriction.isEmpty():ClientStudio.canPreview();
        preview.setTooltip(Tooltip.create(Client.tr(live?(restriction.isEmpty()?"studio.updateHint":"studio."+restriction):preview.active?"studio.spaceHint":"studio.previewDenied")));
        var console=button(width-86,5,80,tr(live?"stop":"showTo"),()->{
            if(live)StudioConsole.confirmStop();else {hidden=false;tab("cast");}
        });
        console.active=live || ServerMenuClient.may("rivet.studio.direct");
        console.setTooltip(Tooltip.create(Client.tr(live?"studio.stop":console.active?"studio.launchHint":"studio.launchDenied")));
        UiActions.style(console,live?UiActions.Tone.DANGER:UiActions.Tone.PRIMARY,"");
        int a=rail+6,end=width-properties-6;
        addRenderableWidget(UiActions.tool(Client.tr(hidden?"studio.showPanels":"studio.hidePanels"),
            hidden?UiIcons.EYE_OFF:UiIcons.EYE,end-20,34,()->{hidden=!hidden;rebuildWidgets();}));
        if(!live && end-a>=202){
            String name=previewViewer==null?tr("allLayers"):online().getOrDefault(previewViewer,tr("myself"));
            var view=button(a,34,Math.min(end-a-57,115),name,()->viewerMenu(a,55));
            UiActions.leading(UiActions.quiet(UiActions.style(view,UiActions.Tone.NORMAL,UiIcons.EYE),previewViewer!=null));
            view.setTooltip(Tooltip.create(Client.tr("studio.fromView")));
            if(worldSelection() && end-a>=232)worldTools(a+118,end-46);
            UiActions.quiet(tool(end-44,34,"thirds",UiIcons.TARGET,()->{thirds=!thirds;rebuildWidgets();}),thirds);
        }
        int mid=(a+end)/2,y=deck-26;
        tool(mid-39,y,"prevAnchor",UiIcons.PREV,()->transport("previous"));
        boolean play=live?paused:clock<0;
        var toggle=tool(mid-10,y,play?"transport":"pause",play?UiIcons.PLAY:UiIcons.PAUSE,()->transport(play?"resume":"pause"));
        UiActions.iconColor(toggle,UiKit.text());
        toggle.setTooltip(Tooltip.create(Client.tr(live?"studio.livePlay":"studio.localPlay")));
        tool(mid+19,y,"nextAnchor",UiIcons.NEXT,()->transport("next"));
        if(end-a>145)UiActions.quiet(tool(end-22,y,"loopPlay",UiIcons.REFRESH,()->{repeat=!repeat;rebuildWidgets();}),repeat);
        if(graph){curveTools();return;}
        if(rail>0 && !doc.anchors().isEmpty()){
            var menu=button(5,deck+31,rail-10,tr("anchorList"),()->{
                var anchors=doc.anchors();
                var labels=anchors.stream().map(anchor->StudioDesk.time(anchor.ms())+"   "+anchor.name()).toList();
                choices(5,deck+30,labels,i->{
                    if(!doc.anchors().equals(anchors))return;
                    mark=i;selected=null;drawer=properties==0;seek(anchors.get(i).ms());
                });
            });
            UiActions.leading(UiActions.quiet(UiActions.style(menu,UiActions.Tone.NORMAL,UiIcons.DOWN),false));
            menu.active=!live;
        }
        int x=5;
        var plus=button(x,deck+4,88,tr("lane"),()->{
            var tracks=new ArrayList<>(doc.tracks());tracks.add(track(tracks.size()+1));
            var next=StudioSequence.decode(doc.edit(tracks,doc.anchors()).json());
            lane=tracks.size()-1;first=Math.max(0,lane-rows+1);selected=null;mark=-1;change(next);
        });
        UiActions.style(plus,UiActions.Tone.NORMAL,UiIcons.PLUS);x+=91;
        if(properties==0){tool(x,deck+4,"properties",UiIcons.BRUSH,()->{drawer=true;rebuildWidgets();});x+=23;}
        if(width>=500){
            tool(x,deck+4,"undo",UiIcons.UNDO,()->history(false)).active=!undo.isEmpty();x+=23;
            tool(x,deck+4,"redo",UiIcons.REDO,()->history(true)).active=!redo.isEmpty();x+=25;
        }
        tool(x,deck+4,"split",UiIcons.CUT,this::split).setTooltip(Tooltip.create(Client.tr("studio.splitHint")));x+=23;
        if(width>=500){
            tool(x,deck+4,"duplicateClip",UiIcons.DIMENSION,()->{
                var c=clip();if(c!=null)paste(c,c.cue().start()+c.cue().duration());
            }).active=clip()!=null;x+=23;
            tool(x,deck+4,"delete",UiIcons.DELETE,this::erase);x+=25;
        }
        UiActions.quiet(tool(x,deck+4,"magnet",UiIcons.MAGNET,()->{snapping=!snapping;rebuildWidgets();}),snapping);x+=23;
        if(width>=500){
            UiActions.quiet(UiActions.style(button(x,deck+4,72,"+ "+tr("anchor"),this::anchor),UiActions.Tone.NORMAL,UiIcons.FLAG),false);x+=75;
        }else{tool(x,deck+4,"anchor",UiIcons.FLAG,this::anchor);x+=23;}
        tool(x,deck+4,"setKey",UiIcons.KEY,this::keyAtHead).active=clip()!=null && clip().cue().command()==null && clip().cue().kind()!=Kind.FADE;x+=23;
        if(width>=590)UiActions.quiet(button(x,deck+4,68,tr("groups"),()->tab("groups")),false);
        else tool(x,deck+4,"groups",UiIcons.TARGET,()->tab("groups"));
        if(width>=560)tool(width-79,deck+4,"fitTimeline",UiIcons.REFRESH,()->{zoom=1;offset=0;rebuildWidgets();}).active=zoom>1;
        button(width-54,deck+4,22,"−",()->{zoom/=2;reveal();rebuildWidgets();}).active=zoom>1;
        button(width-28,deck+4,22,"+",()->{zoom*=2;reveal();rebuildWidgets();}).active=zoom<maxZoom();
        if(rail>0 && ServerMenuClient.may("rivet.studio.cameras"))
            tool(rail-26,deck+64,"camCreate",UiIcons.PLUS,this::openCamera);
        for(int i=first;i<Math.min(doc.tracks().size(),first+rows);i++){
            int index=i,yy=lanes+24*(i-first);var t=doc.tracks().get(i);
            if(rail>0){
                String trackLabel=rail<145 && t.name().startsWith(tr("lane")+" ")?"#"+t.name().substring(tr("lane").length()+1):t.name();
                UiActions.leading(UiActions.quiet(button(UiDragHandle.WIDTH,yy,rail-72,trackLabel,()->{
                    lane=index;selectedTrack=doc.tracks().get(index);selected=null;mark=-1;drawer=properties==0;rebuildWidgets();
                }),index==lane));
                addRenderableWidget(UiActions.tool(Client.tr(t.muted()?"studio.enableAction":"studio.disableAction"),
                    t.muted()?UiIcons.EYE_OFF:UiIcons.EYE,rail-46,yy,()->toggleTrack(index,false)));
                var pin=addRenderableWidget(UiActions.tool(Client.tr(t.locked()?"studio.unlock":"studio.lock"),
                    t.locked()?UiIcons.LOCK:UiIcons.UNLOCK,rail-23,yy,()->toggleTrack(index,true)));
                UiActions.quiet(pin,t.locked());
                UiActions.iconColor(pin,t.locked()?UiKit.accent():UiKit.muted());
            }
        }
    }
    private void text(GuiGraphics g,String value,int x,int y,int w,int color){
        if(w>6)Ui.text(g,font,UiKit.fit(font,value,w),x,y,color,false);
    }
    private void line(GuiGraphics g,int x,int y,int w,int h,int color){UiKit.surface(g,x,y,w,h,color);}
    @Override public void renderBackground(GuiGraphics g,int mx,int my,float delta){
        var issue=monitor.issue(monitorPose());
        if(audienceScreen){
            if(issue.isEmpty())StudioFrame.compose(g,preview(),head,0,0,pausedTime(),0,0,width,height);
            else{g.fill(0,0,width,height,UiKit.surface());g.drawCenteredString(font,Client.tr("studio."+issue),width/2,height/2,UiKit.text());}
            if(!running() || head<1800)g.drawCenteredString(font,Client.tr("studio.rehearsalKeys"),width/2,height-18,UiKit.text());
            return;
        }
        int panel=UiKit.surface(UiKit.Surface.PANEL),canvas=UiKit.surface(UiKit.Surface.CANVAS);
        int right=width-properties;
        var run=ClientStudio.active();
        int t=live && run!=null?(int)ClientStudio.position(run):head;
        var frame=area();
        boolean sampleWorld=sample!=null && issue.isEmpty() && (sample.camera()!=null || sample.cues().stream().anyMatch(
            cue->cue.effect()!=null && cue.effect().type().screenOnly()));
        if(deck>90 && right>rail){
            if(issue.isEmpty()){
                if(sampleWorld)StudioFrame.compose(g,sample,samplePosition(),0,0,0,0,0,width,height);
                else StudioFrame.compose(g,live && run!=null?run.scene():preview(),t,live && run!=null?run.pad():0,
                    live && run!=null?ClientStudio.padTime(run):0,live && run!=null?ClientStudio.paused(run):pausedTime(),0,0,width,height);
                monitor.present(g,frame);
                if(clock<0){
                    var box=overlayBox();
                    if(box!=null)box.draw(g,mx,my,drag==20 && grip==StudioOverlayBox.Grip.MOVE && !hasAltDown());
                }
                line(g,rail,58,frame.x()-rail,deck-90,canvas);
                line(g,frame.x()+frame.w(),58,right-frame.x()-frame.w(),deck-90,canvas);
                line(g,frame.x(),58,frame.w(),frame.y()-58,canvas);
                line(g,frame.x(),frame.y()+frame.h(),frame.w(),deck-32-frame.y()-frame.h(),canvas);
            }else{
                line(g,rail,58,right-rail,deck-90,canvas);
                text(g,tr(issue),rail+8,(deck+26)/2,right-rail-16,UiKit.muted());
            }
        }
        line(g,0,0,width,30,panel);line(g,0,30,rail,deck-30,panel);line(g,right,30,properties,deck-30,panel);
        line(g,rail,30,right-rail,28,canvas);line(g,rail,deck-32,right-rail,32,canvas);
        if(sample!=null)drawSample(g,frame,sampleWorld);
        if(uploading!=null){
            int span=Math.max(1,right-rail);
            line(g,rail,deck-3,(int)((long)span*sent/uploading.size()),3,UiKit.accent());
        }
        if(thirds && !live)for(int i=1;i<=2;i++){
            line(g,frame.x()+frame.w()*i/3,frame.y(),1,frame.h(),0x55ffffff);
            line(g,frame.x(),frame.y()+frame.h()*i/3,frame.w(),1,0x55ffffff);
        }
        line(g,0,deck,width,height-deck,canvas);line(g,0,deck,width,28,panel);line(g,0,deck+28,rail,height-deck-28,panel);
        line(g,0,29,width,1,UiKit.border());line(g,0,deck,width,1,UiKit.border());
        line(g,rail,30,1,deck-30,UiKit.border());line(g,right-1,30,1,deck-30,UiKit.border());
        int tx=width<500?96:198;
        text(g,doc.name(),tx,11,width-tx-(width<500?196:258),UiKit.text());
        boolean bottomClock=!live && right-rail>=214;
        int available=bottomClock?(right-rail)/2-52:right-rail-38;
        String timer=StudioDesk.time(t),total=StudioDesk.time(doc.length());
        String current=live && run!=null?tr("liveBadge")+" · "+ClientStudio.audienceLabel()+" · "+timer+
            "   v"+run.revision()+" / "+tr("liveDraft")+" v"+doc.revision()+(dirty?" *":""):timer;
        int timerY=bottomClock?deck-20:40;
        text(g,current,rail+10,timerY,available,UiKit.accent());
        if(font.width(current+" / "+total)<=available)
            text(g," / "+total,rail+10+font.width(current),timerY,available-font.width(current),UiKit.muted());
        if(drag==20){
            if(motionDraft!=null && grip!=StudioOverlayBox.Grip.MOVE)
                text(g,decimal(motionDraft.value(grip.channel(),gestureTime))+(grip==StudioOverlayBox.Grip.ROTATE?"°":" %"),width-125,deck+10,65,UiKit.accent());
        }else if(drag>=12){
            text(g,seconds(draftMs),width-125,deck+10,65,UiKit.accent());
        }else if(dragTime>=0 || invalidDrop){
            text(g,invalidDrop?tr("blockedDrop"):StudioDesk.time(dragTime),width-173,deck+10,114,UiKit.accent());
        }else if(live && !ClientStudio.commands.isEmpty()){
            text(g,ClientStudio.commands,width-180,deck+10,99,UiKit.accent());
        }else if(!status.isBlank()){
            if(width>=560){
                text(g,tr(status),width-180,deck+10,99,UiKit.accent());
                if(mx>=width-180 && mx<width-81 && my>=deck && my<deck+28 && !popup())setTooltipForNextRenderPass(Component.literal(tr(status)));
            }
            else if(!Set.of("saved","unsaved").contains(status)){
                line(g,rail+2,30,right-rail-28,27,canvas);text(g,tr(status),rail+8,40,right-rail-36,UiKit.accent());
            }
        }
        if(properties>0 && clip()!=null){
            var q=clip().cue();
            line(g,right,30,properties,29,UiTheme.mix(panel,clipColor(q),.13f));
            line(g,right,30,3,29,clipColor(q));
            UiIcons.draw(g,q.pad()!=null?UiIcons.FLAG:UiIcons.STAR,right+8,38,clipColor(q));
            text(g,seconds(q.start())+"  +  "+seconds(q.duration()),right+26,48,properties-38,UiKit.muted());
        }
        if(properties>0)text(g,clip()!=null?title(clip().cue()):tr(mark>=0?"anchor":"properties"),right+(clip()==null?10:26),clip()==null?41:36,properties-34,UiKit.text());
        if(graph){
            plot(g);drawBrowser(g,mx,my);labels.forEach(label->label.accept(g));return;
        }
        if(rail>0 && doc.anchors().isEmpty())text(g,tr("timeline"),9,deck+36,rail-14,UiKit.muted());
        int scale=timelineWidth();
        int step=1;
        while(step* (long)scale<54L*span())step*=step==1 || step==10 || step==100 || step==1000 || step==10000 || step==100000?5:2;
        for(int ms=offset+(step-offset%step)%step;ms<offset+span();ms+=step){
            int x=pixel(ms);
            text(g,StudioDesk.tickLabel(ms,step),x+2,deck+35,width-x-6,UiKit.muted());
            line(g,x,lanes-6,1,height-lanes,UiKit.border());
        }
        var view=ghost==null?doc:ghost;
        for(int i=first;i<first+rows;i++){
            int y=lanes+24*(i-first);
            line(g,rail+6,y,scale,21,UiKit.surface(UiKit.Surface.INPUT));
            if(i>=view.tracks().size())continue;
            var track=view.tracks().get(i);
            if(rail>0){
                if(!track.clips().isEmpty())line(g,rail-3,y+1,3,18,track.muted()?UiKit.muted():clipColor(track.clips().getFirst().cue()));
                if(solo==i)line(g,0,y,2,20,UiKit.accent());
                UiDragHandle.draw(g,0,y-1,drag==10 && movingTrack==i);
                if(!popup() && !drawer && mx<UiDragHandle.WIDTH && trackAt(mx,my)==i)
                    setTooltipForNextRenderPass(Client.tr(track.locked()?"studio.lockedTrack":"studio.layerHint"));
            }
            for(var c:track.visible(offset,offset+span())){
                var q=c.cue();int x=Math.max(rail+6,pixel(q.start())),end=Math.min(width-8,Math.max(pixel(q.start())+5,pixel(q.start()+q.duration())));
                if(end<=x)continue;
                int color=track.muted() || solo>=0 && solo!=i?UiKit.muted():clipColor(q);
                boolean active=q.id().equals(selected);
                clipSurface(g,x,y,end,color,active);
                if(q.sound()!=null){
                    var pcm=StudioTextures.samples(q.sound());
                    if(pcm!=null)for(int px=x+3;px<end-2;px+=2){
                        int peak=pcm.normalizedPeak((int)Math.max(0,q.mixer().sampleTime(q.sourceTime(time(px)))));
                        line(g,px,y+10-peak,1,peak*2+1,UiTheme.mix(UiKit.surface(),color,.64f));
                    }
                }
                if(active || multi.contains(q.id()))clipOutline(g,x,y,end);
                if(active && q.command()==null && (q.kind()!=Kind.FADE || q.motion()==null && StudioFade.read(q)!=null)){
                    var m=q.transitions();
                    int in=drag==12?draftMs:m.in().ms(),out=drag==13?draftMs:m.out().ms();
                    if(drag==12)out=Math.min(out,q.duration()-in);
                    if(drag==13)in=Math.min(in,q.duration()-out);
                    for(int side=0;side<2;side++){
                        if(in==0 && out==0 && q.kind()!=Kind.FADE)continue;
                        int start=pixel(q.start()+(side==0?0:q.duration()));
                        int pos=edgePixel(q,side==1,in,out);
                        if(pos<x || pos>end)continue;
                        UiIcons.line(g,Math.clamp(start,x,end),y+17,pos,y+2,UiTheme.mix(color,UiKit.text(),.35f));
                        UiKit.rounded(g,pos-2,y,5,4,1,UiKit.text());
                    }
                }
                for(int sourceMs:StudioKeyframe.times(q)){
                    boolean moving=active && drag==14 && sourceMs==movingFrame.ms();
                    int px=keyPixel(q,moving?draftMs:sourceMs);
                    if(px<0)continue;
                    boolean chosen=active && head==q.start()+sourceMs-q.sourceOffset();
                    int radius=chosen?3:2;
                    for(int d=-radius;d<=radius;d++)line(g,px-radius+Math.abs(d),y+16+d,2*radius+1-2*Math.abs(d),1,
                        chosen?UiKit.accent():UiKit.text());
                }
                if(q.pad()!=null)UiIcons.draw(g,UiIcons.FLAG,x+2,y+4,UiKit.accent());
                if(q.effect()!=null && end-x>38){
                    String symbol=switch(q.animation().pause()){case LOOP->UiIcons.REFRESH;case CONTINUE->UiIcons.PLAY;case FREEZE->UiIcons.PAUSE;};
                    UiIcons.draw(g,symbol,end-16,y+3,UiKit.text());
                    if(!popup() && !drawer && mx>=end-16 && mx<end && my>=y && my<y+20)
                        setTooltipForNextRenderPass(Component.literal(tr("pause"+q.animation().pause()+"Hint")));
                    end-=15;
                }
                text(g,title(q),x+(q.pad()==null?7:16),y+5,end-x-(q.pad()==null?12:19),UiKit.text());
                if(q.keys()!=null)for(var key:q.keys()){
                    int k=pixel(q.start()+key.ms()-q.sourceOffset());
                    if(k>=x && k<=end-3)line(g,k,y+16,3,3,color);
                }
            }
        }
        if(drag==15)UiKit.ring(g,Math.min(boxX,mx),Math.min(boxY,my),Math.abs(mx-boxX),Math.abs(my-boxY),1,UiKit.accent());
        if(drag==10){
            int dest=trackAt(mx,my);
            if(dest>=0 && dest!=movingTrack)
                line(g,0,lanes+(dest-first)*24+(dest>movingTrack?21:-2),width,2,UiKit.accent());
        }
        {
            int cy=deck+64;
            boolean editable=ServerMenuClient.may("rivet.studio.cameras");
            int color=UiPalette.color(0xFF72C7DC);
            line(g,rail+6,cy,scale,21,UiKit.surface(UiKit.Surface.INPUT));
            if(rail>0){
                text(g,tr("camera"),8,cy+5,rail-36,UiKit.text());
                line(g,rail-3,cy+1,3,18,color);
            }
            int index=0;
            if(doc.camera()==null && editable)
                text(g,tr("camEmpty"),rail+16,cy+5,width-rail-30,UiKit.muted());
            if(doc.camera()!=null)for(var clip:doc.camera().intervals(doc.length())){
                index++;
                var keys=doc.camera().keys(clip);
                boolean active=selected==null && mark<0 && (drag==18?clip.equals(cameraClip):
                    drag==17?keys.contains(cameraKey):clip.contains(head) || head==clip.end());
                int shift=drag==18 && clip.equals(cameraClip)?draftMs-time(cameraGrab):0;
                int startMs=clip.start()+shift,endMs=clip.end()+shift;
                if(drag==17 && keys.contains(cameraKey)){
                    if(keys.getFirst().equals(cameraKey))startMs=draftMs;
                    if(keys.getLast().equals(cameraKey))endMs=draftMs+clip.back();
                }
                int left=Math.max(rail+6,pixel(startMs)),rightEdge=Math.min(width-8,Math.max(pixel(startMs)+5,pixel(endMs)));
                if(rightEdge<=left)continue;
                clipSurface(g,left,cy,rightEdge,color,active);
                if(active)clipOutline(g,left,cy,rightEdge);
                if(rightEdge-left>18)text(g,tr("camera")+" "+index,left+7,cy+5,rightEdge-left-12,UiKit.text());
                var shown=drag==17?keys:doc.camera().visible(clip,(long)offset-shift,(long)offset+span()-shift);
                for(var k:shown){
                    int ms=drag==17 && k.equals(cameraKey)?draftMs:k.ms()+shift;
                    int px=cameraKeyPixel(pixel(ms),left,rightEdge);
                    if(px<0)continue;
                    for(int d=-2;d<=2;d++)line(g,px-2+Math.abs(d),cy+16+d,5-2*Math.abs(d),1,active?UiKit.text():color);
                }
            }
            if(!popup() && !drawer && mx>=rail+6 && my>=cy && my<lanes)setTooltipForNextRenderPass(Component.literal(
                !editable?tr("camDenied"):drag==17?StudioDesk.time(draftMs):tr(doc.camera()==null?"camModeHint":"camHint")));
        }
        var marks=drag==8?doc.relocateAnchor(mark,anchorTime):doc;
        int hover=anchorAt(mx,my);
        for(var a:marks.anchors()){
            int x=pixel(a.ms());
            if(x<rail+6 || x>width-8)continue;
            boolean hot=drag==8?a.ms()==anchorTime:
                mark>=0 && doc.anchors().get(mark).ms()==a.ms() || hover>=0 && doc.anchors().get(hover).ms()==a.ms();
            int color=hot?UiKit.text():UiKit.accent();
            int space=Math.min(width-x-15,pixel(marks.next(a.ms(),false))-17-x);
            String name=drag==8 && hot?StudioDesk.time(anchorTime):a.name();
            if(hot)line(g,x-2,deck+47,Math.min(width-x,16+Math.min(font.width(name),Math.max(0,space))),15,
                UiTheme.mix(UiKit.surface(),UiKit.accent(),.27f));
            line(g,x,deck+58,1,6,UiKit.accent());
            UiIcons.draw(g,UiIcons.FLAG,x-2,deck+48,color);
            if(space>font.width("…")+7)text(g,name,x+12,deck+50,space,color);
            if(hot && drag==0 && hover>=0 && doc.anchors().get(hover).ms()==a.ms() && !popup() && !drawer)
                setTooltipForNextRenderPass(Component.literal(StudioDesk.time(a.ms())+" · "+name));
        }
        if(doc.tracks().stream().allMatch(track->track.clips().isEmpty()) && !carrying)
            text(g,tr("emptyTimeline"),rail+16,lanes+6,width-rail-30,UiKit.muted());
        if(zoom>1){
            int length=Math.max(5,scale/zoom);
            line(g,rail+6,height-4,scale,3,UiKit.border());
            line(g,rail+6+(int)((long)offset*(scale-length)/(doc.length()-span())),height-4,length,3,UiKit.accent());
        }
        if(guide>=0 && pixel(guide)>=rail && pixel(guide)<width-6)
            line(g,pixel(guide),deck+29,2,height-deck-34,UiKit.accent());
        if(invalidDrop && my>=lanes && my<height)
            UiKit.ring(g,rail+6,lanes+(my-lanes)/24*24,scale,21,3,UiKit.accent());
        if(live && paused && head!=t){
            int draft=pixel(head);
            if(draft>=rail+6 && draft<=width-8)line(g,draft,lanes-5,1,height-lanes,UiKit.accent());
        }
        int x=pixel(t);
        if(x>=rail+6 && x<=width-8){
            line(g,x-2,deck+32,4,height-deck-32,UiKit.surface());
            line(g,x-1,deck+32,2,height-deck-32,UiKit.accent());
            UiKit.rounded(g,x-5,deck+28,11,8,2,UiKit.surface());
            UiKit.rounded(g,x-4,deck+29,9,6,2,UiKit.text());
        }
        drawBrowser(g,mx,my);
        if(popup()){
            var d=UiDialog.fit(width,height,354,320);
            UiDialog.surface(g,d.frame().x(),d.frame().y(),d.frame().width(),d.frame().height());
            if(!status.isBlank() && !Set.of("saved","unsaved","saving").contains(status)){
                text(g,tr(status),d.body().x()+112,d.header().y()+6,d.body().width()-142,UiKit.accent());
                if(my>=d.header().y() && my<=d.header().bottom())setTooltipForNextRenderPass(Component.literal(tr(status)));
            }
        }
        if(drawer){
            int w=Math.min(248,width-20);
            UiDialog.surface(g,width-w,0,w,height);
            text(g,tr(status.equals("invalid")?"invalid":command?"command":"properties"),width-w+10,10,w-50,UiKit.text());
        }
        labels.forEach(label->label.accept(g));
    }
    private void pan(double x){
        offset=Math.clamp(timeAtFraction(x)-span()/2,0,doc.length()-span());
    }
    private int timeAtFraction(double x){
        return (int)Math.round((x-rail-6)*doc.length()/timelineWidth());
    }
    @Override public boolean mouseClicked(double x,double y,int key){
        if(audienceScreen)return true;
        if(clock>=0 && key==0 && !popup() && (drawer || properties>0 && x>=width-properties && y<deck)){
            transport("pause");
        }
        if(sample!=null && monitor(x,y)){stopSample();return true;}
        if((sample!=null || sampling) && (x>=rail || y>=deck))stopSample();
        if(key!=0 || popup() || drawer || graph || x<rail+6 || y<deck+64 || y>=lanes)lastGapClick=0;
        selectedTrack=null;
        if(graph && y>=deck){
            if(key==0 && y>=deck+28 && x>=120){
                var c=currentCurve();
                controlPoint=Math.hypot(x-plotX(c.x1()),y-plotY(c.y1()))<Math.hypot(x-plotX(c.x2()),y-plotY(c.y2()))?0:1;
                drag=11;editCurve(x,y);return true;
            }
            return super.mouseClicked(x,y,key);
        }
        if(!popup() && !drawer && key==0 && y>=deck+64 && y<lanes){
            if(x<rail+6)return super.mouseClicked(x,y,key);
            if(x>width-8)return true;
            if(!ServerMenuClient.may("rivet.studio.cameras")){status="camDenied";return true;}
            setFocused(null);
            var path=doc.camera();
            selected=null;mark=-1;multi.clear();
            clock=-1;pausedAt=-1;
            if(path==null){cameraGrab=x;drag=19;return true;}
            var near=path.shots().stream().min(Comparator.comparingDouble(k->Math.abs(pixel(k.ms())-x))).orElseThrow();
            var hitClip=path.at(time(x),doc.length());
            if(hitClip!=null && hitClip.back()>0 && Math.abs(pixel(hitClip.end())-x)<=5 && Math.abs(pixel(hitClip.end())-x)<Math.abs(pixel(near.ms())-x)){
                cameraKey=path.keys(hitClip).getLast();cameraGrab=x;
                grabReturn=hitClip.back();draftMs=cameraKey.ms();drag=17;
            }else if(Math.abs(pixel(near.ms())-x)<=6){
                grabReturn=0;
                cameraKey=near;cameraGrab=x;draftMs=near.ms();drag=17;
            }else if((cameraClip=path.at(time(x),doc.length()))!=null){
                cameraGrab=x;draftMs=time(x);drag=18;
            }else{cameraGrab=x;drag=19;return true;}
            lastGapClick=0;
            return true;
        }
        int targetRow=trackAt(x,y);
        if(!popup() && !drawer && targetRow>=0 && x>=rail && (key==1 || key==0 && hasShiftDown())){
            for(var c:doc.tracks().get(targetRow).clips()){
                var q=c.cue();int ms=time(x);
                if(ms<q.start() || ms>=q.start()+q.duration())continue;
                if(key==0){
                    if(selected!=null)multi.add(selected);
                    if(!multi.add(q.id()) && !q.id().equals(selected)){multi.remove(q.id());rebuildWidgets();return true;}
                }else if(!multi.contains(q.id()))multi.clear();
                lane=targetRow;selected=q.id();mark=-1;rebuildWidgets();
                if(key==1)clipMenu((int)x,(int)y);
                return true;
            }
        }
        if(!popup() && !drawer && key==0 && selectKey(targetRow,x,y))return true;
        if(!popup() && !drawer && key==0 && targetRow==lane && clip()!=null && x>=rail && !doc.tracks().get(lane).locked()){
            var q=clip().cue();int dy=(int)y-lanes-(lane-first)*24;
            if(q.command()==null && (q.kind()!=Kind.FADE || q.motion()==null && StudioFade.read(q)!=null)){
                var m=q.transitions();
                if(dy>=0 && dy<=5 && x>=pixel(q.start()) && x<=Math.max(pixel(q.start())+5,pixel(q.start()+q.duration()))){
                    int in=m.in().ms(),out=m.out().ms();
                    boolean handles=in>0 || out>0 || q.kind()==Kind.FADE;
                    double a=handles?Math.abs(x-edgePixel(q,false,in,out)):Double.MAX_VALUE;
                    double b=handles?Math.abs(x-edgePixel(q,true,in,out)):Double.MAX_VALUE;
                    if(Math.min(a,b)<5){
                        drag=a<=b?12:13;draftMs=drag==12?in:out;keyGrab=x;clock=-1;pausedAt=-1;return true;
                    }
                }
            }
        }
        if(!popup() && !drawer && x<rail && targetRow>=0){
            if(key==1){
                int index=targetRow;
                choices((int)x,(int)y,List.of(tr(solo==index?"allLayers":"soloTrack"),tr("rename"),tr("removeLane")),which->{
                    if(which==0)listen(index);
                    else if(which==1){lane=index;mark=-1;selected=null;drawer=properties==0;rebuildWidgets();}
                    else deleteTrack(index);
                });
                return true;
            }
            if(key==0 && x<UiDragHandle.WIDTH){
                if(doc.tracks().get(targetRow).locked()){status="lockedTrack";return true;}
                movingTrack=targetRow;drag=10;return true;
            }
        }
        if(key==1 && search!=null){
            for(var e:entries.entrySet())if(e.getKey().isMouseOver(x,y)){
                var row=e.getValue();
                if(!row.folder())itemMenu(row,(int)x,(int)y);
                else if(row.custom()){browser.selected=row.path().substring(1);tab("folder");}
                return true;
            }
        }
        if(key==0)for(int i=0;i<choices.size();i++)if(choices.get(i).visible && choices.get(i).isMouseOver(x,y)){
            complete(i);return true;
        }
        if(popup() || drawer || key!=0)return super.mouseClicked(x,y,key);
        if(zoom>1 && y>=height-6 && x>=rail+6){clock=-1;pausedAt=-1;drag=9;pan(x);return true;}
        if(beginItem(x,y))return true;
        if(monitor(x,y) && startOverlayDrag(x,y))return true;
        if(monitor(x,y) && movable() && beginPlacement(x,y))return true;
        if(y>=30 && y<deck && !hidden){
            if(Math.abs(x-rail)<3)drag=1;
            else if(properties>0 && Math.abs(x-width+properties)<3)drag=2;
        }
        if(Math.abs(y-deck)<3)drag=3;
        if(drag!=0)return true;
        if(y<deck+28 || x<rail+4)return super.mouseClicked(x,y,key);
        setFocused(null);clock=-1;pausedAt=-1;mark=-1;
        if(y>=lanes)selected=null;
        if(y<lanes){
            int hit=anchorAt(x,y);
            if(hit>=0){
                selected=null;mark=hit;head=doc.anchors().get(hit).ms();rebuildWidgets();
                anchorGrab=x;anchorTime=head;drag=8;
                return true;
            }
        }else{
            int index=first+(int)(y-lanes)/24;
            if(index<doc.tracks().size()){
                lane=index;
                for(var c:doc.tracks().get(lane).clips()){
                    int a=pixel(c.cue().start()),b=pixel(c.cue().start()+c.cue().duration());
                    if(x>=a && x<Math.max(a+5,b)){
                        selected=c.cue().id();copying=hasAltDown();origin=time(x);
                        int mode=b-a<16?5:x<a+5?6:x>=b-5?7:5;
                        rebuildWidgets();drag=mode;return true;
                    }
                }
            }
        }
        if(y>=lanes && hasShiftDown()){
            boxX=(int)x;boxY=(int)y;rebuildWidgets();drag=15;return true;
        }
        head=time(x);rebuildWidgets();drag=4;return true;
    }
    @Override public boolean mouseDragged(double x,double y,int key,double dx,double dy){
        if(audienceScreen)return true;
        if(drag==20){guard(()->dragOverlay(x,y));return true;}
        if(held!=null){
            carrying|=Math.hypot(x-grabX,y-grabY)>3;
            edgeScroll=x>=rail?0:y<82?-1:y>deck-10?1:0;
            return true;
        }
        if(placement!=null){
            var fx=clip().cue().effect();
            guard(()->{
                var next=placement.drag(fx,x,y,worldTool,axis);
                if(section==3)motionDraft=StudioPlacement.animate(clip().cue().animation(),gestureTime,fx,next);
                else draftEffect=next;
            });
            return true;
        }
        if(drag==0)return super.mouseDragged(x,y,key,dx,dy);
        if(drag==15)return true;
        if(drag==11){editCurve(x,y);return true;}
        if(drag==17 || drag==18 || drag==19){draftMs=drag==17?shiftedTime(x,cameraGrab,cameraKey.ms()):time(x);return true;}
        if(drag>=12){motionDrag(x,drag);return true;}
        if(drag==10)return true;
        if(drag==8){moveAnchor(x,y);return true;}
        if(drag<=3){
            int mode=drag;
            if(mode==1)leftSize=(int)x;
            if(mode==2)rightSize=width-(int)x;
            if(mode==3)deckSize=height-(int)y;
            rebuildWidgets();drag=mode;
        }else if(drag==4)head=time(x);
        else if(drag==9)pan(x);
        else previewDrag(x,y);
        return true;
    }
    @Override public boolean mouseReleased(double x,double y,int key){
        if(audienceScreen)return true;
        if(drag==20){
            var value=motionDraft;motionDraft=null;drag=0;
            if(value!=null && monitor(x,y))guard(()->commitOverlay(value,grip!=StudioOverlayBox.Grip.MOVE?
                grip.channel():channel==StudioMotion.Channel.Y?channel:StudioMotion.Channel.X));
            return true;
        }
        if(held!=null){guard(()->releaseItem(x,y));return true;}
        if(placement!=null){
            placement=null;
            var edited=motionDraft;motionDraft=null;
            if(monitor(x,y))guard(()->{
                if(edited!=null)animate(edited);
                else if(section!=3)updateEffect(draftEffect);
            });
            draftEffect=null;return true;
        }
        if(drag==15){
            drag=0;
            if(y>=lanes && y<height && x>=rail && x<width){
                for(int i=first;i<Math.min(first+rows,doc.tracks().size());i++){
                    int top=lanes+24*(i-first);
                    if(top+20<Math.min(boxY,y) || top>Math.max(boxY,y))continue;
                    for(var c:doc.tracks().get(i).clips()){
                        var q=c.cue();
                        if(pixel(q.start())<=Math.max(boxX,x) && pixel(q.start()+q.duration())>=Math.min(boxX,x)){
                            multi.add(q.id());selected=q.id();lane=i;
                        }
                    }
                }
            }
            rebuildWidgets();return true;
        }
        if(drag==11){
            drag=0;var curve=draftCurve;draftCurve=null;
            if(y>=deck+28 && x>=115 && x<width && y<height)guard(()->setCurve(curve));
            return true;
        }
        if(drag==19){
            drag=0;
            if(x>=rail+6 && x<=width-8 && y>=deck+64 && y<lanes && Math.abs(x-cameraGrab)<4){
                long now=net.minecraft.Util.getMillis();
                int at=time(cameraGrab);
                if(lastGapClick!=0 && now-lastGapClick<=300 && Math.abs(lastGapX-cameraGrab)<4 && head==lastGapTime){
                    lastGapClick=0;
                    openCamera();
                }else{
                    seek(at);
                    lastGapClick=now;lastGapX=cameraGrab;lastGapTime=at;
                }
            }else lastGapClick=0;
            return true;
        }
        if(drag==18){
            drag=0;
            var path=doc.camera();
            if(x<rail || x>=width || y<deck+64 || y>=lanes || path==null)return true;
            if(Math.abs(x-cameraGrab)>=3){
                try{
                    int delta=time(x)-time(cameraGrab);
                    var moved=path.move(cameraClip,delta,doc.length());
                    change(doc.withCamera(moved));
                    if(moved.equals(doc.camera())){head=cameraClip.start()+delta;reveal();}
                }
                catch(IllegalArgumentException ex){status="camOccupied";}
            }
            else if(time(x)<=cameraClip.start() || time(x)>=cameraClip.end()-cameraClip.back())status="camEnd";
            else editCamera(new StudioPath.Shot(UUID.randomUUID(),time(x),path.sample(time(x),doc.length(),StudioCamera.body())));
            return true;
        }
        if(drag==17){
            drag=0;
            if(x>=rail && x<width && y>=deck+64 && y<lanes){
                if(Math.abs(cameraGrab-x)<3)editCamera(cameraKey);
                else updateCamera(new StudioPath.Shot(cameraKey.id(),shiftedTime(x,cameraGrab,cameraKey.ms()),cameraKey.pose(),cameraKey.travel()),doc.camera().owner(cameraKey,doc.length()).back());
            }
            return true;
        }
        if(drag>=12){
            int mode=drag;drag=0;
            if(trackAt(x,y)!=lane || x<rail)return true;
            if(mode==14){
                motionDrag(x,mode);
                if(properties==0)drawer=true;
                var q=clip().cue();
                if(draftMs!=movingFrame.ms()){
                    if(!StudioKeyframe.at(q,draftMs).empty())status="keyOccupied";
                    else guard(()->{
                        var moved=movingFrame.move(q,draftMs);
                        changeFrame(moved);
                        if(clip().cue().equals(moved))head=q.start()+draftMs-q.sourceOffset();
                    });
                }
                rebuildWidgets();
            }else if(Math.abs(x-keyGrab)>=3){
                motionDrag(x,mode);
                guard(()->timing(mode==13,draftMs));
            }
            return true;
        }
        if(drag==10){
            drag=0;
            int dest=trackAt(x,y);
            if(dest>=0 && dest!=movingTrack){
                lane=dest;mark=-1;selected=null;
                guard(()->change(doc.moveTrack(movingTrack,dest)));
            }
            return true;
        }
        if(drag==0)return super.mouseReleased(x,y,key);
        if(drag==8){
            moveAnchor(x,y);drag=0;
            guard(()->{
                var next=doc.relocateAnchor(mark,anchorTime);
                if(next!=doc){
                    StudioSequence.decode(next.json());
                    mark=0;while(next.anchors().get(mark).ms()!=anchorTime)mark++;
                    head=anchorTime;change(next);
                }else if(properties==0 && Math.abs(x-anchorGrab)<2){drawer=true;rebuildWidgets();}
            });
            return true;
        }
        if(drag==9 || drag==4){drag=0;rebuildWidgets();return true;}
        if(ghost!=null && drag==5 && first+(int)(y-lanes)/24>=doc.tracks().size())ghost=null;
        if(ghost!=null && y>=lanes && y<height && x>=rail && x<width){
            var value=ghost;
            guard(()->{
                StudioSequence.decode(value.json());
                if(drag==5)for(int i=0;i<value.tracks().size();i++)if(value.tracks().get(i).clips().stream().anyMatch(c->c.cue().id().equals(selected)))lane=i;
                change(value);
            });
        }
        drag=0;ghost=null;guide=dragTime=-1;invalidDrop=false;return true;
    }
    @Override public boolean isPauseScreen(){return false;}
    @Override public boolean mouseScrolled(double x,double y,double dx,double dy){
        if(audienceScreen)return true;
        if(dy!=0 && !suggestions.isEmpty() && choices.stream().anyMatch(option->option.isMouseOver(x,y))){
            moveChoice(dy>0?-1:1);return true;
        }
        if(drag==10){
            first=Math.clamp(first-(int)Math.signum(dy),0,Math.max(0,doc.tracks().size()-rows));
            rebuildWidgets();drag=10;return true;
        }
        if(drag!=0 || placement!=null)return true;
        if(drawer)return super.mouseScrolled(x,y,dx,dy);
        if(!popup() && y>=deck+28 && x>=rail && (dx!=0 || hasShiftDown())){
            offset=Math.clamp(offset-Math.round((dx!=0?dx:dy)*span()/8d),0,doc.length()-span());
            return true;
        }
        if(dy==0)return super.mouseScrolled(x,y,dx,dy);
        if(monitor(x,y) && !popup() && sample==null && !sampling && monitor.issue(monitorPose()).isEmpty()){
            var box=overlayBox();
            if(box!=null && box.hit(x,y)!=null){
                var q=clip().cue();
                head=(int)q.clock(head,0,pausedTime());clock=-1;pausedAt=-1;
                int at=(int)q.sourceTime(head);
                var axis=StudioMotion.Channel.SCALE;
                double current=q.animation().value(axis,at);
                double next=Math.clamp(current+dy*(hasShiftDown()?1:5),1,1000);
                if(next!=current)guard(()->commitOverlay(sized(q,axis,at,next),axis));
                return true;
            }
        }
        if(!popup() && sample==null && !sampling && monitor(x,y) && movable() && placement==null){
            var fx=clip().cue().effect();
            guard(()->{
                var next=new StudioEffect(fx.type(),fx.size(),fx.anchor(),fx.audience(),
                    StudioPlacement.adjust(fx.placement(),dy,hasShiftDown()),fx.shape(),fx.binding());
                if(section==3){
                    var q=clip().cue();
                    animate(StudioPlacement.animate(q.animation(),(int)q.sourceTime(head),fx,next));
                }else updateEffect(next);
            });
            return true;
        }
        int step=dy<0?1:-1;
        if(popup()){
            if(tab.equals("folder"))return false;
            scroll=Math.clamp(scroll+step,0,Math.max(0,popupCount-pageSize));rebuildWidgets();return true;
        }
        if(search!=null && x<rail && y<deck){
            browser.top+=step;populate();return true;
        }
        if(y>=deck+28 && x>=rail){
            int center=time(x);
            zoom=Math.clamp(step>0?zoom/2:zoom*2,1,maxZoom());
            offset=Math.clamp(center-(int)((x-rail-6)*span()/timelineWidth()),0,doc.length()-span());
        }else if(y>=deck)first+=step;
        else if(x<rail)scroll=Math.clamp(scroll+step,0,Math.max(0,count-Math.max(1,(deck-63)/23 - 1)));
        else return false;
        rebuildWidgets();return true;
    }
    @Override public boolean keyPressed(int key,int scan,int mods){
        if(audienceScreen){
            if(key==GLFW.GLFW_KEY_ESCAPE)endRehearsal();
            else if(key==GLFW.GLFW_KEY_SPACE)transport(running()?"pause":"resume");
            return true;
        }
        if(motionInput!=null && motionInput.isFocused() && (key==GLFW.GLFW_KEY_ENTER || key==GLFW.GLFW_KEY_KP_ENTER)){
            guard(motionApply);return true;
        }
        if(commandField!=null && commandField.isFocused()){
            int n=(int)choices.stream().filter(v->v.visible).count();
            if(n>0 && key==GLFW.GLFW_KEY_TAB){complete(suggestion);return true;}
            if(n>0 && (key==GLFW.GLFW_KEY_UP || key==GLFW.GLFW_KEY_DOWN)){
                moveChoice(key==GLFW.GLFW_KEY_UP?-1:1);return true;
            }
        }
        if(popup())return super.keyPressed(key,scan,mods);
        if((sample!=null || sampling) && key==GLFW.GLFW_KEY_ESCAPE){stopSample();return true;}
        if(sample!=null && key==GLFW.GLFW_KEY_SPACE && !(getFocused() instanceof EditBox)){
            if(samplePlaying())samplePause=samplePosition();
            else{sampleStart=ClientStudio.now()-samplePause;samplePause=-1;}
            return true;
        }
        if(search!=null && search.isFocused() && key==GLFW.GLFW_KEY_ESCAPE){
            if(!search.getValue().isEmpty())search.setValue("");else setFocused(null);
            return true;
        }
        if(held!=null || drag!=0 || placement!=null){
            if(key==GLFW.GLFW_KEY_ESCAPE)rebuildWidgets();
            return true;
        }
        if(search!=null && hasControlDown() && key==GLFW.GLFW_KEY_F){
            setFocused(search);search.moveCursorToEnd(false);search.setHighlightPos(0);return true;
        }
        if(!drawer && !(getFocused() instanceof EditBox)){
            if(!hasControlDown() && worldSelection()){
                switch(key){
                    case GLFW.GLFW_KEY_W -> {selectTool(StudioPlacement.Tool.MOVE);return true;}
                    case GLFW.GLFW_KEY_E -> {selectTool(StudioPlacement.Tool.ROTATE);return true;}
                    case GLFW.GLFW_KEY_R -> {selectTool(StudioPlacement.Tool.SCALE);return true;}
                    case GLFW.GLFW_KEY_X -> {constrain(StudioPlacement.Constraint.X);return true;}
                    case GLFW.GLFW_KEY_Y -> {constrain(StudioPlacement.Constraint.Y);return true;}
                    case GLFW.GLFW_KEY_Z -> {constrain(StudioPlacement.Constraint.Z);return true;}
                }
            }
            if(clip()!=null && (section==3 || section==4) && hasControlDown() && hasShiftDown()){
                var q=clip().cue();int ms=(int)editTime(q);
                if(key==GLFW.GLFW_KEY_C && !StudioKeyframe.at(q,ms).empty()){
                    copiedFrom=q;copiedKey=StudioKeyframe.at(q,ms);status="keyCopied";return true;
                }
                if(key==GLFW.GLFW_KEY_V && copiedKey!=null){
                    if(!inside(q))status="insideClip";
                    else if(doc.tracks().get(lane).locked())status="lockedTrack";
                    else if(!StudioKeyframe.compatible(copiedFrom,q))status="wrongChannel";
                    else if(!StudioKeyframe.at(q,ms).empty())status="keyOccupied";
                    else guard(()->{graph=false;changeFrame(copiedKey.paste(q,ms));});
                    return true;
                }
            }
            if(key==GLFW.GLFW_KEY_HOME || key==GLFW.GLFW_KEY_END){seek(key==GLFW.GLFW_KEY_HOME?0:doc.length());return true;}
            if(key==GLFW.GLFW_KEY_LEFT || key==GLFW.GLFW_KEY_RIGHT){
                int sign=key==GLFW.GLFW_KEY_LEFT?-1:1;
                seek(hasControlDown()?(sign<0?doc.previous(head):doc.next(head,false)):head+sign*(hasShiftDown()?1000:50));
                return true;
            }
            if(key==GLFW.GLFW_KEY_S && !hasControlDown() || key==GLFW.GLFW_KEY_K && hasControlDown()){
                guard(this::split);return true;
            }
            if(key==GLFW.GLFW_KEY_DELETE && mark>=0){deleteAnchor();return true;}
            if(key==GLFW.GLFW_KEY_SPACE){transport((live?paused:clock<0)?"resume":"pause");return true;}
            if(key==GLFW.GLFW_KEY_M){guard(this::anchor);return true;}
            if(key==GLFW.GLFW_KEY_DELETE && clip()!=null){guard(this::erase);return true;}
            if(key==GLFW.GLFW_KEY_DELETE){
                if(doc.tracks().get(lane)==selectedTrack)deleteTrack(lane);else status="selectTrack";
                return true;
            }
            if(hasControlDown()){
                if(key==GLFW.GLFW_KEY_E && hasShiftDown()){exportProject();return true;}
                if(key==GLFW.GLFW_KEY_S){flush(()->{});return true;}
                if(key==GLFW.GLFW_KEY_Z){history(hasShiftDown());return true;}
                if((key==GLFW.GLFW_KEY_C || key==GLFW.GLFW_KEY_X) && clip()!=null){
                    clipboard=clip();
                    if(key==GLFW.GLFW_KEY_X)guard(()->replace(null));
                    return true;
                }
                if(key==GLFW.GLFW_KEY_V){guard(()->paste(clipboard,head));return true;}
                if(key==GLFW.GLFW_KEY_D && clip()!=null){
                    var q=clip().cue();
                    guard(()->paste(clip(),q.start()+q.duration()));return true;
                }
            }
        }
        return super.keyPressed(key,scan,mods);
    }
    private StudioPath.Shot cameraKey;
    private double cameraGrab,lastGapX;
    private long lastGapClick;
    private int lastGapTime;
    private String dimension(){return minecraft.level.dimension().location().toString();}
    private StudioPath.Clip cameraClip;
    private int grabReturn;
    private void openCamera(){openCamera(null,10000);}
    private void openCamera(String move,int duration){
        if(sampling && move!=null){
            var path=new StudioPath(dimension(),StudioPath.preset(move,0,duration,StudioCamera.body()),0);
            sample=new Scene(UUID.randomUUID(),sampleLabel,duration,false,List.of(),List.of(),path);
            sampleStart=ClientStudio.now();samplePause=-1;sampling=false;
            return;
        }
        if(!ServerMenuClient.may("rivet.studio.cameras")){status="camDenied";return;}
        var path=doc.camera();
        if(path!=null && !path.dimension().equals(dimension())){status="camWorld";return;}
        int start=dropLane>=0?dropTime:head;
        dropLane=-1;
        int end=doc.length();
        if(path!=null){

            for(var clip:path.intervals(doc.length())){
                if(start>=clip.start() && start<=clip.end())start=clip.end()+1;
                else if(start<clip.start()){end=clip.start()-1;break;}
            }
        }
        end=Math.min(end,start+duration);
        if(start>=end){status="camEnd";return;}
        StudioPath next;
        try{
            next=path==null?StudioPath.start(dimension(),start,end,StudioCamera.body()):
                path.insert(start,end,StudioCamera.body(),doc.length());
            if(move!=null)next=next.replace(next.at(start,doc.length()),StudioPath.preset(move,start,end,StudioCamera.body()),0,doc.length());
        }catch(IllegalArgumentException ex){status="camOccupied";return;}
        // Open the new clip with one widget rebuild, including when the track already exists.
        var value=doc.withCamera(next);
        var key=next.keys(next.at(start,doc.length())).getFirst();
        cameraKey=key;head=key.ms();mark=-1;selected=null;reveal();
        tab="camKey";scroll=0;drawer=false;
        change(value);
        if(!next.equals(doc.camera()))closePanel();
    }
    private void editCamera(StudioPath.Shot key){
        cameraKey=key;head=key.ms();mark=-1;selected=null;reveal();tab("camKey");
    }
    private boolean updateCamera(StudioPath.Shot key,int back){
        var path=doc.camera();
        if(path==null)return false;
        if(key.ms()>doc.length()-back){status="camEnd";return false;}
        if(path.shots().stream().anyMatch(k->k.ms()==key.ms() && !k.id().equals(key.id()))){status="camOccupied";return false;}

        StudioPath next;
        try{next=path.edit(key,cameraKey,back,doc.length());}
        catch(IllegalArgumentException ex){status="camOccupied";return false;}
        // change() rebuilds the open properties panel synchronously. A shortened
        // clip no longer owns its old endpoint, so select the replacement first.
        var previous=cameraKey;
        cameraKey=key;
        replaceCamera(next);
        if(!next.equals(doc.camera())){cameraKey=previous;return false;}
        head=key.ms();reveal();return true;
    }
    private void cameraPanel(int x,int y,int w,int bottom){
        var path=doc.camera();
        var key=cameraKey;
        var clip=path.owner(key,doc.length());
        var keys=path.keys(clip);
        int n=keys.indexOf(key),third=(w-6)/3;
        var pose=key.pose();
        String kind=n==0?"camStart":n==keys.size()-1?"camFinish":"camKey";
        button(x,y,w,tr(kind)+"  "+(n+1)+" / "+keys.size()+"   ·   "+StudioDesk.time(key.ms()),()->
            choices(x,y,keys.stream().map(k->StudioDesk.time(k.ms())).toList(),i->editCamera(keys.get(i))));
        String[] names={"X","Y","Z","camYaw","camPitch","camRoll","camTime","camFov","return"};
        Number[] values={pose.x(),pose.y(),pose.z(),pose.yaw(),pose.pitch(),pose.roll(),key.ms(),pose.fov(),clip.back()};
        var fields=new EditBox[9];
        for(int i=0;i<9;i++){
            int left=x+i%3*(third+3),top=y+34+i/3*34;
            String name=i<3?names[i]:tr(names[i]);
            label(name,left,top-11,third);
            fields[i]=addRenderableWidget(UiFields.text(font,left,top,third,20,name,"",32,values[i].toString(),v->{}));
        }
        int row=y+125;
        button(x,row,third,tr("camBody"),()->{
            if(!path.dimension().equals(dimension())){status="camWorld";return;}
            var body=StudioCamera.body();
            double[] data={body.x(),body.y(),body.z(),body.yaw(),body.pitch(),body.roll(),key.ms(),body.fov()};
            for(int i=0;i<8;i++)if(i!=6)fields[i].setValue(i<3?Double.toString(data[i]):Float.toString((float)data[i]));
        });
        button(x+third+3,row,third,tr("flight"),()->{
            if(live){status="camBusy";return;}
            if(!path.dimension().equals(dimension())){status="camWorld";return;}
            minecraft.setScreen(new StudioFlight(this));
        });
        button(x+2*(third+3),row,third,tr("delete"),()->{
            var rest=new ArrayList<>(keys);rest.remove(key);
            change(doc.withCamera(path.replace(clip,rest,clip.back(),doc.length())));closePanel();
        }).active=n>0 && n<keys.size()-1;
        var mode=new StudioPath.Travel[]{key.mode()};
        if(n!=keys.size()-1){
            var cycle=new Button[1];
            cycle[0]=button(x,row+23,w,tr("travel."+mode[0]),()->{
                var modes=StudioPath.Travel.values();
                mode[0]=modes[(mode[0].ordinal()+1)%modes.length];
                cycle[0].setMessage(Component.literal(tr("travel."+mode[0])));
            });
            cycle[0].setTooltip(Tooltip.create(Component.literal(tr("travelHint"))));
        }
        if(keys.size()>2 && row+67<=bottom){
            boolean moving=true;
            for(int i=1;i<keys.size();i++){
                var a=keys.get(i-1).pose();var z=keys.get(i).pose();
                if(Math.hypot(Math.hypot(a.x()-z.x(),a.y()-z.y()),a.z()-z.z())<.000001)moving=false;
            }
            var pace=button(x,row+46,w,tr("camPace"),()->minecraft.setScreen(new UiConfirmDialog(ok->{
                minecraft.setScreen(this);
                if(ok && path.equals(doc.camera())){
                    var value=path.pace(clip,doc.length());
                    closePanel();replaceCamera(value);
                    if(n>=0)head=value.keys(clip).get(n).ms();
                    reveal();
                }
            },Client.tr("studio.camPace"),Client.tr("studio.camPaceHint"))));
            pace.active=moving && n>=0 && clip.end()-keys.getLast().ms()<=60000;
            pace.setTooltip(Tooltip.create(Client.tr(pace.active?"studio.camPaceHint":"studio.camHold")));
        }
        button(x,bottom,w/2-2,tr("camDrop"),()->minecraft.setScreen(new UiConfirmDialog(ok->{
            minecraft.setScreen(this);
            if(ok){closePanel();change(doc.withCamera(path.replace(clip,List.of(),0,doc.length())));}
        },Client.tr("studio.camDrop"),Component.literal(doc.name()+" · "+tr("camDropHint")))));
        primary(button(x+w/2+2,bottom,w/2-2,n<0?tr("camInsert"):tr("acceptEdit"),()->{
            double[] min={-3e7,-32768,-3e7,-Float.MAX_VALUE,-90,-180,0,10,0};
            double[] max={3e7,32768,3e7,Float.MAX_VALUE,90,180,doc.length(),140,Math.min(60000,doc.length())};
            double[] a=new double[9];
            for(int i=0;i<9;i++){
                var f=fields[i];
                try{
                    a[i]=Double.parseDouble(f.getValue().strip().replace(',','.'));
                    if(!(a[i]>=min[i] && a[i]<=max[i]) || (i==6 || i==8) && a[i]!=Math.rint(a[i]))throw new NumberFormatException();
                }catch(NumberFormatException ex){
                    status="camInvalid";setFocused(f);f.moveCursorToEnd(false);f.setHighlightPos(0);return;
                }
            }
            int ms=(int)a[6],back=(int)a[8];
            if(keys.stream().anyMatch(k->!key.id().equals(k.id()) && k.ms()>doc.length()-back)){setFocused(fields[8]);status="camReturn";return;}
            var p=new StudioPath.Pose(a[0],a[1],a[2],(float)a[3],(float)a[4],(float)a[5],(float)a[7]);
            if(updateCamera(new StudioPath.Shot(key.id(),ms,p,mode[0]),back))closePanel();
        }));
    }
    String capture(StudioPath.Pose pose){
        if(doc.camera()==null || cameraKey==null || !doc.camera().dimension().equals(dimension()))return tr("camWorld");
        if(!updateCamera(new StudioPath.Shot(cameraKey.id(),cameraKey.ms(),pose,cameraKey.travel()),doc.camera().owner(cameraKey,doc.length()).back()))return tr(status);
        return tr("camSaved")+" "+StudioDesk.time(head);
    }
    StudioPath.Shot flightKey(){return tab.equals("camKey")?cameraKey:null;}
    void flightError(String reason){status=reason;}

    // The HUD operates on the same document, revision and undo stacks as the timeline.
    Scene worldScene(){return output;}
    boolean worldWritable(){
        return doc!=null && doc.owner().equals(minecraft.player.getUUID()) && ServerMenuClient.may("rivet.studio.edit");
    }
    boolean worldMuted(){return doc.tracks().get(lane).muted();}
    boolean worldLocked(){
        var c=clip();
        return c==null || doc.tracks().get(lane).locked() || Boolean.TRUE.equals(c.cue().locked());
    }
    Cue worldCue(){var c=clip();return c==null?null:c.cue();}
    String worldStatus(){return !pending.isEmpty()?tr("preparing"):status.isEmpty()?"":tr(status);}
    void worldSeek(int ms){
        clock=pausedAt=-1;head=Math.clamp(ms,0,doc.length());reveal();
    }
    void worldPlay(){
        if(clock>=0){clock=-1;pausedAt=ClientStudio.now();}
        else{if(head>=doc.length())head=0;pausedAt=-1;clock=ClientStudio.now()-head;}
    }
    void worldSelect(UUID id){
        multi.clear();cameraKey=null;mark=-1;selected=null;
        if(id==null)return;
        for(int i=0;i<doc.tracks().size();i++){
            var t=doc.tracks().get(i);
            if(t.clips().stream().anyMatch(c->c.cue().id().equals(id))){
                lane=i;selected=id;first=Math.clamp(first,i-rows+1,i);first=Math.max(0,first);return;
            }
        }
    }
    void worldCommit(Cue before,Cue after){
        if(!worldWritable() || worldLocked() || !Objects.equals(worldCue(),before))return;
        guard(()->replace(after==null?null:new Clip(after,clip().audience())));
    }
    void worldDuplicate(){
        if(!worldWritable() || worldLocked())return;
        guard(()->{
            var copy=clip().at(clip().cue().start(),clip().cue().duration(),true);
            var tracks=new ArrayList<>(doc.tracks());
            tracks.add(lane+1,new Track(track(tracks.size()+1).name(),false,false,List.of(copy)));
            var prior=doc;
            change(doc.edit(tracks,doc.anchors()));
            if(doc!=prior)worldSelect(copy.cue().id());
        });
    }
    boolean worldCanUndo(boolean forward){return !(forward?redo:undo).isEmpty();}
    void worldHistory(boolean forward){if(worldWritable())history(forward);}
    void worldReturn(){
        worldSeek(head);
        minecraft.setScreen(this);
        if(dirty && due==Long.MAX_VALUE)recoveryMenu();
        else if(dirty)flush(()->{});
    }
    List<StudioBrowser.Item> worldLibrary(){return browser.worldItems();}
    void worldInsert(StudioBrowser.Item item){
        if(!worldWritable())return;
        worldSeek(head);
        guard(()->chooseItem(item,true));
    }
    private void walk(){
        clock=-1;pausedAt=-1;
        flush(()->request("play","walk"));
    }
    void previewFlight(){flush(()->request("play",null));}
    private void exitToMenu(){
        clock=-1;pausedAt=-1;
        leave(()->{
            if(parent!=null)UiNavigation.back(this,parent);
            else ServerMenuClient.open();
        });
    }
    @Override public void onClose(){
        if(audienceScreen){endRehearsal();return;}
        if(placement!=null || drag!=0){rebuildWidgets();return;}
        if(graph){graph=false;rebuildWidgets();return;}
        if(popup()){closePanel();return;}
        if(drawer){dropLane=-1;command=drawer=false;rebuildWidgets();return;}
        clock=-1;pausedAt=-1;
        if(parent!=null)exitToMenu();
        else leave(()->minecraft.setScreen(ClientStudio.director && ClientStudio.active()!=null?new HudInteractionScreen(false,null):null));
    }
}
