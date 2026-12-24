package dev.abros.rivet.client;

import com.google.gson.*;
import org.lwjgl.glfw.GLFW;
import dev.abros.rivet.core.*;
import dev.abros.rivet.core.StudioProject.*;
import java.util.*;
import java.util.function.Consumer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class StudioScreen extends Screen implements RivetUiScreen {
    private Screen parent;
    void returnTo(Screen screen){parent=screen;}
    private JsonArray library;
    private JsonObject draft;
    private int scene, cue, page, drag=-1, target=-1, rows, x,y,w,left;
    private String pending="", operation="", status="", position="0";
    private String participant="";
    private String statusText(){
        return participant.isEmpty()?tr(status):participant+" · "+tr(status);
    }
    private long deadline, due, edits, sent;
    private UUID viewer;
    private final Map<UUID,Set<StudioCast.Role>> roles=new LinkedHashMap<>();
    private boolean casting,withCast;
    private int actorIndex;
    private boolean dirty, conflict, directing;
    private final List<Runnable> labels=new ArrayList<>();
    private GuiGraphics graphics;

    StudioScreen(){super(Component.literal("Rivet Studio"));}
    private String tr(String key) { return Client.text("studio."+key); }
    private JsonArray scenes() { return draft.getAsJsonArray("scenes"); }
    private JsonObject current() { return scenes().get(scene).getAsJsonObject(); }
    private JsonArray cues() { return current().getAsJsonArray("cues"); }
    private JsonObject selected() { return cues().get(cue).getAsJsonObject(); }
    private void changed() {history.changed(draft,null);schedule();}
    private void schedule() {
        participant="";
        dirty=true;
        edits++;
        if(desk!=null)refreshDesk();
        due=ClientStudio.now()+700;
        status=conflict?"conflict":"saving";
    }
    private void send(String op) {
        if(!pending.isEmpty()) return;
        participant="";
        var q=new JsonObject();
        boolean live=liveRequested && op.equals("play") && casting && withCast;
        liveRequested=false;
        try {
            switch(op) {
                case "save" -> { StudioProject.decode(draft); q.add("project",draft.deepCopy()); sent=edits; }
                case "image" -> {
                    q.addProperty("name",fileName);
                    q.addProperty("largeMedia",true);
                    if(reload!=null)q.addProperty("hash",reload.hash());
                }
                case "open" -> q.add("id",draft.get("id"));
                case "play" -> {
                    int ms=Integer.parseInt(position);
                    if(ms<0 || ms>=current().get("length").getAsInt()) throw new IllegalArgumentException();
                    q.add("id",draft.get("id"));
                    q.add("revision",draft.get("revision"));
                    q.addProperty("position",live?0:ms);
                    q.addProperty("index",live?0:scene);
                    if(live)q.addProperty("live",true);
                    if(casting && withCast)q.add("cast",Json.GSON.toJsonTree(roles));
                    else if(viewer!=null)q.addProperty("viewer",viewer.toString());
                    status="preparing";
                    withCast=false;
                }
            }
        } catch(RuntimeException invalid) { status="invalid"; due=Long.MAX_VALUE; return; }
        pending=UUID.randomUUID().toString();
        operation=op;
        deadline=ClientStudio.now()+StudioTextures.timeout();
        q.addProperty("action","studio");
        q.addProperty("op",op);
        q.addProperty("request",pending);
        ServerMenuClient.request(q);
    }
    boolean receive(JsonObject packet) {
        if(pending.isEmpty() || !pending.equals(Json.opt(packet,"request",""))) return false;
        pending="";
        if(packet.has("error")) {
            participant=Json.opt(packet,"participant","");
            conflict=packet.has("conflict") && packet.get("conflict").getAsBoolean();
            status=conflict?"conflict":Json.opt(packet,"reason","error");
            if(operation.equals("image") || operation.equals("catalog")){picker=false;reload=null;}
            else due=Long.MAX_VALUE;
            if(operation.equals("open") && !dirty) draft=null;
            rebuildWidgets();
            return true;
        }
        switch(operation) {
            case "catalog" -> {
                if(!picker)return true;
                catalog=Json.GSON.fromJson(packet.get("catalog"),String[].class);
                status="";
            }
            case "image" -> {
                var image=Json.GSON.fromJson(packet.get("image"),StudioAsset.class);
                String ticket=Json.str(packet,"request");
                pending=ticket;
                StudioTextures.expect(ticket,List.of(image),false,ok->{
                    if(!pending.equals(ticket))return;
                    pending="";
                    if(!ok){status="mediaInvalid";picker=false;}
                    else if(reload==null && picker){
                        picker=false;
                        addAsset(image);
                    }else status=dirty?"saving":"saved";
                    reload=null;
                    rebuildWidgets();
                });
                return true;
            }
            case "list" -> { library=packet.getAsJsonArray("list"); status=""; }
            case "open" -> {
                draft=packet.getAsJsonObject("project");
                history.reset(draft);
                requested.clear();
                dirty=conflict=false;
                scene=cue=page=0;
                position="0";
                status="saved";
            }
            case "save" -> {
                draft.add("revision",packet.getAsJsonObject("project").get("revision"));
                dirty=sent!=edits;
                status=dirty?"saving":"saved";
                if(picker && !dirty && minecraft.screen==this){send("catalog");status="preparing";}
                if(dirty && minecraft.screen!=this)send("save");
                return true;
            }
            case "play" -> { status="saved";casting=false;viewer=null; if(minecraft.screen==this)minecraft.setScreen(null); return true; }
        }
        rebuildWidgets();
        return true;
    }
    @Override public void tick() {
        long now=ClientStudio.now();
        if(desk!=null && playback>=0 && baseline!=null){
            seek((int)(now-playback));
            if(playhead>viewStart+span || playhead<viewStart)
                viewStart=Math.clamp(playhead-span/8,0,baseline.length()-span);
            if(playhead>=baseline.length())stopScrub();
        }
        if(!pending.isEmpty() && (operation.equals("play") || operation.equals("image")))
            deadline=Math.max(deadline,StudioTextures.activity+StudioTextures.timeout());
        if(!pending.isEmpty() && now>deadline) {
            pending="";
            status="error";
            if(operation.equals("image") || operation.equals("catalog")){picker=false;reload=null;}
            else due=Long.MAX_VALUE;
            if(operation.equals("open") && !dirty) draft=null;
            rebuildWidgets();
        }
        if(dirty && !conflict && pending.isEmpty() && now>=due) send("save");
        if(desk!=null && baseline!=null && pending.isEmpty() && !dirty && !playWhenSaved && mayBrowse()){
            for(var clip:baseline.cues()){
                var image=clip.asset();
                if(image!=null && !Boolean.TRUE.equals(clip.disabled()) && !StudioTextures.ready(image) && requested.add(image)){
                    reload=image;fileName=image.name();send("image");break;
                }
            }
        }
        if(storyboard!=null && playing!=null){
            cursor=playing.position(now-started);
            if(playing.finished(now-started))step(0);
        }
        if(playWhenSaved && pending.isEmpty()){
            if(!dirty){playWhenSaved=false;send("play");}
            else if(conflict || due==Long.MAX_VALUE)playWhenSaved=false;
        }
        var currentRun=ClientStudio.active();
        if(directing!=(ClientStudio.director && currentRun!=null)
            || directing && currentRun!=null && (consolePass!=currentRun.pass() || consolePhase!=currentRun.phase() || !Objects.equals(consoleAction,ClientStudio.action)))rebuildWidgets();
    }
    private void create(boolean demo) {
        var a=new Scene(UUID.randomUUID(),tr("scene")+" 1",6000,demo,demo?
            List.of(new Cue(UUID.randomUUID(),Kind.TITLE,0,6000,tr("demo"))):List.of());
        var b=new Scene(UUID.randomUUID(),tr("scene")+" 2",4000,false,List.of(
            new Cue(UUID.randomUUID(),Kind.FADE,0,4000,""),
            new Cue(UUID.randomUUID(),Kind.TITLE,900,2200,tr("season"))));
        draft=new StudioProject(UUID.randomUUID(),1,0,minecraft.player.getUUID(),tr(demo?"demo":"new"),
            demo?List.of(a,b):List.of(a)).json();
        scene=cue=page=0;
        changed();
        rebuildWidgets();
    }
    private Button button(int xx,int yy,int width,String label,Runnable run) {
        return addRenderableWidget(UiActions.button(Component.literal(label),UiActions.Tone.NORMAL,"",b->run.run())
            .bounds(xx,yy,width,20).build());
    }
    private void field(int xx,int yy,int width,String label,String value,int limit,Consumer<String> change) {
        labels.add(()->Ui.text(graphics,font,UiKit.fit(font,tr(label),width),xx,yy-11,UiKit.muted(),false));
        var input=UiFields.text(font,xx,yy,width,20,tr(label),"",limit,value,change);
        if(font.width(value)>width-10)input.moveCursorToStart(false);
        addRenderableWidget(input);
    }
    private void property(int xx,int yy,int width,String label,JsonObject obj,String key,int limit) {
        var input=new Object();
        field(xx,yy,width,label,obj.get(key).getAsString(),limit,s->{
            if(limit==7 && s.matches("[0-9]{1,7}")) obj.addProperty(key,Integer.parseInt(s));
            else obj.addProperty(key,s);
            history.changed(draft,input);schedule();
        });
    }
    private String filter="";
    private boolean importing,exporting;
    private void exportTemplate(){
        if(exporting || draft==null || dirty || !pending.isEmpty())return;
        var project=StudioProject.decode(draft);
        if(project.hasActorTarget() || project.hasMedia() || project.hasCommands()){status="exportRefs";return;}
        var directory=minecraft.gameDirectory.toPath();
        exporting=true;
        try{
            java.util.concurrent.CompletableFuture.supplyAsync(()->{
                try{return StudioTemplate.export(directory,project);}
                catch(java.io.IOException failure){throw new java.util.concurrent.CompletionException(failure);}
            },Client.NETWORK).whenComplete((file,error)->minecraft.execute(()->{
                exporting=false;
                if(draft==null || !project.id().toString().equals(draft.get("id").getAsString()) || dirty)return;
                status=error==null?"exportDone":"error";
                rebuildWidgets();
            }));
        }catch(java.util.concurrent.RejectedExecutionException busy){exporting=false;status="error";}
    }
    @Override public void onFilesDrop(List<java.nio.file.Path> paths){
        if(importing || draft!=null || directing || !pending.isEmpty() || minecraft.player==null)return;
        if(paths.size()!=1 || !ServerMenuClient.may("rivet.studio.create")){status="importError";return;}
        var file=paths.getFirst();
        var player=minecraft.player;
        importing=true;status="preparing";
        try{
            java.util.concurrent.CompletableFuture.supplyAsync(()->{
                try{return StudioTemplate.read(file,player.getUUID());}
                catch(java.io.IOException failure){throw new java.util.concurrent.CompletionException(failure);}
            },Client.NETWORK).whenComplete((project,error)->minecraft.execute(()->{
                importing=false;
                if(minecraft.screen!=this || player!=minecraft.player || draft!=null || directing || !pending.isEmpty())return;
                if(error!=null || project.hasCamera() && !ServerMenuClient.may("rivet.studio.cameras")
                    || project.hasEffects() && !ServerMenuClient.supports("studio-fx")){
                    status="importError";return;
                }
                draft=project.json();
                history.reset(draft);
                scene=cue=page=0;position="0";status="";
                schedule();rebuildWidgets();
            }));
        }catch(java.util.concurrent.RejectedExecutionException busy){importing=false;status="importError";}
    }
    private void projects(){
        UiActions.style(button(x,y,w/2-2,tr("new"),()->{if(pending.isEmpty())create(false);}),
            UiActions.Tone.PRIMARY,UiIcons.PLUS);
        button(x+w/2+2,y,w/2-2,tr("demo"),()->{if(pending.isEmpty())create(true);});
        if(ServerMenuClient.may("rivet.studio.create") && status.isEmpty())status="dropHint";
        if(library==null || library.isEmpty())return;
        rows=Math.max(1,rows-1);
        var matches=new ArrayList<JsonObject>();
        var buttons=new ArrayList<Button>();
        for(int i=0;i<rows;i++){
            int index=i;
            var row=button(x,y+52+i*24,w,"",()->{
                if(!pending.isEmpty() || index+page>=matches.size())return;
                draft=matches.get(index+page).deepCopy();
                filter="";
                send("open");
            });
            buttons.add(UiActions.leading(UiActions.quiet(row,false)));
        }
        int yy=y+52+24*rows;
        var back=button(x,yy,w/2-2,"‹",()->{page=Math.max(0,page-rows);rebuildWidgets();});
        var next=button(x+w/2+2,yy,w/2-2,"›",()->{page+=rows;rebuildWidgets();});
        Runnable refresh=()->{
            matches.clear();
            String query=filter.strip().toLowerCase(Locale.ROOT);
            for(var entry:library){
                var item=entry.getAsJsonObject();
                if(item.get("name").getAsString().toLowerCase(Locale.ROOT).contains(query))matches.add(item);
            }
            if(page>=matches.size())page=0;
            for(int i=0;i<buttons.size();i++){
                var row=buttons.get(i);
                row.visible=i+page<matches.size();
                if(row.visible)row.setMessage(Component.literal(matches.get(i+page).get("name").getAsString()));
            }
            back.visible=next.visible=matches.size()>rows;
            back.active=page>0;
            next.active=page+rows<matches.size();
        };
        addRenderableWidget(UiFields.text(font,x,y+26,w,20,tr("search"),tr("search"),96,filter,value->{
            filter=value;page=0;refresh.run();
        }));
        refresh.run();
        labels.add(()->{
            if(matches.isEmpty())Ui.text(graphics,font,tr("noMatches"),x+8,y+58,UiKit.muted(),false);
        });
    }
    @Override protected void init() {
        labels.clear();stopScrub();desk=null;toggle=null;scrubbing=false;
        drag=target=-1;
        w=Math.min(760,width-40);
        x=(width-w)/2;
        y=UiDialog.top(height,396)+30;
        left=Math.min(220,w/3);
        rows=Math.max(2,(height-2*y-(height-2*y<216?72:48))/24);
        directing=ClientStudio.director && ClientStudio.active()!=null;
        StudioHud.INSTANCE.cancel();
        if(directing){moving=null;if(!positioning)controls();return;}
        positioning=false;
        if(draft==null) {
            commandDraft=null;fxDraft=mixDraft=null;picker=false;
            zoom=1;position="0";
            settings=inspecting=clipSelected=false;roles.clear();casting=advanced=timeline=transport=false;storyboard=null;playing=null;
            if(library==null && pending.isEmpty() && status.isEmpty()) send("list");
            projects();
            if(status.equals("error")) button(x,height-y,w,tr("retry"),()->send("list"));
            return;
        }
        if(!draft.has("scenes")) return;
        if(conflict) {
            commandDraft=null;fxDraft=mixDraft=null;picker=false;
            button(x,y,w,tr("latest"),()->send("open"));
            button(x,y+24,w,tr("copy"),()->{
                if(!pending.isEmpty()) return;
                draft.addProperty("id",UUID.randomUUID().toString());
                draft.addProperty("revision",0);
                conflict=false;
                changed();
                rebuildWidgets();
            });
            return;
        }
        moving=null;
        if(commandDraft!=null){commandForm();return;}
        if(fxDraft!=null){effectsForm();return;}
        if(mixDraft!=null){mixForm();return;}
        if(picker){mediaPicker();return;}
        if(casting){castForm();return;}
        if(storyboard!=null){rangeControls();return;}
        if(!settings && !timeline && !advanced){buildDesk();return;}
        if(settings && !timeline && !advanced)button(x+Math.min(84,w-233),y-25,74,tr("editor"),()->{settings=false;inspecting=false;rebuildWidgets();});
        button(x+w-80,y-25,80,tr(timeline||advanced?"properties":"timeline"),()->{
            if(advanced){advanced=false;shots=null;}else timeline=!timeline;
            rebuildWidgets();
        });
        if(advanced){if(shots==null)details();else cameraForm();return;}
        if(!timeline)button(x+w-155,y-25,71,tr("details"),()->{
            advanced=true;
            if(!cues().isEmpty())selectKey();
            rebuildWidgets();
        });
        if(timeline){tracks();return;}
        if(w>=460){
            var export=button(x+w-237,y-25,78,tr("export"),this::exportTemplate);
            export.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Client.tr("studio.exportHint")));
        }
        button(x,y,left-4,tr("library"),()->{
            if(dirty || !pending.isEmpty()) { due=0; return; }
            draft=null; library=null; page=0; status=""; viewer=null; position="0"; rebuildWidgets();
        });
        for(int i=0;i<rows && page+i<scenes().size();i++) {
            int index=page+i;
            var item=scenes().get(index).getAsJsonObject();
            UiActions.quiet(button(x,y+24+i*24,left-28,(index+1)+"  "+item.get("name").getAsString(),()->{
                scene=index; cue=0; position="0"; rebuildWidgets();
            }),scene==index);
        }
        pages(left-4,scenes().size());
        button(x,height-y,left-4,"+ "+tr("scene"),()->{
            if(scenes().size()>=32)return;
            scenes().add(Json.GSON.toJsonTree(new Scene(UUID.randomUUID(),tr("scene")+" "+(scenes().size()+1),4000,false,List.of())));
            scene=scenes().size()-1; cue=0; page=Math.max(0,scene-rows+1); position="0"; changed(); rebuildWidgets();
        });
        properties(x+left+4,w-left-4);
    }
    private StudioDesk desk;
    private static java.nio.file.Path layoutFile(){
        return net.minecraft.client.Minecraft.getInstance().gameDirectory.toPath().resolve("rivet/studio-layout.json");
    }
    private static boolean readFocus(){
        try{
            var file=layoutFile();
            return java.nio.file.Files.exists(file) && Json.read(file).get("focus").getAsBoolean();
        }catch(Exception invalid){return false;}
    }
    private boolean focus=readFocus();
    private void togglePanels(){
        focus=!focus;
        inspecting=false;
        try{Json.write(layoutFile(),Map.of("focus",focus));}
        catch(Exception failed){status="layoutError";}
        rebuildWidgets();
    }
    private boolean settings,inspecting,clipSelected,scrubbing;
    private long playback=-1;
    private Button toggle;
    private int playhead;
    boolean previewAudio(){return desk!=null && playback>=0 && baseline!=null;}
    Scene previewScene(){return baseline;}
    int previewTime(){return playhead;}
    boolean listing(){return !pending.isEmpty();}
    boolean mediaMissing(){return "mediaMissing".equals(status);}
    private StudioPlacement placementDrag;
    private Frame placementPreview;
    private boolean placementValid;
    private boolean placing(){return fxDraft!=null && placingEffect && !directing;}
    boolean editingWorld(){return desk!=null || placing();}
    Frame previewFrame(){
        if(placing())return placementPreview;
        return baseline==null?null:baseline.frame(playhead);
    }
    private void updatePlacement(){
        try{
            var fx=Json.GSON.fromJson(fxDraft,StudioEffect.class);
            var clip=Json.GSON.fromJson(selected(),Cue.class);
            int elapsed=Math.clamp(playhead-clip.start(),0,clip.duration()-1);
            if(clip.opacity(clip.start()+elapsed)<.1f)elapsed=clip.duration()/2;
            var samples=new ArrayList<StudioEffect.Sample>();
            if(baseline!=null){
                int at=clip.start()+elapsed;
                for(int i=0;i<baseline.cues().size();i++){
                    var other=baseline.cues().get(i);
                    if(i==cue || other.effect()==null || other.pad()!=null || other.opacity(at)<=0)continue;
                    samples.add(new StudioEffect.Sample(other.effect(),at-other.start(),other.opacity(at),other.sample(at-other.start()).color()));
                }
            }
            samples.add(new StudioEffect.Sample(fx,elapsed,1f,clip.sample(elapsed).color()));
            placementPreview=new Frame(0,"",0,0,0,null,0,"",List.copyOf(samples));
            placementValid=true;
        }catch(RuntimeException invalid){placementValid=false;}
    }
    private void refreshDesk() {
        try {
            baseline=StudioProject.decode(draft).scenes().get(scene);
            if(clipSelected && cue>=baseline.cues().size())clipSelected=false;
        }catch(RuntimeException invalid){baseline=null;}
    }
    private void seek(int ms) {
        playhead=baseline==null?0:Math.clamp(ms,0,baseline.length());
        position=Integer.toString(playhead);
    }
    private void stopScrub(){
        playback=-1;
        if(toggle!=null)toggle.setMessage(Client.tr("studio.transport"));
    }
    private void playLocal(){
        if(baseline==null)return;
        if(playback>=0){stopScrub();return;}
        if(playhead>=baseline.length())seek(0);
        playback=ClientStudio.now()-playhead;
        toggle.setMessage(Client.tr("studio.pause"));
    }
    private void chooseScene(int index){
        scene=index;cue=0;position="0";clipSelected=false;zoom=1;inspecting=false;rebuildWidgets();
    }
    private void newScene(){
        if(scenes().size()>=32)return;
        scenes().add(Json.GSON.toJsonTree(new Scene(UUID.randomUUID(),tr("scene")+" "+(scenes().size()+1),4000,false,List.of())));
        page=Math.max(0,scenes().size()-rows);changed();chooseScene(scenes().size()-1);
    }
    private void library(){
        if(dirty || !pending.isEmpty()) { due=0; return; }
        draft=null;library=null;page=0;status="";viewer=null;position="0";settings=false;rebuildWidgets();
    }
    private void inspectClip(int i) {
        cue=i;clipSelected=true;
        if(desk!=null && !desk.wide)inspecting=true;
        rebuildWidgets();
    }
    private void buildDesk(){
        desk=new StudioDesk(width,height,cues().size(),focus);
        var d=desk;
        rows=d.sceneRows;
        page=Math.clamp(page,0,Math.max(0,scenes().size()-rows));
        refreshDesk();
        try {seek(Integer.parseInt(position));}catch(NumberFormatException bad){seek(0);}
        span=baseline==null?1:Math.max(1,baseline.length()/zoom);
        viewStart=baseline==null?0:Math.clamp(playhead-span/2,0,baseline.length()-span);
        trackWidth=d.scaleW;
        firstTrack=cue/d.laneCount*d.laneCount;
        if(overlay()){inspector();return;}
        int top=(d.header-20)/2;
        UiActions.quiet(button(6,top,Math.min(96,d.rail-(d.shortWindow?32:12)),d.shortWindow?tr("library"):"Rivet Studio",this::library),false)
            .setTooltip(net.minecraft.client.gui.components.Tooltip.create(Client.tr("studio.library")));
        int command=width<400?54:88;
        int setup=width<400?82:88;
        button(width-command-setup-12,top,setup,tr("setup"),()->{settings=true;rebuildWidgets();});
        button(width-command-8,top,command,tr("console"),()->{casting=true;rebuildWidgets();});
        addRenderableWidget(UiActions.tool(Client.tr(focus?"studio.showPanels":"studio.hidePanels"),
            focus?UiIcons.EYE_OFF:UiIcons.EYE,d.shortWindow?d.rail-22:d.monitorEnd-20,d.shortWindow?top:d.header+2,this::togglePanels));
        if(!focus)sceneButtons(d);
        int a=d.monitorX,r=d.monitorEnd;
        toggle=button(a,d.transport,58,tr("transport"),this::playLocal);
        UiActions.style(toggle,UiActions.Tone.PRIMARY,"");
        int preview=width<=365?62:78;
        button(r-preview,d.transport,preview,tr("preview"),()->{
            viewer=null;
            if(baseline!=null && playhead>=baseline.length())seek(0);
            if(dirty){playWhenSaved=true;send("save");}else send("play");
        });
        deskTools(d);
    }
    private void sceneButtons(StudioDesk d){
        for(int i=0;i<rows && page+i<scenes().size();i++) {
            int index=page+i;
            String name=scenes().get(index).getAsJsonObject().get("name").getAsString();
            var b=button(6,d.sceneY+d.sceneH*i,d.rail-34,name,()->chooseScene(index));
            UiActions.leading(UiActions.quiet(b,scene==index));
            if(font.width(name)>d.rail-48)b.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(name)));
        }
        if(scenes().size()>rows){
            int half=(d.rail-16)/2;
            button(6,d.deck-48,half,"‹",()->{page=Math.max(0,page-rows);rebuildWidgets();});
            button(10+half,d.deck-48,half,"›",()->{page=Math.min(scenes().size()-rows,page+rows);rebuildWidgets();});
        }
        button(6,d.deck-24,d.rail-12,tr("addScene"),this::newScene);
    }
    private JsonObject fxDraft;
    private boolean placingEffect;
    private StudioPlacement beginPlacement(StudioPoint point,double mx,double my){
        var camera=minecraft.gameRenderer.getMainCamera();
        var delta=new net.minecraft.world.phys.Vec3(point.x(),point.y(),point.z()).subtract(camera.getPosition());
        double depth=delta.dot(new net.minecraft.world.phys.Vec3(camera.getLookVector()));
        if(depth<.1 || height<1)return null;
        var left=camera.getLeftVector();
        var up=camera.getUpVector();
        return new StudioPlacement(mx,my,point,new StudioPlacement.Axis(-left.x,-left.y,-left.z),
            new StudioPlacement.Axis(up.x,up.y,up.z),depth*2*Math.tan(Math.toRadians(minecraft.options.fov().get())*.5)/height);
    }
    private void placeAhead(JsonObject data){
        var camera=minecraft.gameRenderer.getMainCamera();
        var point=camera.getPosition().add(new net.minecraft.world.phys.Vec3(camera.getLookVector()).scale(18));
        data.add("anchor",Json.GSON.toJsonTree(new StudioPoint(minecraft.level.dimension().location().toString(),
            Math.round(point.x*100)/100d,Math.round(point.y*100)/100d,Math.round(point.z*100)/100d)));
        double yaw=Math.round(Math.IEEEremainder(camera.getYRot(),360)*10)/10d;
        data.add("transform",Json.GSON.toJsonTree(new StudioEffect.Transform(12,12,yaw,Math.round(camera.getXRot()*10)/10d,0)));
    }
    private void spatialField(int xx,int yy,int width,JsonObject data,String name){
        field(xx,yy,width,"fx."+name,data.get(name).getAsString(),16,value->{
            data.addProperty(name,value);updatePlacement();
        });
    }
    private void effectsForm(){
        w=Math.min(w,placingEffect?816:364);x=(width-w)/2;
        int half=(w-4)/2;
        int footer,actions=half;
        if(placingEffect){
            updatePlacement();
            int cols=w>=560?8:4;
            int cell=(w+4)/cols;
            footer=height-30;
            y=footer-36*(8/cols)-2;
            String[] keys={"x","y","z","width","height","yaw","pitch","roll"};
            for(int i=0;i<keys.length;i++){
                var target=fxDraft.getAsJsonObject(i<3?"anchor":"transform");
                spatialField(x+i%cols*cell,y+10+i/cols*36,cell-4,target,keys[i]);
            }
            actions=(w-12)/4;
            button(x,footer,actions,tr("fxAhead"),()->{placeAhead(fxDraft);rebuildWidgets();});
            button(x+actions+4,footer,actions,tr("fxDesign"),()->{placingEffect=false;rebuildWidgets();});
        }else{
            y=UiDialog.top(height,228)+30;
            footer=y+136;
            effectStyles((w-12)/4,half);
        }
        button(x+w-2*actions-4,footer,actions,tr("cancelMix"),this::onClose);
        UiActions.style(button(x+w-actions,footer,actions,tr("applyMix"),()->{
            try{
                var effect=Json.GSON.fromJson(fxDraft,StudioEffect.class);
                selected().add("effect",Json.GSON.toJsonTree(effect));
                fxDraft=null;placementPreview=null;changed();rebuildWidgets();
            }catch(RuntimeException invalid){status="invalid";}
        }),UiActions.Tone.PRIMARY,"");
    }
    private void effectStyles(int cell,int half){
        for(var type:StudioEffect.Type.values()){
            if(type==StudioEffect.Type.PACKAGE || type.screenOnly())continue;
            int i=type.ordinal();
            UiActions.quiet(button(x+(cell+4)*(i%4),y+24*(i/4),cell,tr("fx."+type.name()),()->{
                fxDraft.addProperty("type",type.name());rebuildWidgets();
            }),type.name().equals(fxDraft.get("type").getAsString()));
        }
        boolean world=fxDraft.has("anchor");
        if(world)button(x,y+84,half,tr("fxPlacement"),()->{
            if(!fxDraft.has("transform"))fxDraft.add("transform",Json.GSON.toJsonTree(Json.GSON.fromJson(fxDraft,StudioEffect.class).placement()));
            placingEffect=true;rebuildWidgets();
        });
        else field(x,y+84,half,"fxSize",fxDraft.get("size").getAsString(),3,value->fxDraft.addProperty("size",value));
        button(x+half+4,y+84,half,tr(world?"fxWorld":"fxScreen"),()->{
            if(world){fxDraft.remove("anchor");fxDraft.remove("transform");}
            else placeAhead(fxDraft);
            rebuildWidgets();
        }).setTooltip(net.minecraft.client.gui.components.Tooltip.create(Client.tr("studio.fxHint")));
        String audience=fxDraft.has("audience")?fxDraft.get("audience").getAsString():"fxAll";
        button(x,y+108,w,tr("fxAudience")+" · "+tr(audience),()->{
            var roles=StudioCast.Role.values();
            int next=fxDraft.has("audience")?StudioCast.Role.valueOf(audience).ordinal()+1:0;
            if(next==roles.length)fxDraft.remove("audience");
            else fxDraft.addProperty("audience",roles[next].name());
            rebuildWidgets();
        });
    }
    private JsonObject mixDraft;
    private void mixForm(){
        w=Math.min(w,340);x=(width-w)/2;
        y=UiDialog.top(height,196)+30;
        int half=(w-4)/2;
        field(x,y+12,half,"volume",mixDraft.get("gain").getAsString(),3,value->mixDraft.addProperty("gain",value));
        boolean speech=mixDraft.get("speech").getAsBoolean();
        boolean loop=mixDraft.get("repeat").getAsBoolean();
        button(x+half+4,y+12,half,tr(speech?"speech":"music"),()->{
            mixDraft.addProperty("speech",!speech);rebuildWidgets();
        });
        button(x,y+36,half,tr(loop?"loopOn":"loopOff"),()->{
            mixDraft.addProperty("repeat",!loop);rebuildWidgets();
        });
        button(x+half+4,y+36,half,tr(mixDraft.has("origin")?"atSource":"inHead"),()->{
            if(mixDraft.has("origin"))mixDraft.remove("origin");
            else{
                var pose=StudioCamera.body();
                mixDraft.add("origin",Json.GSON.toJsonTree(new StudioPoint(
                    minecraft.level.dimension().location().toString(),pose.x(),pose.y(),pose.z())));
            }
            rebuildWidgets();
        }).setTooltip(net.minecraft.client.gui.components.Tooltip.create(Client.tr("studio.originHint")));
        field(x,y+72,w,"caption",mixDraft.get("caption").getAsString(),160,value->mixDraft.addProperty("caption",value));
        button(x,y+106,half,tr("cancelMix"),this::onClose);
        UiActions.style(button(x+half+4,y+106,half,tr("applyMix"),()->{
            try{
                var value=Json.GSON.toJsonTree(Json.GSON.fromJson(mixDraft,StudioMix.class));
                var copy=draft.deepCopy();
                copy.getAsJsonArray("scenes").get(scene).getAsJsonObject().getAsJsonArray("cues").get(cue).getAsJsonObject().add("mix",value);
                StudioProject.decode(copy);
                draft=copy;mixDraft=null;changed();rebuildWidgets();
            }catch(RuntimeException invalid){status="invalid";}
        }),UiActions.Tone.PRIMARY,"");
    }
    private boolean picker;
    private String[] catalog;
    private int mediaPage;
    private String fileName;
    private StudioAsset reload;
    private final Set<StudioAsset> requested=new HashSet<>();
    private boolean mayBrowse(){
        return ServerMenuClient.supports("studio-audio") && ServerMenuClient.supports("studio-images") && ServerMenuClient.may("rivet.studio.assets");
    }
    private void browse(){
        if(!pending.isEmpty())return;
        picker=true;mediaPage=0;catalog=null;reload=null;
        if(!dirty){send("catalog");status="preparing";}
        else {due=0;send("save");}
        rebuildWidgets();
    }
    private void mediaPicker(){
        w=Math.min(w,360);x=(width-w)/2;
        rows=Math.max(1,(height-2*y-54)/24);
        button(x,height-y,w,tr("editor"),this::onClose);
        if(catalog==null)return;
        if(catalog.length==0){
            labels.add(()->Ui.text(graphics,font,UiKit.fit(font,tr("emptyMedia"),w),x,y+8,UiKit.muted(),false));
            return;
        }
        for(int i=0;i<rows && i+mediaPage<catalog.length;i++){
            String name=catalog[mediaPage+i];
            UiActions.leading(button(x,y+24*i,w,name,()->{
                if(!pending.isEmpty())return;
                fileName=name;status="preparing";send("image");
            }));
        }
        if(catalog.length>rows){
            button(x,height-y-24,w/2-2,"‹",()->{mediaPage=Math.max(0,mediaPage-rows);rebuildWidgets();}).active=mediaPage>0;
            button(x+w/2+2,height-y-24,w/2-2,"›",()->{mediaPage+=rows;rebuildWidgets();}).active=mediaPage+rows<catalog.length;
        }
    }
    private void addAsset(StudioAsset image){
        var items=cues();
        if(items.size()>=48)return;
        int length=current().get("length").getAsInt();
        int at=Math.min(playhead,length-100);
        items.add(Json.GSON.toJsonTree(new Cue(UUID.randomUUID(),image.audio()?Kind.SOUND:Kind.IMAGE,at,length-at,"",null,null,null,null,null,image)));
        try{StudioProject.decode(draft);}
        catch(RuntimeException over){items.remove(items.size()-1);status="invalid";return;}
        cue=items.size()-1;clipSelected=true;changed();
    }
    private String commandDraft;
    private boolean replacingCommand,liveRequested;
    private boolean mayCommand(){
        return ServerMenuClient.supports("studio-commands") && ServerMenuClient.may("rivet.studio.execute")
            && ServerMenuClient.may("rivet.studio.direct");
    }
    private void commandForm(){
        w=Math.min(w,440);x=(width-w)/2;y=UiDialog.top(height,196)+30;
        int n=(w-8)/3;
        var line=UiFields.text(font,x,y+4,w,20,tr("command"),"/time set night",StudioCommand.MAX_LINE+1,commandDraft,s->commandDraft=s);
        addRenderableWidget(line);setInitialFocus(line);
        String[] examples={"/time set night","/weather clear","/say "+tr("welcome"),"/effect give @a minecraft:glowing 5 0 true",
            "/scoreboard players add @a points 1","/give @a minecraft:gold_ingot 1"};
        String[] names={"timeAction","weatherAction","chatAction","glowAction","scoreAction","giftAction"};
        for(int i=0;i<names.length;i++){
            int index=i;
            button(x+i%3*(n+4),y+32+i/3*24,n,tr(names[i]),()->{
                line.setValue(examples[index]);setFocused(line);
            }).setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(examples[i])));
        }
        int half=(w-4)/2;
        button(x,y+110,half,tr("cancelMix"),this::onClose);
        UiActions.style(button(x+half+4,y+110,half,tr("applyMix"),()->{
            try{
                var action=StudioCommand.parse(commandDraft);
                var copy=draft.deepCopy();
                var sceneData=copy.getAsJsonArray("scenes").get(scene).getAsJsonObject();
                var clips=sceneData.getAsJsonArray("cues");
                if(replacingCommand)clips.get(cue).getAsJsonObject().add("command",Json.GSON.toJsonTree(action));
                else{
                    int length=sceneData.get("length").getAsInt(),at=Math.min(playhead,length-100);
                    clips.add(Json.GSON.toJsonTree(Cue.action(at,Math.min(1500,length-at),action)));
                }
                StudioProject.decode(copy);
                if(!replacingCommand)cue=clips.size()-1;
                commandDraft=null;draft=copy;clipSelected=true;changed();rebuildWidgets();
            }catch(RuntimeException invalid){UiFields.issue(line,tr("commandInvalid"));}
        }),UiActions.Tone.PRIMARY,"");
        labels.add(()->{
            UiTypography.draw(graphics,font,tr("command"),x,y-16,w,UiTypography.Role.SECTION);
            Ui.text(graphics,font,UiKit.fit(font,tr("commandHint"),w),x,y+82,UiKit.muted(),false);
            Ui.text(graphics,font,UiKit.fit(font,tr("commandTargets"),w),x,y+95,UiKit.muted(),false);
        });
    }
    private void deskTools(StudioDesk d){
        int yy=d.deck+3;
        UiActions.style(button(6,yy,66,"+ "+tr("addTitle"),()->add(Kind.TITLE)),UiActions.Tone.NORMAL,UiIcons.PLUS);
        UiActions.style(button(76,yy,98,"+ "+tr("addFade"),()->add(Kind.FADE)),UiActions.Tone.NORMAL,UiIcons.PLUS);
        int next=178;
        if(ServerMenuClient.supports("studio-fx")){
            button(next,yy,30,"FX",()->add(Kind.EFFECT)).setTooltip(net.minecraft.client.gui.components.Tooltip.create(Client.tr("studio.effect")));
            next+=34;
        }
        if(mayBrowse()){
            if(width>=460){
                button(next,yy,72,tr("media"),this::browse);
                next+=76;
            }else{
                addRenderableWidget(UiActions.tool(Client.tr("studio.media"),UiIcons.CHEST,next,yy,this::browse));
                next+=24;
            }
        }
        if(mayCommand() && width>=next+136){
            int space=width>=530?76:24;
            button(next,yy,space,space==24?"/":tr("command"),()->{
                replacingCommand=false;commandDraft="";rebuildWidgets();
            }).setTooltip(net.minecraft.client.gui.components.Tooltip.create(Client.tr("studio.command")));
            next+=space+4;
        }
        if(!d.wide){
            int size=Math.min(80,width-next-86);
            if(size<60){size=20;addRenderableWidget(UiActions.tool(Client.tr("studio.properties"),UiIcons.BRUSH,next,yy,()->{inspecting=true;rebuildWidgets();}));}
            else button(next,yy,size,tr("properties"),()->{inspecting=true;rebuildWidgets();});
            next+=size+4;
        }
        if(width>=next+278){
            int undoX=next;
            button(undoX,yy,66,tr("undo"),()->restore(false)).active=history.available(false);
            button(undoX+70,yy,66,tr("redo"),()->restore(true)).active=history.available(true);
        }
        if(width>=next+142){
            button(width-138,yy,24,"−",()->{zoom/=2;rebuildWidgets();}).active=zoom>1;
            button(width-110,yy,24,"+",()->{zoom*=2;rebuildWidgets();}).active=zoom<64;
        }
        button(width-82,yy,76,tr("tracks"),()->{timeline=true;rebuildWidgets();});
        for(int i=0;i<d.laneCount && firstTrack+i<cues().size();i++){
            int index=firstTrack+i;
            var item=cues().get(index).getAsJsonObject();
            String label=(index+1)+"   "+tr(item.has("effect")?"fx."+item.getAsJsonObject("effect").get("type").getAsString():item.get("kind").getAsString().toLowerCase(Locale.ROOT));
            UiActions.leading(UiActions.quiet(button(6,d.lanes+i*24,d.rail-12,label,()->inspectClip(index)),index==cue && clipSelected));
        }
        if(cues().size()>d.laneCount){
            button(6,d.ruler-2,d.rail-12,tr("more"),()->{cue=(firstTrack+d.laneCount)%cues().size();rebuildWidgets();});
        }
        if(d.wide)inspector();
    }
    private void inspector(){
        var d=desk;
        int iw=d.wide?d.inspector:Math.min(width-16,204);
        int a=width-iw+10,b=d.header+36,n=iw-20;
        if(!d.wide){
            if(!inspecting)return;
            b=36;
            button(width-36,4,26,"×",()->{inspecting=false;rebuildWidgets();});
        }
        if(clipSelected && !cues().isEmpty()){
            var item=selected();
            boolean lock=item.has("locked");
            int first=children().size();
            if(item.has("command")){
                var line="/"+item.getAsJsonObject("command").get("line").getAsString();
                button(a,b,n,UiKit.fit(font,line,n-12),()->{
                    replacingCommand=true;commandDraft=line;rebuildWidgets();
                }).setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(line)));
                b+=28;
            }
            if(item.has("effect")){
                var effect=item.getAsJsonObject("effect");
                button(a,b,n,tr("fx."+effect.get("type").getAsString()),()->{
                    fxDraft=effect.deepCopy();placingEffect=false;rebuildWidgets();
                });
                b+=28;
            }
            if(item.has("image") || item.has("sound")){
                var image=Json.GSON.fromJson(item.get(item.has("sound")?"sound":"image"),StudioAsset.class);
                String size=image.audio()?image.rate()+" Hz · "+StudioDesk.time((int)((image.size()-44)*500L/image.rate())):image.width()+" × "+image.height();
                int top=b;
                labels.add(()->{
                    Ui.text(graphics,font,UiKit.fit(font,image.name(),n),a,top,UiKit.text(),false);
                    Ui.text(graphics,font,StudioTextures.ready(image)?size:tr("mediaMissing"),a,top+14,UiKit.muted(),false);
                });
                b+=34;
            }
            if(item.get("kind").getAsString().equals("TITLE")){
                property(a,b+10,n,"text",item,"text",160);b+=38;
            }
            int half=(n-4)/2;
            property(a,b+10,item.has("command")?n:half,"start",item,"start",7);
            if(!item.has("command"))property(a+half+4,b+10,half,"duration",item,"duration",7);
            if(item.has("sound"))button(a,b+36,half,tr("mixer"),()->{
                mixDraft=item.has("mix")?item.getAsJsonObject("mix").deepCopy():Json.GSON.toJsonTree(StudioMix.DEFAULT).getAsJsonObject();
                rebuildWidgets();
            });
            if(item.has("command"))button(a,b+36,n,tr(item.has("disabled")?"enableAction":"disableAction"),()->editClip("disabled"));
            else button(item.has("sound")?a+half+4:a,b+36,item.has("sound")?half:n,tr("details"),()->{advanced=true;selectKey();rebuildWidgets();});
            button(a,b+60,half,tr("duplicate"),()->editClip("duplicate"));
            button(a+half+4,b+60,half,tr("delete"),()->{
                cues().remove(cue);cue=0;clipSelected=false;changed();rebuildWidgets();
            });
            if(lock)for(int i=first;i<children().size();i++)
                if(children().get(i) instanceof net.minecraft.client.gui.components.AbstractWidget widget)widget.active=false;
            button(a,b+84,n,tr(lock?"unlock":"lock"),()->editClip("locked"));
        }else{
            property(a,b+10,n,"scene",current(),"name",64);
            property(a,b+48,n,"length",current(),"length",7);
            boolean manual=current().get("manual").getAsBoolean();
            button(a,b+72,n,tr(manual?"manual":"auto"),()->{
                current().addProperty("manual",!manual);changed();rebuildWidgets();
            });
            button(a,b+96,n,tr("camera"),()->{
                try {shots=new StudioShots(baseline.camera(),playhead);advanced=true;rebuildWidgets();}
                catch(RuntimeException invalid){status="invalid";}
            }).active=ServerMenuClient.may("rivet.studio.cameras");
            button(a,b+120,n,tr("duplicateScene"),this::duplicateScene);
            button(a,b+144,n,tr(current().has("cinematic")?"cinemaOn":"cinemaOff"),()->{
                if(current().has("cinematic"))current().remove("cinematic");
                else current().addProperty("cinematic",true);
                changed();rebuildWidgets();
            }).setTooltip(net.minecraft.client.gui.components.Tooltip.create(Client.tr("studio.cinemaHint")));
        }
    }
    private boolean overlay(){return desk!=null && inspecting && !desk.wide;}
    private void deskPaint(GuiGraphics g){
        var d=desk;
        var data=moving==null?baseline:moving;
        int head=(d.header-10)/2;
        int room=width-(width<400?152:192)-d.rail;
        UiTypography.draw(g,font,draft.get("name").getAsString(),d.rail+8,head,room-(room>215?104:12),UiTypography.Role.PAGE);
        if(!status.isEmpty() && !status.equals("saved") && !status.equals("saving")){
            UiKit.surface(g,d.rail,0,room,d.header-1,UiKit.surface(UiKit.Surface.PANEL));
            Ui.text(g,font,UiKit.fit(font,statusText(),room-12),d.rail+8,head,UiKit.accent(),false);
        }else if(room>215 && !status.isEmpty())Ui.text(g,font,tr(status),width-282,head,UiKit.muted(),false);
        if(!focus){
            UiTypography.draw(g,font,tr("scenes"),10,d.header+9,d.rail-20,UiTypography.Role.SECTION);
            for(int i=0;i<rows && i+page<scenes().size();i++){
                int yy=d.sceneY+d.sceneH*i;
                UiDragHandle.draw(g,d.rail-28,yy-2,drag==i+page);
                if(d.sceneH>=36){
                    var item=scenes().get(i+page).getAsJsonObject();
                    String time=item.get("length").getAsString();
                    if(time.matches("[0-9]{1,7}"))time=StudioDesk.time(Integer.parseInt(time));
                    String meta=time+(item.get("manual").getAsBoolean()?"  ·  "+tr("wait"):"");
                    Ui.text(g,font,UiKit.fit(font,meta,d.rail-18),12,yy+22,UiKit.muted(),false);
                }
            }
            if(target>=0)UiKit.surface(g,8,d.sceneY+(target-page)*d.sceneH-2,d.rail-16,2,UiKit.accent());
        }
        if(!d.shortWindow)UiTypography.draw(g,font,(scene+1)+"  /  "+current().get("name").getAsString(),
            d.monitorX,d.header+7,d.monitorEnd-d.monitorX-24,UiTypography.Role.TITLE);
        if(data!=null) {
            d.monitor(g,data,playhead);
            d.drawTimeline(g,font,data,viewStart,span,playhead,clipSelected?cue:-1,firstTrack);
            int roomTime=d.monitorEnd-d.monitorX-148;
            String time=StudioDesk.time(playhead)+(roomTime>112?"  /  "+StudioDesk.time(data.length()):"");
            if(roomTime>30)Ui.text(g,font,UiKit.fit(font,time,roomTime),d.monitorX+64,d.transport+5,UiKit.muted(),false);
        }
        if(cues().isEmpty())Ui.text(g,font,UiKit.fit(font,tr("empty"),d.scaleW-12),d.scaleX+6,d.lanes+6,UiKit.muted(),false);
        if(cues().size()<=d.laneCount)UiTypography.draw(g,font,tr("timeline"),10,d.ruler+1,d.rail-14,UiTypography.Role.SECTION);
        if(d.wide){
            int a=width-(d.wide?d.inspector:Math.min(width-16,204));
            UiTypography.draw(g,font,tr(clipSelected?"clip":"scene"),a+10,d.header+10,width-a-48,UiTypography.Role.SECTION);
        }
    }
    private boolean clickDesk(double mx,double my){
        if(overlay())return false;
        var d=desk;
        if(!focus && mx>=d.rail-28 && mx<d.rail && row(mx,my)>=0){drag=row(mx,my);return true;}
        if(baseline==null || mx<d.scaleX || mx>=d.scaleX+d.scaleW || my<d.ruler || my>=height-8)return false;
        stopScrub();
        setFocused(null);
        int i=firstTrack+(int)(my-d.lanes)/24;
        if(my>=d.lanes && i<baseline.cues().size()){
            var item=baseline.cues().get(i);
            int a=d.pixel(item.start(),viewStart,span),b=d.pixel(item.start()+item.duration(),viewStart,span);
            if(mx>=a && mx<Math.max(b,a+7)){
                cue=i;clipSelected=true;grab=(int)mx;
                grip=b-a<14?StudioTimeline.Grip.BODY:mx<a+5?StudioTimeline.Grip.START:
                    mx>=b-5?StudioTimeline.Grip.END:StudioTimeline.Grip.BODY;
                moving=baseline;
                return true;
            }
        }
        scrubbing=true;seek(viewStart+(int)((mx-d.scaleX)*span/d.scaleW));return true;
    }
    private void pages(int width,int size) {
        if(size<=rows)return;
        int yy=y+24+24*rows;
        button(x,yy,width/2-2,"‹",()->{page=Math.max(0,page-rows);rebuildWidgets();});
        button(x+width/2+2,yy,width/2-2,"›",()->{page=Math.min(size-rows,page+rows);rebuildWidgets();});
    }
    private void properties(int a,int width) {
        int half=(width-4)/2,b=a+half+4;
        boolean compact=height-2*y<216;
        if(compact)button(x,height-y-24,left-4,tr(transport?"properties":"transport"),()->{transport=!transport;rebuildWidgets();});
        if(!compact || !transport){
        property(a,y+10,half,"project",draft,"name",96);
        property(b,y+10,half,"scene",current(),"name",64);
        property(a,y+44,half,"length",current(),"length",7);
        boolean manual=current().get("manual").getAsBoolean();
        button(b,y+44,half,tr(manual?"manual":"auto"),()->{
            current().addProperty("manual",!manual);changed();rebuildWidgets();
        });
        button(a,y+68,half,"+ "+tr("title"),()->add(Kind.TITLE));
        button(b,y+68,half,"+ "+tr("fade"),()->add(Kind.FADE));
        if(!cues().isEmpty()) {
            var item=selected();
            int first=children().size();
            boolean title=item.get("kind").getAsString().equals("TITLE");
            button(a,y+92,half,(cue+1)+"/"+cues().size()+" "+tr(item.get("kind").getAsString().toLowerCase(Locale.ROOT)),()->{
                cue=(cue+1)%cues().size();rebuildWidgets();
            });
            button(b,y+92,half,tr("delete"),()->{cues().remove(cue);cue=0;changed();rebuildWidgets();});
            property(a,y+126,half,"start",item,"start",7);
            property(b,y+126,half,"duration",item,"duration",7);
            if(title) property(a,y+160,width,"text",item,"text",160);
            if(item.has("locked"))for(int i=first+1;i<children().size();i++)
                if(children().get(i) instanceof net.minecraft.client.gui.components.AbstractWidget widget)widget.active=false;
        }
        if(compact)return;
        }
        int yy=compact?y+42:height-y;
        field(a,yy-24,half,"from",position,7,s->position=s);
        var other=viewer==null?null:minecraft.getConnection().getPlayerInfo(viewer);
        button(b,yy-24,half,other==null?tr("solo"):"+ "+other.getProfile().getName(),()->{
            var ids=minecraft.getConnection().getOnlinePlayers().stream().map(p->p.getProfile().getId())
                .filter(id->!id.equals(minecraft.player.getUUID())).sorted().toList();
            int i=viewer==null?0:ids.indexOf(viewer)+1;
            viewer=i<ids.size()?ids.get(i):null;rebuildWidgets();
        });
        button(a,yy,half,tr("save"),()->{if(dirty)send("save");});
        UiActions.style(button(b,yy,half,tr(viewer==null?"preview":"play"),()->{
            if(dirty){send("save");return;}
            if(viewer==null || minecraft.getConnection().getPlayerInfo(viewer)!=null)send("play");
        }),UiActions.Tone.PRIMARY,"");
    }
    private void add(Kind kind) {
        if(cues().size()>=48)return;
        if(!current().get("length").getAsString().matches("[0-9]{1,7}")){status="invalid";return;}
        int length=current().get("length").getAsInt();
        if(length<100 || length>StudioSequence.MAX_TIME)return;
        int offset=desk==null?0:Math.min(playhead,length-100);
        cues().add(Json.GSON.toJsonTree(new Cue(UUID.randomUUID(),kind,offset,length-offset,kind==Kind.TITLE?tr("title"):"")));
        cue=cues().size()-1;clipSelected=true;
        if(kind==Kind.EFFECT){
            placeAhead(selected().getAsJsonObject("effect"));
            inspecting=true;
        }
        changed();rebuildWidgets();
    }
    private Scene storyboard;
    private StudioRange playing;
    private int cursor,in,out;
    private long started;
    private boolean repeat;
    private void inspectRange() {
        try {
            storyboard=StudioProject.decode(draft).scenes().get(scene);
            cursor=Math.clamp(Integer.parseInt(position),0,storyboard.length());
            in=0;out=storyboard.length();playing=null;repeat=false;
            rebuildWidgets();
        } catch(RuntimeException bad){status="invalid";}
    }
    private void step(int delta) {
        playing=null;
        cursor=Math.clamp(cursor+delta,0,storyboard.length());
        rebuildWidgets();
    }
    private void rangeControls() {
        int n=(w-12)/4;
        button(x,y,n,"− 50 ms",()->step(-50));
        button(x+n+4,y,n,"+ 50 ms",()->step(50));
        button(x+2*n+8,y,n,tr("in")+" "+in,()->{in=cursor;step(0);}).active=cursor<out;
        button(x+3*n+12,y,n,tr("out")+" "+out,()->{out=cursor;step(0);}).active=cursor>in;
        int bottom=height-y;
        button(x,bottom,n,tr(repeat?"loopOn":"loopOff"),()->{repeat=!repeat;step(0);});
        button(x+n+4,bottom,n,tr(playing==null?"preview":"pause"),()->{
            if(playing==null){
                playing=new StudioRange(in,out,repeat);
                started=ClientStudio.now()-(cursor>=in && cursor<out?cursor-in:0);
                rebuildWidgets();
            }else step(0);
        });
        button(x+2*n+8,bottom,n,tr("lead"),()->{
            int from=Math.max(0,cursor-2000);
            playing=new StudioRange(from,storyboard.length(),false);
            started=ClientStudio.now();rebuildWidgets();
        });
        button(x+3*n+12,bottom,n,tr("apply"),()->{
            position=Integer.toString(cursor);storyboard=null;playing=null;advanced=false;rebuildWidgets();
        });
    }
    private void drawRange(GuiGraphics g) {
        int top=y+24,bottom=height-y-28;
        var frame=storyboard.frame(cursor);
        UiKit.plate(g,x,top,w,bottom-top,UiKit.surface(UiKit.Surface.INPUT));
        StudioFrame.draw(g,frame,x,top,w,bottom-top);
        int a=x+(int)((long)w*in/storyboard.length());
        int b=x+(int)((long)w*out/storyboard.length());
        int p=x+(int)((long)w*cursor/storyboard.length());
        UiKit.surface(g,x,bottom+6,w,4,UiKit.border());
        UiKit.surface(g,a,bottom+6,b-a,4,UiKit.accent());
        UiKit.surface(g,p-1,bottom+3,2,10,UiKit.text());
        Ui.text(g,font,cursor+" / "+storyboard.length()+" ms",x,bottom+15,UiKit.muted(),false);
    }
    private StudioShots shots;
    private boolean playWhenSaved;
    String capture(StudioPath.Pose pose) {
        try {
            int length=current().get("length").getAsInt();
            int ms=Integer.parseInt(shots.values[0]);
            if(shots.points.containsKey(ms) || !shots.dimension.equals(minecraft.level.dimension().location().toString()))
                return tr("occupied");
            shots.pose(pose);
            var path=shots.edit(false,length);
            current().add("camera",Json.GSON.toJsonTree(path));
            shots.values[0]=Integer.toString(Math.min(length-path.returnMs(),ms+2000));
            changed();send("save");
            return tr("nextShot")+" "+path.shots().size();
        } catch(RuntimeException invalid) {return tr("invalid");}
    }
    void previewFlight() {
        viewer=null;position="0";advanced=false;shots=null;
        playWhenSaved=true;
        rebuildWidgets();
    }
    private void updateShot(boolean remove) {
        try {
            var path=shots.edit(remove,current().get("length").getAsInt());
            if(shots.confirm==null) {
                if(path==null)current().remove("camera");
                else current().add("camera",Json.GSON.toJsonTree(path));
                changed();
            }
            rebuildWidgets();
        } catch(RuntimeException invalid) {status="invalid";}
    }
    private void cameraForm() {
        int n=(w-8)/3;
        String[] names={"start","X","Y","Z","Yaw","Pitch","Roll","FOV","return"};
        for(int i=0;i<names.length;i++) {
            int field=i;
            field(x+(i%3)*(n+4),y+11+i/3*35,n,names[i],shots.values[i],26,s->{
                shots.values[field]=s;shots.confirm=null;
            });
        }
        button(x,y+105,n,tr("body"),()->{
            if(!minecraft.level.dimension().location().toString().equals(shots.dimension)){status="invalid";return;}
            shots.pose(StudioCamera.body());rebuildWidgets();
        });
        button(x+n+4,y+105,n,tr("nextShot")+" · "+shots.points.size(),()->{
            try{shots.next();rebuildWidgets();}catch(NumberFormatException bad){status="invalid";}
        }).active=!shots.points.isEmpty();
        button(x+2*n+8,y+105,n,tr("delete"),()->updateShot(true)).active=!shots.points.isEmpty();
        int bottom=height-y;
        button(x,bottom-24,w,tr("flight"),()->minecraft.setScreen(new StudioFlight(this)));
        button(x,bottom,n,tr("properties"),()->{shots=null;advanced=false;rebuildWidgets();});
        button(x+n+4,bottom,2*n+4,tr(shots.confirm==null?"shot":"confirm"),()->updateShot(false));
    }
    private boolean advanced, transport;
    private String keyTime="0", keyColor="FFFFFF", keyAlpha="100";
    private Curve curve=Curve.LINEAR;

    private void selectKey() {
        try {
            var c=StudioProject.decode(draft).scenes().get(scene).cues().get(cue);
            int t=Math.clamp(Integer.parseInt(position)-c.start(),0,c.duration());
            setKeyFields(c.sample(t));
            keyTime=Integer.toString(t);
        } catch(RuntimeException invalid) {status="invalid";}
    }
    private void setKeyFields(Key key) {
        keyTime=Integer.toString(key.ms());
        keyAlpha=Integer.toString(key.opacity());
        keyColor=String.format("%06X",key.color());
        curve=key.curve();
    }
    private void changeKey(boolean remove) {
        try {
            var c=StudioProject.decode(draft).scenes().get(scene).cues().get(cue);
            if(Boolean.TRUE.equals(c.locked()))return;
            int time=Integer.parseInt(keyTime);
            var keys=new TreeMap<Integer,Key>();
            if(c.keys()!=null)for(var key:c.keys())keys.put(key.ms(),key);
            if(remove)keys.remove(time);
            else {
                if(time>c.duration() || !keyColor.matches("[0-9A-Fa-f]{6}"))throw new IllegalArgumentException();
                keys.put(time,new Key(time,Integer.parseInt(keyAlpha),Integer.parseInt(keyColor,16),curve));
            }
            var item=selected().deepCopy();
            if(keys.isEmpty())item.remove("keys");
            else item.add("keys",Json.GSON.toJsonTree(keys.values()));
            var candidate=draft.deepCopy();
            candidate.getAsJsonArray("scenes").get(scene).getAsJsonObject().getAsJsonArray("cues").set(cue,item);
            StudioProject.decode(candidate);
            draft=candidate;
            changed();
            rebuildWidgets();
        } catch(RuntimeException invalid){status="invalid";}
    }
    private void marker() {
        try {
            int time=Integer.parseInt(position);
            var data=StudioProject.decode(draft).scenes().get(scene);
            if(time<0 || time>data.length())throw new IllegalArgumentException();
            var marks=new TreeSet<Integer>();
            if(data.markers()!=null)marks.addAll(data.markers());
            if(!marks.remove(time))marks.add(time);
            if(marks.size()>64)throw new IllegalArgumentException();
            if(marks.isEmpty())current().remove("markers");
            else current().add("markers",Json.GSON.toJsonTree(marks));
            changed();rebuildWidgets();
        } catch(RuntimeException invalid){status="invalid";}
    }
    private void duplicateScene() {
        if(scenes().size()>=32)return;
        var copy=current().deepCopy();
        copy.addProperty("id",UUID.randomUUID().toString());
        if(copy.has("camera"))for(var shot:copy.getAsJsonObject("camera").getAsJsonArray("shots"))
            shot.getAsJsonObject().addProperty("id",UUID.randomUUID().toString());
        var groups=new HashMap<String,UUID>();
        for(var element:copy.getAsJsonArray("cues")){
            var item=element.getAsJsonObject();
            item.addProperty("id",UUID.randomUUID().toString());
            if(item.has("group"))item.addProperty("group",groups.computeIfAbsent(Json.str(item,"group"),ignored->UUID.randomUUID()).toString());
        }
        scenes().asList().add(scene+1,copy);
        scene++;cue=0;page=Math.max(0,scene-rows+1);position="0";advanced=false;
        changed();rebuildWidgets();
    }
    private void details() {
        int n=(w-8)/3;
        field(x,y+12,n,"from",position,7,s->position=s);
        button(x+n+4,y+12,n,tr("marker"),this::marker);
        button(x+2*n+8,y+12,n,tr("duplicateScene"),this::duplicateScene);
        button(x,height-y,w/2-2,tr("range"),this::inspectRange);
        button(x+w/2+2,height-y,w/2-2,tr("camera"),()->{
            try{
                shots=new StudioShots(StudioProject.decode(draft).scenes().get(scene).camera(),Integer.parseInt(position));
                rebuildWidgets();
            }catch(RuntimeException invalid){status="invalid";}
        }).active=ServerMenuClient.may("rivet.studio.cameras");
        button(x,height-y-24,w,tr("cast"),()->{casting=true;rebuildWidgets();});
        if(cues().isEmpty() || selected().has("command"))return;
        field(x,y+50,n,"keyTime",keyTime,7,s->keyTime=s);
        field(x+n+4,y+50,n,selected().has("sound")?"volume":"opacity",keyAlpha,3,s->keyAlpha=s);
        if(!selected().has("sound") && !selected().has("image"))field(x+2*n+8,y+50,n,"color",keyColor,6,s->keyColor=s);
        button(x,y+74,n,tr(curve.name()),()->{curve=Curve.values()[(curve.ordinal()+1)%Curve.values().length];rebuildWidgets();});
        button(x+n+4,y+74,n,tr("key"),()->changeKey(false)).active=!selected().has("locked");
        button(x+2*n+8,y+74,n,tr("delete"),()->changeKey(true)).active=selected().has("keys")&&!selected().has("locked");
        int slot=selected().has("pad")?selected().get("pad").getAsInt():0;
        button(x+w/2+2,y+98,w/2-2,slot==0?tr("auto"):tr("pad")+" "+slot,()->{
            if(slot==9)selected().remove("pad");else selected().addProperty("pad",slot+1);
            changed();rebuildWidgets();
        }).active=!selected().has("locked");
        if(selected().has("keys")){
            var keys=selected().getAsJsonArray("keys");
            button(x,y+98,w/2-2,tr("nextKey")+"  ·  "+keys.size(),()->{
                int value;
                try {value=Integer.parseInt(keyTime);} catch(NumberFormatException ignored){value=-1;}
                var next=keys.get(0);
                for(var element:keys)if(element.getAsJsonObject().get("ms").getAsInt()>value){next=element;break;}
                setKeyFields(Json.GSON.fromJson(next,Key.class));rebuildWidgets();
            });
        }
    }
    private boolean inTimeline(){return timeline && !directing && !conflict && draft!=null && draft.has("scenes");}
    private final StudioHistory history=new StudioHistory();
    private boolean timeline;
    private int zoom=1, trackStart, trackWidth, trackRows, firstTrack, viewStart, span, grab;
    private Scene baseline, moving;
    private StudioTimeline.Grip grip;

    private void restore(boolean forward) {
        if(!history.available(forward))return;
        draft=history.restore(draft,forward);
        scene=Math.min(scene,scenes().size()-1);
        cue=Math.max(0,Math.min(cue,cues().size()-1));
        page=Math.min(page,scene);
        schedule();
        rebuildWidgets();
    }
    private void editClip(String action) {
        var item=selected();
        if(action.equals("duplicate")) {
            if(cues().size()>=48)return;
            var copy=item.deepCopy();
            copy.addProperty("id",UUID.randomUUID().toString());
            copy.remove("group");
            copy.remove("locked");
            cues().add(copy);
            cue=cues().size()-1;
        } else if(action.equals("group")) {
            if(item.has("group"))item.remove("group");
            else if(cue>0) {
                var before=cues().get(cue-1).getAsJsonObject();
                if(before.has("locked"))return;
                if(!before.has("group"))before.addProperty("group",UUID.randomUUID().toString());
                item.add("group",before.get("group"));
            } else return;
        } else if(item.has(action))item.remove(action);
        else item.addProperty(action,true);
        changed();rebuildWidgets();
    }
    private void tracks() {
        int n=(w-12)/4;
        button(x,y,n,tr("undo"),()->restore(false)).active=history.available(false);
        button(x+n+4,y,n,tr("redo"),()->restore(true)).active=history.available(true);
        button(x+2*n+8,y,n,"−",()->{zoom/=2;rebuildWidgets();}).active=zoom>1;
        button(x+3*n+12,y,n,"×"+zoom+"  +",()->{zoom*=2;rebuildWidgets();}).active=zoom<64;
        try {baseline=StudioProject.decode(draft).scenes().get(scene);}
        catch(RuntimeException invalid){baseline=null;status="invalid";return;}
        span=Math.max(1,baseline.length()/zoom);
        int ms;
        try {ms=Integer.parseInt(position);} catch(NumberFormatException bad){ms=0;}
        viewStart=Math.clamp(ms-span/2,0,baseline.length()-span);
        trackStart=x+Math.min(140,w/3);
        trackWidth=x+w-trackStart;
        trackRows=Math.max(1,(height-2*y-104)/24);
        firstTrack=cue/trackRows*trackRows;
        for(int i=firstTrack;i<Math.min(cues().size(),firstTrack+trackRows);i++){
            int index=i;
            var item=baseline.cues().get(i);
            String name=item.command()!=null?"/"+item.command().line():item.effect()!=null?tr("fx."+item.effect().type()):item.asset()!=null?item.asset().name():item.kind()==Kind.FADE?tr("fade"):item.text();
            UiActions.quiet(button(x,y+44+(i-firstTrack)*24,trackStart-x-4,(i+1)+"  "+name,
                ()->{cue=index;position=Integer.toString(item.start());rebuildWidgets();}),i==cue);
        }
        int yy=height-y;
        if(!cues().isEmpty()){
            boolean locked=selected().has("locked");
            button(x,yy-24,n,tr(selected().has("group")?"ungroup":"group"),()->editClip("group"))
                .active=!locked && (cue>0 || selected().has("group"));
            button(x+n+4,yy-24,n,tr(locked?"unlock":"lock"),()->editClip("locked"));
            button(x+2*n+8,yy-24,n,tr(selected().has("disabled")?"enable":"disable"),()->editClip("disabled")).active=!locked;
            button(x+3*n+12,yy-24,n,tr("duplicate"),()->editClip("duplicate"));
        }
        button(x,yy,n,"‹",()->{cue=firstTrack-1;rebuildWidgets();}).active=firstTrack>0;
        button(x+n+4,yy,n,"›",()->{cue=firstTrack+trackRows;rebuildWidgets();}).active=firstTrack+trackRows<cues().size();
        button(x+2*n+8,yy,n,position+" ms",()->{position="0";rebuildWidgets();});
        button(x+3*n+12,yy,n,tr("preview"),()->{if(dirty)send("save");else {viewer=null;send("play");}});
    }
    private int pixel(int time) {
        return trackStart+(int)((long)(time-viewStart)*trackWidth/span);
    }
    private void drawTracks(GuiGraphics g) {
        var data=moving==null?baseline:moving;
        if(data==null)return;
        Ui.text(g,font,viewStart+" ms",trackStart,y+28,UiKit.muted(),false);
        String end=(viewStart+span)+" ms";
        Ui.text(g,font,end,x+w-font.width(end),y+28,UiKit.muted(),false);
        if(data.markers()!=null)for(int marker:data.markers()){
            int px=pixel(marker);
            if(px>=trackStart && px<x+w)UiKit.surface(g,px,y+39,2,trackRows*24+5,UiKit.accent());
        }
        UUID group=data.cues().isEmpty()?null:data.cues().get(cue).group();
        for(int i=firstTrack;i<Math.min(data.cues().size(),firstTrack+trackRows);i++) {
            var item=data.cues().get(i);
            int yy=y+44+(i-firstTrack)*24;
            UiKit.control(g,trackStart,yy,trackWidth,20,UiKit.surface(UiKit.Surface.INPUT));
            int a=pixel(item.start()),b=pixel(item.start()+item.duration());
            if(b<trackStart || a>=x+w)continue;
            int lo=Math.max(trackStart,a),hi=Math.min(x+w,Math.max(a+6,b));
            int color=Boolean.TRUE.equals(item.disabled())?UiKit.border():
                i==cue || group!=null && group.equals(item.group())?UiKit.accent():UiKit.muted();
            UiKit.control(g,lo,yy+2,hi-lo,16,color);
            if(Boolean.TRUE.equals(item.locked()))UiKit.surface(g,lo,yy,hi-lo,2,UiKit.text());
        }
        try {
            int px=pixel(Integer.parseInt(position));
            if(px>=trackStart && px<x+w)UiKit.surface(g,px,y+39,1,trackRows*24+5,UiKit.text());
        } catch(NumberFormatException ignored) {}
    }
    private boolean beginTrack(double mx,double my) {
        if(baseline==null || mx<trackStart || mx>=x+w || my<y+24 || my>=y+44+trackRows*24)return false;
        int i=firstTrack+(int)(my-y-44)/24;
        if(my>=y+44 && i<baseline.cues().size()) {
            var item=baseline.cues().get(i);
            int a=pixel(item.start()),b=pixel(item.start()+item.duration());
            if(mx>=a && mx<Math.max(b,a+6)) {
                cue=i;
                grab=(int)mx;
                grip=b-a<15?StudioTimeline.Grip.BODY:mx<a+5?StudioTimeline.Grip.START:
                    mx>=b-5?StudioTimeline.Grip.END:StudioTimeline.Grip.BODY;
                moving=baseline;
                return true;
            }
        }
        position=Integer.toString(viewStart+(int)((mx-trackStart)*span/trackWidth));
        rebuildWidgets();
        return true;
    }
    private void castForm() {
        var players=minecraft.getConnection().getOnlinePlayers().stream()
            .sorted(Comparator.comparing(p->p.getProfile().getName())).toList();
        if(players.isEmpty()){casting=false;return;}
        actorIndex=Math.floorMod(actorIndex,players.size());
        var profile=players.get(actorIndex).getProfile();
        var id=profile.getId();
        int n=(w-4)/2;
        String suffix=id.equals(minecraft.player.getUUID())?" · "+tr("director"):"";
        button(x,y,w,profile.getName()+suffix+"   "+(actorIndex+1)+"/"+players.size(),()->{actorIndex++;rebuildWidgets();});
        for(var role:StudioCast.Role.values()) {
            int i=role.ordinal();
            boolean enabled=roles.containsKey(id) && roles.get(id).contains(role);
            UiActions.quiet(button(x+(n+4)*(i%2),y+28+i/2*24,n,(enabled?"✓ ":"")+tr(role.name()),()->{
                var set=roles.computeIfAbsent(id,k->EnumSet.noneOf(StudioCast.Role.class));
                if(!set.add(role))set.remove(role);
                if(set.isEmpty())roles.remove(id);
                rebuildWidgets();
            }),enabled);
        }
        int count=roles.size()+(roles.containsKey(minecraft.player.getUUID())?0:1);
        button(x,y+80,w,tr("clear")+" · "+count,()->{roles.clear();rebuildWidgets();});
        if(ServerMenuClient.supports("studio-actor") && ServerMenuClient.may("rivet.studio.execute")){
            var target=current().get("actorTarget");
            String label=target==null?tr("setStage"):tr("clearStage")+" · "+coordinates(Json.GSON.fromJson(target,StudioPoint.class));
            button(x,y+104,w,label,()->{
                if(target!=null)current().remove("actorTarget");
                else{
                    var feet=minecraft.player.blockPosition();
                    current().add("actorTarget",Json.GSON.toJsonTree(new StudioPoint(
                        minecraft.level.dimension().location().toString(),feet.getX()+.5,feet.getY(),feet.getZ()+.5)));
                }
                changed();rebuildWidgets();
            }).setTooltip(net.minecraft.client.gui.components.Tooltip.create(Client.tr("studio.stageHint")));
        }
        boolean live=mayCommand() && scenes().asList().stream().flatMap(s->s.getAsJsonObject().getAsJsonArray("cues").asList().stream())
            .anyMatch(c->c.getAsJsonObject().has("command") && !c.getAsJsonObject().has("disabled"));
        if(live){
            int row=height-y-25;
            UiActions.style(button(x,row,w,tr("goLive"),()->{
                if(!pending.isEmpty() || dirty){due=0;status="saving";return;}
                if(ServerMenuClient.supports("studio-live-v2") && !ServerMenuClient.may("rivet.studio.console")){
                    status="consoleRequired";return;
                }
                var details=Component.translatable("rivet.studio.confirmLive");
                for(var scene:scenes().asList())for(var value:scene.getAsJsonObject().getAsJsonArray("cues")){
                    var cue=value.getAsJsonObject();
                    if(cue.has("command") && (!cue.has("disabled") || !cue.get("disabled").getAsBoolean()))
                        details.append("\n/"+cue.getAsJsonObject("command").get("line").getAsString());
                }
                minecraft.setScreen(new UiConfirmDialog(answer->{
                    minecraft.setScreen(this);
                    if(answer && pending.isEmpty() && !dirty && casting){
                        viewer=null;liveRequested=withCast=true;send("play");
                    }
                },Client.tr("studio.goLive"),details));
            }),UiActions.Tone.DANGER,"").active=count>=2 && count<=40;
        }
        button(x,height-y,n,tr("properties"),()->{playWhenSaved=withCast=casting=false;advanced=false;rebuildWidgets();});
        UiActions.style(button(x+n+4,height-y,n,tr("rehearse"),()->{
            if(!pending.isEmpty())return;
            viewer=null;withCast=true;
            if(dirty){playWhenSaved=true;send("save");}else send("play");
        }),UiActions.Tone.PRIMARY,"").active=count<=40;
    }
    private static String coordinates(StudioPoint p){
        return (int)Math.floor(p.x())+" "+(int)p.y()+" "+(int)Math.floor(p.z());
    }
    private ClientStudio.ActorAction consoleAction;
    private int consolePass=-1;
    private StudioRun.Phase consolePhase;
    private boolean positioning;
    private void controls() {
        var active=ClientStudio.active();
        if(active==null)return;
        consoleAction=ClientStudio.action;
        consolePass=active.pass();
        consolePhase=active.phase();
        var pads=new TreeMap<Integer,String>();
        for(var clip:active.scene().cues()){
            if(clip.pad()!=null && !Boolean.TRUE.equals(clip.disabled()))
                pads.putIfAbsent(clip.pad(),clip.effect()!=null?tr("fx."+clip.effect().type()):clip.asset()!=null?clip.asset().name():clip.kind()==Kind.TITLE?clip.text():tr("fade"));
        }
        int padRows=pads.isEmpty()?0:1+(pads.lastKey()-1)/3;
        w=Math.min(340,width-40);
        x=(width-w)/2;
        y=UiDialog.top(height,118+24*padRows+(consoleAction==null?0:24))+30;
        boolean waiting=consolePhase==StudioRun.Phase.WAITING;
        int n=(w-8)/3;
        if(!waiting){
            String action=consolePhase==StudioRun.Phase.PAUSED?"resume":"pause";
            UiActions.style(button(x,y+20,n,tr(action),()->StudioConsole.control(action)),UiActions.Tone.PRIMARY,"");
        }
        UiActions.style(button(waiting?x:x+n+4,y+20,waiting?2*n+4:n,tr("next"),()->StudioConsole.control("next")),
            waiting?UiActions.Tone.PRIMARY:UiActions.Tone.NORMAL,"");
        UiActions.style(button(x+2*n+8,y+20,w-2*n-8,tr("stop"),()->StudioConsole.control("stop")),UiActions.Tone.DANGER,"");
        pads.forEach((slot,name)->button(x+(n+4)*((slot-1)%3),y+46+24*((slot-1)/3),n,
            slot+" · "+name,()->StudioConsole.trigger(slot)));
        int row=y+48+padRows*24;
        if(consoleAction!=null){
            var action=consoleAction;
            var actor=minecraft.getConnection().getPlayerInfo(action.actor());
            String name=actor==null?tr("disconnected"):actor.getProfile().getName();
            boolean available=actor!=null && action.status()==StudioRun.MoveStatus.AVAILABLE;
            String detail=name+" → "+coordinates(action.target());
            var move=button(x,row,w,tr("move."+action.status())+" · "+detail,()->{
                    if(!available || !action.equals(ClientStudio.action))return;
                    minecraft.setScreen(new UiConfirmDialog(answer->{
                        if(answer)StudioConsole.move(action);
                        minecraft.setScreen(this);
                    },Client.tr("studio.moveConfirm"),Component.literal(detail+" · "+action.target().dimension())));
            });
            move.active=available;
            move.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(action.target().dimension()+" · "+detail)));
            row+=24;
        }
        UiActions.quiet(button(x,row,w,tr("moveHud"),()->{positioning=true;rebuildWidgets();}),false);
    }
    private void consoleHeader(GuiGraphics g,StudioRun.Snapshot active){
        String phase=tr(active.phase().name());
        int phaseWidth=font.width(phase);
        UiTypography.draw(g,font,active.scene().name(),x,y-17,w-phaseWidth-10,UiTypography.Role.SECTION);
        Ui.text(g,font,phase,x+w-phaseWidth,y-17,UiKit.accent(),false);
        int length=active.scene().length();
        int at=(int)Math.clamp(ClientStudio.position(active),0,length);
        String time=StudioDesk.time(at)+"  /  "+StudioDesk.time(length);
        Ui.text(g,font,time,x,y-2,UiKit.muted(),false);
        String viewers=tr("connected")+"  "+ClientStudio.audience;
        Ui.text(g,font,viewers,x+w-font.width(viewers),y-2,UiKit.muted(),false);
        UiKit.surface(g,x,y+12,w,2,UiKit.border());
        UiKit.surface(g,x,y+12,(int)((long)w*at/length),2,UiKit.accent());
    }
    private int row(double mx,double my) {
        if(desk!=null) {
            if(focus || mx<0 || mx>=desk.rail || my<desk.sceneY)return -1;
            int i=(int)(my-desk.sceneY)/desk.sceneH;
            return i<rows && page+i<scenes().size()?page+i:-1;
        }
        if(draft==null || !draft.has("scenes") || conflict || directing || mx<x || mx>=x+left || my<y+24)return -1;
        int i=(int)(my-y-24)/24;
        return i<rows && i+page<scenes().size()?page+i:-1;
    }
    @Override public boolean keyPressed(int key,int scan,int modifiers){
        if(desk!=null && !overlay() && !(getFocused() instanceof net.minecraft.client.gui.components.EditBox)){
            if(key==GLFW.GLFW_KEY_SPACE){playLocal();return true;}
            if(hasControlDown() && hasShiftDown() && key==GLFW.GLFW_KEY_S){exportTemplate();return true;}
            if(hasControlDown() && (key==GLFW.GLFW_KEY_Z || key==GLFW.GLFW_KEY_Y)){
                boolean redo=key==GLFW.GLFW_KEY_Y || hasShiftDown();
                if(history.available(redo))restore(redo);
                return true;
            }
            if(key==GLFW.GLFW_KEY_LEFT || key==GLFW.GLFW_KEY_RIGHT){
                stopScrub();
                seek(playhead+(key==GLFW.GLFW_KEY_LEFT?-50:50));
                if(playhead<viewStart || playhead>viewStart+span)rebuildWidgets();
                return true;
            }
        }
        return super.keyPressed(key,scan,modifiers);
    }
    @Override public boolean mouseScrolled(double mx,double my,double dx,double dy){
        if(placing() && my<y-24 && dy!=0 && placementValid && placementDrag==null){
            var before=Json.GSON.fromJson(fxDraft,StudioEffect.class);
            fxDraft.add("transform",Json.GSON.toJsonTree(StudioPlacement.adjust(before.placement(),dy,hasShiftDown())));
            rebuildWidgets();return true;
        }
        if(desk==null || overlay() || moving!=null || scrubbing || drag>=0)
            return super.mouseScrolled(mx,my,dx,dy);
        if(!focus && mx<desk.rail && my>=desk.sceneY && my<desk.deck && dy!=0){
            page=Math.clamp(page+(dy<0?1:-1),0,Math.max(0,scenes().size()-rows));
            rebuildWidgets();
            return true;
        }
        if(baseline==null || my<desk.ruler || mx<desk.scaleX)return false;
        stopScrub();
        if(hasShiftDown() || dx!=0){
            double delta=dx!=0?dx:dy;
            viewStart=Math.clamp(viewStart-(int)(delta*Math.max(1,span/8)),0,baseline.length()-span);
        }else if(dy!=0){
            double fraction=Math.clamp((mx-desk.scaleX)/desk.scaleW,0,1);
            double time=viewStart+fraction*span;
            zoom=Math.clamp(dy>0?zoom*2:zoom/2,1,64);
            rebuildWidgets();
            viewStart=Math.clamp(Math.round(time-fraction*span),0,baseline.length()-span);
        }
        return true;
    }
    @Override public boolean mouseClicked(double mx,double my,int key) {
        if(commandDraft!=null)return super.mouseClicked(mx,my,key);
        if(fxDraft!=null && !directing){
            if(placing() && key==0 && my<y-24 && placementValid){
                var fx=Json.GSON.fromJson(fxDraft,StudioEffect.class);
                placementDrag=beginPlacement(fx.anchor(),mx,my);
                setFocused(null);
                return true;
            }
            return super.mouseClicked(mx,my,key);
        }
        if(positioning)return key==0 && StudioHud.INSTANCE.begin(width,height,mx,my);
        if(desk!=null)return key==0 && clickDesk(mx,my) || super.mouseClicked(mx,my,key);
        if(key==0 && storyboard!=null && !directing && mx>=x && mx<x+w && my>=height-y-28 && my<height-y){
            cursor=(int)((mx-x)*storyboard.length()/w);step(0);return true;
        }
        if(key==0 && inTimeline() && beginTrack(mx,my))return true;
        if(!timeline && !advanced && key==0 && mx>=x+left-28 && row(mx,my)>=0) {drag=row(mx,my);return true;}
        return super.mouseClicked(mx,my,key);
    }
    @Override public boolean mouseDragged(double mx,double my,int key,double dx,double dy) {
        if(placing() && placementDrag!=null && key==0){
            try{
                fxDraft.add("anchor",Json.GSON.toJsonTree(placementDrag.move(mx,my)));
                updatePlacement();
            }catch(IllegalArgumentException outside){placementValid=false;}
            return true;
        }
        if(positioning)return key==0 && StudioHud.INSTANCE.move(width,height,mx,my);
        if(desk!=null && scrubbing){
            seek(viewStart+(int)(Math.clamp(mx-desk.scaleX,0,desk.scaleW)*span/desk.scaleW));
            return true;
        }
        if(moving!=null){
            moving=StudioTimeline.drag(baseline,cue,grip,(int)((mx-grab)*span/trackWidth),hasAltDown()?0:4*span/trackWidth);
            return true;
        }
        if(drag>=0){target=row(mx,my);return true;}
        return super.mouseDragged(mx,my,key,dx,dy);
    }
    @Override public boolean mouseReleased(double mx,double my,int key) {
        if(placementDrag!=null && key==0){
            placementDrag=null;rebuildWidgets();return true;
        }
        if(positioning){
            if(key==0 && StudioHud.INSTANCE.drop()){positioning=false;rebuildWidgets();}
            return true;
        }
        if(scrubbing){scrubbing=false;return true;}
        if(moving!=null){
            boolean inside=desk==null?mx>=trackStart && mx<x+w && my>=y+44 && my<y+44+trackRows*24:
                mx>=desk.scaleX && mx<width-8 && my>=desk.lanes && my<height-8;
            if(inside && (desk==null || Math.abs(mx-grab)>=3) && !moving.equals(baseline)){
                scenes().set(scene,Json.GSON.toJsonTree(moving));
                changed();
            }
            if(desk!=null && inside && Math.abs(mx-grab)<3){
                seek(viewStart+(int)((mx-desk.scaleX)*span/desk.scaleW));
                inspecting=false;
            }
            moving=null;
            rebuildWidgets();
            return true;
        }
        if(drag<0)return super.mouseReleased(mx,my,key);
        int to=row(mx,my);
        if(to>=0 && to!=drag) {
            var list=scenes().asList();
            list.add(to,list.remove(drag));
            scene=to;cue=0;changed();
        }
        drag=target=-1;rebuildWidgets();return true;
    }
    @Override public void removed(){
        if(positioning){StudioHud.INSTANCE.cancel();positioning=false;}
        super.removed();
    }
    @Override public void onClose() {
        if(commandDraft!=null){commandDraft=null;rebuildWidgets();return;}
        if(fxDraft!=null){fxDraft=null;placementDrag=null;placementPreview=null;rebuildWidgets();return;}
        if(mixDraft!=null){mixDraft=null;rebuildWidgets();return;}
        if(picker){picker=false;rebuildWidgets();return;}
        if(positioning){positioning=false;rebuildWidgets();return;}
        if(casting && !directing){playWhenSaved=withCast=casting=false;rebuildWidgets();return;}
        if(storyboard!=null && !directing){storyboard=null;playing=null;rebuildWidgets();return;}
        if(scrubbing){scrubbing=false;return;}
        if(moving!=null){moving=null;rebuildWidgets();return;}
        if(drag>=0){drag=target=-1;return;}
        if(!directing && !conflict && (settings || inspecting || advanced || timeline)){
            settings=inspecting=advanced=timeline=false;shots=null;rebuildWidgets();return;
        }
        playWhenSaved=withCast=false;
        if(dirty && !conflict)send("save");
        minecraft.setScreen(parent);
    }
    @Override public void renderBackground(GuiGraphics g,int mx,int my,float delta) {
        if(positioning){
            var active=ClientStudio.active();
            if(active!=null)StudioHud.INSTANCE.draw(g,active,true);
            return;
        }
        if(desk!=null){
            desk.background(g);
            deskPaint(g);
            if(overlay()){
                int size=desk.wide?desk.inspector:Math.min(width-16,204);
                UiDialog.surface(g,width-size,0,size,height);
                UiTypography.draw(g,font,tr(clipSelected?"clip":"scene"),width-size+10,11,size-50,UiTypography.Role.SECTION);
            }
            return;
        }
        if(placing()){
            UiKit.surface(g,0,y-24,width,height-y+24,UiKit.surface(UiKit.Surface.PANEL));
            UiKit.surface(g,0,y-24,width,1,UiKit.border());
            return;
        }
        UiDialog.draw(g,width,w,y-30,height-y+30);
    }
    @Override public void render(GuiGraphics g,int mx,int my,float delta) {
        super.render(g,mx,my,delta);
        if(positioning)return;
        graphics=g;
        labels.forEach(Runnable::run);
        graphics=null;
        if(desk!=null || commandDraft!=null)return;
        if(placing()){
            String hint=tr(placementValid?"fxDrag":"fxInvalid");
            Ui.text(g,font,UiKit.fit(font,hint,w),x,y-18,placementValid?UiKit.text():UiKit.accent(),false);
            return;
        }
        if(fxDraft!=null){
            UiTypography.draw(g,font,tr(placingEffect?"fxPlacement":"effect"),x,y-18,w/2,UiTypography.Role.SECTION);
            if(status.equals("invalid"))Ui.text(g,font,tr(status),x+w/2,y-18,UiKit.muted(),false);
            return;
        }
        if(mixDraft!=null){
            UiTypography.draw(g,font,tr("mixer"),x,y-18,72,UiTypography.Role.SECTION);
            String name=status.equals("invalid")?tr(status):selected().getAsJsonObject("sound").get("name").getAsString();
            Ui.text(g,font,UiKit.fit(font,name,w-78),x+78,y-18,UiKit.muted(),false);
            return;
        }
        if(picker){
            UiTypography.draw(g,font,tr("media"),x,y-18,w-100,UiTypography.Role.SECTION);
            if(!pending.isEmpty())Ui.text(g,font,tr("preparing"),x+w-90,y-18,UiKit.muted(),false);
            return;
        }
        if(directing){
            var live=ClientStudio.active();
            if(live!=null)consoleHeader(g,live);
            return;
        }
        if(!settings || w>=317 || advanced || timeline)Ui.text(g,font,title,x,y-20,UiKit.accent(),false);
        String info=status.isEmpty()?"":statusText();
        if(draft==null)Ui.text(g,font,UiKit.fit(font,info,w-95),x+95,y-20,UiKit.muted(),false);
        else if(!settings || advanced || timeline || directing || casting)Ui.text(g,font,UiKit.fit(font,info,w-(advanced||timeline||directing||draft==null?175:250)),x+90,y-20,UiKit.text(),false);
        else if(w>410)Ui.text(g,font,UiKit.fit(font,info,w-(w>=460?410:330)),x+164,y-20,UiKit.muted(),false);
        if(storyboard!=null && !directing && !conflict)drawRange(g);
        else if(inTimeline())drawTracks(g);
        else if(!advanced && !directing && !conflict && draft!=null && draft.has("scenes")) {
            for(int i=0;i<rows && i+page<scenes().size();i++)
                UiDragHandle.draw(g,x+left-28,y+22+i*24,drag==i+page);
            if(target>=0)UiKit.surface(g,x,y+23+(target-page)*24,left-4,2,UiKit.accent());
        }
    }
}
