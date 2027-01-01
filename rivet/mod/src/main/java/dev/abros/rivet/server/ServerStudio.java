package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

final class ServerStudio {
    private static StudioStore store;
    private static StudioRun show;
    private static ServerPlayer director;
    private static StudioCast cast;
    private static StudioActions actions;
    private static StudioPreparation preparing,liveMedia;
    private static boolean cameras,images;
    private static long epoch,holdUntil;
    // The projected scene is immutable for a given run/scene and client connection.
    private static final Set<ServerPlayer> sent=Collections.newSetFromMap(new WeakHashMap<>());
    private static StudioProject.Scene sentScene;
    private static StudioRun sentRun;
    private static long now() { return System.nanoTime()/1_000_000; }

    static void start() { store=new StudioStore(ServerDatabase.get(),ServerDatabase.settings().number("studio.storageMiB")); }
    static void stop() { StudioImages.clear();StudioUploads.clear();StudioTerrain.clear(true);clear(); store=null; }
    private static void clear() { if(preparing!=null)preparing.closeNotices(); if(liveMedia!=null)liveMedia.closeNotices(); sent.clear();sentRun=null;sentScene=null;StudioTerrain.clear(false);show=null; holdUntil=0; director=null; cast=null; actions=null; preparing=liveMedia=null; cameras=images=false; epoch++; }
    static boolean can(ServerPlayer p,String right) {
        return store!=null && ServerFeatures.currentPlayer(p) && ServerIntegration.supports(p,"studio")
            && ServerCommands.allowed(p,"rivet.studio.access") && ServerCommands.allowed(p,"rivet.studio."+right);
    }
    static boolean canExecute(ServerPlayer p){
        return can(p,"direct") && can(p,"execute") && ServerIntegration.supports(p,"studio-commands");
    }
    static boolean assets(ServerPlayer p){
        return can(p,"assets") && ServerIntegration.supports(p,"studio-images");
    }
    static void commands(com.mojang.brigadier.builder.LiteralArgumentBuilder<net.minecraft.commands.CommandSourceStack> root) {
        root.then(Commands.literal("studio").requires(s->s.getEntity() instanceof ServerPlayer p &&
            ServerCommands.allowed(p,"rivet.studio.access") && ServerDatabase.settings().flag("studio.enabled"))
            .executes(c->{
                var p=c.getSource().getPlayerOrException();
                if(!can(p,"access")) return 0;
                ServerFeatures.send(p,ServerFeatures.message("studioOpen",""));
                return 1;
            }).then(Commands.literal("take").executes(c->{
                var p=c.getSource().getPlayerOrException();
                if(show==null || holdUntil<=now() || !can(p,"direct") || cameras && !can(p,"cameras") || images && !assets(p)
                    || !cast.assignments().getOrDefault(p.getUUID(),Set.of()).contains(StudioCast.Role.OPERATOR))return 0;
                director=p;
                holdUntil=0;
                show.take(now());
                broadcast();
                ServerFeatures.send(p,ServerFeatures.message("studioOpen",""));
                return 1;
            })).then(Commands.literal("reset").executes(c->{
                var p=c.getSource().getPlayerOrException();
                if(!can(p,"access") || p!=director && (preparing==null || preparing.author!=p) && !can(p,"admin")) return 0;
                reset();
                return 1;
            })));
    }
    static boolean serving(StudioPreparation source){return source==preparing || source==liveMedia;}
    static void install() {
        NeoForge.EVENT_BUS.addListener((ServerTickEvent.Post e)->{
            StudioTerrain.tick(e.getServer().getTickCount());
            StudioImages.tick(now(),e.getServer().getAverageTickTimeNanos());
            if(preparing!=null){prepareTick();return;}
            if(show==null) return;
            if(holdUntil!=0){
                if(now()>=holdUntil)reset();
                else if(e.getServer().getTickCount()%10==0)broadcast();
                return;
            }
            boolean continuous=(show.timeline()!=null || actions!=null) && cast.group();
            if(continuous && !ServerFeatures.currentPlayer(director)){
                var returning=director.server.getPlayerList().getPlayer(cast.director());
                if(StudioPreparation.available(returning) && can(returning,"direct") && (!cameras || can(returning,"cameras"))
                    && (!images || assets(returning)) && (actions==null || actions.valid(returning)))director=returning;
            }
            if(!continuous && cast.group() && !ServerFeatures.currentPlayer(director)){
                show.hold(now());
                holdUntil=now()+30000;
                broadcast();
                return;
            }
            if((!continuous || ServerFeatures.currentPlayer(director)) && (!can(director,cast.group()?"direct":"preview")
                || cameras && !can(director,"cameras") || images && !assets(director) || !director.isAlive()
                || actions!=null && !actions.valid(director))){reset();return;}

            show.advance(now());
            if(show.waiting()!=null && e.getServer().getTickCount()%5==0 && satisfied(show.waiting()))show.release(now());
            if(actions!=null)actions.drain(show);
            if(show==null)return;
            if(show.done() || e.getServer().getTickCount()%5==0) broadcast();
        });
    }
    private static Set<UUID> gateViewers(){
        var viewers=new HashSet<>(recipients());
        if(liveMedia!=null)viewers.retainAll(liveMedia.ready);
        if(cast.group() && !cast.everyone() && cast.assignments().size()>1)viewers.remove(director.getUUID());
        else if(show.timeline()==null && viewers.size()>1)viewers.remove(director.getUUID());
        return viewers;
    }
    private static boolean satisfied(StudioSequence.Gate gate){
        var viewers=gateViewers();
        if(gate.condition()==StudioSequence.Condition.SIGNAL){
            try{
                return ServerProviders.find(dev.abros.rivet.api.IntegrationApi.STUDIO_SIGNAL,gate.source())
                    .map(p->p.ready(director.getUUID(),Set.copyOf(viewers),gate.value())).orElse(false);
            }catch(RuntimeException unavailable){return false;}
        }
        if(gate.condition()==StudioSequence.Condition.SCORE){
            var board=director.server.getScoreboard();
            var objective=board.getObjective(gate.source());
            if(objective==null)return false;
            var score=board.getPlayerScoreInfo(director,objective);
            return score!=null && score.value()>=gate.value();
        }
        var center=gate.point();
        if(center==null)return false;
        int inside=countInside(gate,viewers);
        return !viewers.isEmpty() && (gate.condition()==StudioSequence.Condition.ALL?inside==viewers.size():inside>0);
    }
    private static int countInside(StudioSequence.Gate gate,Set<UUID> viewers){
        return countInside(gate,viewers,null);
    }
    private static int countInside(StudioSequence.Gate gate,Set<UUID> viewers,List<String> outside){
        var center=gate.point();
        int inside=0;
        for(var id:viewers){
            var player=director.server.getPlayerList().getPlayer(id);
            if(player!=null && player.isAlive() && AuthServer.authenticated(player)
                && center.dimension().equals(player.level().dimension().location().toString())
                && player.distanceToSqr(center.x(),center.y(),center.z())<=gate.value()*gate.value())inside++;
            else if(outside!=null && player!=null && outside.size()<12)outside.add(player.getGameProfile().getName());
        }
        return inside;
    }
    private static void stage(JsonObject frame,StudioRun.Snapshot state){
        var timeline=show.timeline();
        if(timeline==null)return;
        String name=state.scene().name();
        for(var anchor:timeline.anchors())if(anchor.ms()<=state.position())name=anchor.name();
        frame.addProperty("stage",name);
        for(var anchor:timeline.anchors())if(anchor.ms()>state.position()){
            frame.addProperty("nextStage",anchor.name());break;
        }
        var gate=show.waiting();
        if(gate==null)return;
        frame.addProperty("gate",gate.condition().name());
        if(gate.point()!=null){
            var viewers=gateViewers();
            var outside=new ArrayList<String>();
            frame.addProperty("progress",countInside(gate,viewers,outside)+" / "+viewers.size());
            if(!outside.isEmpty())frame.addProperty("outside",String.join(", ",outside));
        }else if(gate.condition()==StudioSequence.Condition.TIMER)
            frame.addProperty("secondsLeft",Math.max(0,(gate.value()-state.paused()+999)/1000));
        else if(gate.condition()==StudioSequence.Condition.SCORE)
            frame.addProperty("progress",Integer.toString(gate.value()));
    }
    static void acknowledge(ServerPlayer p,JsonObject q) {
        if(preparing!=null)preparing.acknowledge(p,q,now());
        else if(liveMedia!=null && holdUntil==0)liveMedia.acknowledge(p,q,now());
    }
    static boolean running(StudioActions owner,StudioRun run){
        return actions==owner && show==run && holdUntil==0;
    }
    private static void prepareTick() {
        var pending=preparing;
        if(pending.actions!=null && !pending.actions.valid(pending.author) || !pending.valid(now()) || !can(pending.author,pending.cast.group()?"direct":"preview")
            || pending.project.hasCamera() && !can(pending.author,"cameras") || pending.project.hasMedia() && !assets(pending.author)){
            pending.reply.addProperty("error",true);
            pending.reply.addProperty("reason",pending.problem.isEmpty()?"error":pending.problem);
            if(ServerFeatures.currentPlayer(pending.author))ServerFeatures.send(pending.author,pending.reply);
            clear();
            return;
        }
        if(pending.project.hasCamera()){
            var scene=pending.project.scenes().get(pending.index);
            for(var p:pending.participants.values())if(!pending.cast.controlsBody(p.getUUID()))
                StudioTerrain.prepare(p,scene.camera(),scene.length(),pending.position,pending.participants.size());
        }

        pending.report(now(),false);
        if(pending.warm){
            int ready=pending.ready.size();
            int progress=Objects.hash(ready,pending.materials());
            if(progress!=pending.reported || now()-pending.lastReport>=5000){
                pending.lastReport=now();
                pending.reported=progress;
                pending.reply.addProperty("materials",pending.materials());
                var waiting=pending.participants.entrySet().stream().filter(e->!pending.ready.contains(e.getKey()))
                    .map(e->e.getValue().getGameProfile().getName()).sorted().toList();
                pending.reply.add("waiting",Json.GSON.toJsonTree(waiting));
                pending.reply.addProperty("total",pending.participants.size());
                pending.reply.addProperty("progress",!waiting.isEmpty());
                ServerFeatures.send(pending.author,pending.reply.deepCopy());
            }
            if(ready==pending.participants.size()){
                if(pending.holding(now()))return;
                pending.closeNotices();
                if(ServerIntegration.supports(pending.author,"studio-models")){
                    pending.reply.addProperty("error",true);pending.reply.addProperty("reason","timeout");
                    ServerFeatures.send(pending.author,pending.reply);
                }
                for(var p:pending.participants.values())StudioTerrain.keepWarm(p);
                preparing=null;
            }
            return;
        }
        // A slow video download must not hold back the entire audience.
        if(!pending.canStart())return;
        show=pending.timeline==null?new StudioRun(pending.project,pending.index,pending.position,now()):
            new StudioRun(pending.timeline,pending.position,now());
        actions=pending.actions;
        if(actions!=null)show.arm();
        director=pending.author;
        cameras=pending.project.hasCamera();images=pending.project.hasMedia();
        cast=pending.cast;
        if(pending.timeline!=null || !pending.media.chunks().isEmpty())liveMedia=pending;
        preparing=null;
        broadcast();
        ServerFeatures.send(director,pending.reply);
    }
    private static StudioCast audience(ServerPlayer sender,JsonObject q) {
        UUID author=sender.getUUID();
        var assignments=new HashMap<UUID,Set<StudioCast.Role>>();
        if(q.has("viewer"))assignments.put(UUID.fromString(Json.str(q,"viewer")),Set.of(StudioCast.Role.PARTICIPANT));
        if(q.has("cast"))for(var e:q.getAsJsonObject("cast").entrySet()) {
            var roles=EnumSet.noneOf(StudioCast.Role.class);
            for(var role:e.getValue().getAsJsonArray())roles.add(StudioCast.Role.valueOf(role.getAsString()));
            assignments.put(UUID.fromString(e.getKey()),roles);
        }
        var options=new HashMap<UUID,Set<StudioCast.Option>>();
        if(q.has("views"))for(var e:q.getAsJsonObject("views").entrySet()){
            var flags=EnumSet.noneOf(StudioCast.Option.class);
            for(var flag:e.getValue().getAsJsonArray())flags.add(StudioCast.Option.valueOf(flag.getAsString()));
            options.put(UUID.fromString(e.getKey()),flags);
        }
        if(q.has("exceptions")){
            if(!q.has("sequence") || !ServerIntegration.supports(sender,"studio-rfx") || !assignments.isEmpty())throw new SecurityException();
            var excluded=new HashSet<UUID>();
            for(var id:q.getAsJsonArray("exceptions"))excluded.add(UUID.fromString(id.getAsString()));
            for(var player:sender.server.getPlayerList().getPlayers()){
                if(!excluded.contains(player.getUUID()) && AuthServer.authenticated(player) && ServerIntegration.supports(player,"studio"))
                    assignments.put(player.getUUID(),Set.of(StudioCast.Role.PARTICIPANT));
            }
            return new StudioCast(author,assignments,options,excluded);
        }
        boolean directed=q.has("sequence") && q.has("cast") && assignments.containsKey(author);
        return new StudioCast(author,assignments,options,null,directed);
    }
    private static void reset() {
        if(show==null) { clear(); return; }
        var state=show.snapshot(now());
        show.control(state.run(),state.pass(),"stop",now());
        broadcast();
    }
    private static Set<UUID> recipients(){
        var ids=new LinkedHashSet<UUID>();
        for(var player:director.server.getPlayerList().getPlayers())
            if(cast.accepts(player.getUUID()) && AuthServer.authenticated(player))ids.add(player.getUUID());
        return ids;
    }
    private static void broadcast() {
        var state=show.snapshot(now());
        if(actions!=null && state.phase()!=StudioRun.Phase.RESET)actions.drain(show);
        if(show==null)return;
        var packet=ServerFeatures.message("studioFrame","");
        if(sentRun!=show || sentScene!=state.scene()){
            sent.clear();sentRun=show;sentScene=state.scene();
        }
        var timing=new StudioRun.Snapshot(state.run(),state.revision(),state.pass(),state.sequence(),
            state.phase(),null,state.position(),state.pad(),state.padTime(),state.trigger(),state.paused());
        packet.add("state",Json.GSON.toJsonTree(timing));
        JsonObject sceneData=null;
        Map<UUID,Set<UUID>> restricted=null;
        packet.addProperty("epoch",epoch);
        var cues=state.scene().cues();
        boolean effects=cues.stream().anyMatch(c->c.effect()!=null);
        boolean cinema=cues.stream().anyMatch(c->c.effect()!=null && c.effect().type().screenOnly());
        boolean aurora=cues.stream().anyMatch(c->c.effect()!=null && c.effect().type()==StudioEffect.Type.AURORA);
        var recipients=recipients();
        if(liveMedia!=null)liveMedia.retain(recipients);
        var connected=recipients.stream()
            .map(director.server.getPlayerList()::getPlayer)
            .filter(p->p!=null && AuthServer.authenticated(p) && ServerIntegration.supports(p,"studio"))
            .filter(p->!effects || ServerIntegration.supports(p,"studio-fx"))
            .filter(p->!cinema || ServerIntegration.supports(p,"studio-live-v2"))
            .filter(p->!aurora || ServerIntegration.supports(p,"studio-sky"))
            .filter(p->liveMedia==null || (show.done() || holdUntil!=0 ? liveMedia.ready.contains(p.getUUID()) && liveMedia.participants.get(p.getUUID())==p : liveMedia.watching(p,state,now()))).toList();
        if(liveMedia!=null && !show.done())liveMedia.report(now(),true);
        for(var p:connected) {
            var frame=packet.deepCopy();
            boolean full=!sent.contains(p) || state.scene().actorTarget()!=null;
            if(full){
                if(sceneData==null)sceneData=Json.GSON.toJsonTree(state.scene()).getAsJsonObject();
                frame.getAsJsonObject("state").add("scene",sceneData.deepCopy());
            }else frame.addProperty("sameScene",true);
            frame.addProperty("director",p==director);
            if(cast.options().getOrDefault(p.getUUID(),Set.of()).contains(StudioCast.Option.SILENT))frame.addProperty("muteMovies",true);
            if(p==director)stage(frame,state);
            if(liveMedia!=null && ServerIntegration.supports(p,"studio-models"))frame.addProperty("syncTicket",liveMedia.ticket.toString());
            if(liveMedia!=null && cameras){
                if(!cast.controlsBody(p.getUUID()))frame.addProperty("cameraTicket",liveMedia.ticket.toString());
                if(p==director){
                    long stamp=now();
                    var visible=new HashSet<UUID>();
                    for(var viewer:connected)if(liveMedia.rendered(viewer,stamp))visible.add(viewer.getUUID());
                    frame.addProperty("visibleCount",visible.size());
                    if(visible.size()<recipients.size())frame.addProperty("loading",recipients.stream()
                        .filter(id->!visible.contains(id)).map(director.server.getPlayerList()::getPlayer)
                        .filter(Objects::nonNull).limit(12).map(v->v.getGameProfile().getName())
                        .collect(java.util.stream.Collectors.joining(", ")));
                    frame.addProperty("expectedCount",recipients.size());
                }
            }
            if(show.timeline()!=null)frame.addProperty("transit",Math.clamp(p.connection.latency()/2,0,250));
            if(show.timeline()!=null)frame.addProperty("timeline",true);
            if(show.timeline()!=null)frame.addProperty("until",show.timeline().next(state.position(),true));
            frame.addProperty("audience",connected.size());
            if(p==director && actions!=null){
                frame.addProperty("commands",actions.progress());
                frame.addProperty("commandFailed",actions.failed());
            }
            if(state.scene().actorTarget()!=null){
                // The destination is private to the director. Spectators do not execute actions.
                frame.getAsJsonObject("state").getAsJsonObject("scene").remove("actorTarget");
                if(p==director && cast.group() && can(p,"execute") && ServerIntegration.supports(p,"studio-actor")){
                    cast.soloActor().ifPresent(actor->{
                        frame.addProperty("actor",actor.toString());
                        frame.addProperty("moveStatus",show.moveStatus().name());
                        frame.add("target",Json.GSON.toJsonTree(state.scene().actorTarget()));
                    });
                }
            }
            if(full && (!cast.options().isEmpty() || show.timeline()!=null || effects || cues.stream().anyMatch(c->c.command()!=null))){
                var roles=cast.assignments().getOrDefault(p.getUUID(),Set.of(StudioCast.Role.PARTICIPANT));
                if(restricted==null)restricted=show.timeline()==null?Map.of():show.timeline().restrictedClips();
                var visible=frame.getAsJsonObject("state").getAsJsonObject("scene").getAsJsonArray("cues");
                // Only the project owner's private walk can inspect every layer, as in the editor.
                boolean inspect=show.timeline()!=null && !cast.group() && p==director && cast.controlsBody(p.getUUID());
                for(int i=cues.size()-1;i>=0;i--){
                    var cue=cues.get(i);
                    if(cue.command()!=null){visible.remove(i);continue;}
                    if(inspect)continue;
                    var group=restricted.get(cue.id());
                    if(!cast.includes(p.getUUID(),cue) || cue.effect()!=null && !cue.effect().visibleTo(roles)
                        || group!=null && !group.contains(p.getUUID()))visible.remove(i);
                }
            }
            if(cast.controlsBody(p.getUUID())){
                frame.addProperty("controlsBody",true);
                if(full)frame.getAsJsonObject("state").getAsJsonObject("scene").remove("camera");
            }
            if(!show.done() && holdUntil==0 && !cast.controlsBody(p.getUUID()))
                StudioTerrain.playback(p,state.scene().camera(),state.scene().length(),state.position(),
                    state.phase()==StudioRun.Phase.PLAYING);
            ServerFeatures.send(p,frame);
            if(p.connection.hasChannel(dev.abros.rivet.network.StudioPart.TYPE))sent.add(p);
        }
        if(show.done()) clear();
    }
    static void request(ServerPlayer p,JsonObject q) {
        var owner=p.getUUID();
        var runtime=Objects.requireNonNull(store);
        var op=Json.str(q,"op");
        var reply=ServerFeatures.message("studio","");
        reply.addProperty("request",Json.str(q,"request"));
        if(op.equals("cancelWarm")){
            if(preparing!=null && preparing.warm && preparing.author==p &&
                Json.str(q,"request").equals(Json.str(preparing.reply,"request"))){
                if(q.has("launch")){
                    preparing.closeNotices();
                    for(var viewer:preparing.participants.values())StudioTerrain.keepWarm(viewer);
                    preparing=null;
                }else clear();
            }
            return;
        }
        boolean sequence=q.has("sequence");
        if(sequence && !ServerIntegration.supports(p,"studio-sequence"))throw new SecurityException();
        if(op.equals("roster")){
            var community=ServerFeatures.communityStore();
            if(!sequence || !can(p,"direct") || community==null || !community.modules().enabled("players")
                || !ServerIntegration.supports(p,"players"))throw new SecurityException();
            var query=new PlayerList.Query(Json.opt(q,"query",""),Json.opt(q,"cursor",""),false);
            ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.READ,()->{
                try{
                    var page=community.peopleCursor(query.name(),query.cursor());
                    for(var row:page.getAsJsonArray("entries"))row.getAsJsonObject().remove("seen");
                    reply.add("roster",page);
                }catch(Exception invalid){reply.addProperty("error",true);}
                p.server.execute(()->{
                    if(store==runtime && community==ServerFeatures.communityStore() && can(p,"direct"))ServerFeatures.send(p,reply);
                });
            });
            return;
        }
        if(op.equals("uploadMedia")){
            if(!sequence || !assets(p) || !can(p,"create") || !ServerIntegration.supports(p,"studio-upload"))
                throw new SecurityException();
            if((Json.str(q,"name").endsWith(".rivetpack") || StudioAsset.video(Json.str(q,"name"))) && !ServerIntegration.supports(p,"studio-pack"))throw new SecurityException();
            StudioUploads.accept(p,q,reply,()->store==runtime && assets(p) && can(p,"create") && !p.hasDisconnected());
            return;
        }
        if(op.equals("installMaterial")){
            if(!sequence || !assets(p) || !can(p,"create"))throw new SecurityException();
            var server=p.server;
            var root=server.getServerDirectory();
            ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.WRITE,()->{
                try{
                    boolean commands=server.submit(()->{
                        if(store!=runtime || !assets(p) || !can(p,"create"))throw new SecurityException();
                        return canExecute(p);
                    }).get(2,TimeUnit.SECONDS);
                    StudioMaterial.install(root,Json.str(q,"name"),q.getAsJsonObject("source"),commands);
                }catch(java.nio.file.FileAlreadyExistsException exists){
                    reply.addProperty("error",true);reply.addProperty("reason","exists");
                }catch(Exception invalid){reply.addProperty("error",true);reply.addProperty("reason","importError");}
                server.execute(()->{if(store==runtime && assets(p))ServerFeatures.send(p,reply);});
            });
            return;
        }
        if(op.equals("materials") || op.equals("material")){
            if(!assets(p) || !sequence)throw new SecurityException();
            var root=p.server.getServerDirectory();
            ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.READ,()->{
                boolean commands=false;
                try{
                    if(op.equals("materials")){
                        var files=StudioMaterial.files(root);
                        reply.add("files",Json.GSON.toJsonTree(files));
                        var labels=new JsonObject();
                        for(var file:files){
                            try{
                                String name=Json.str(StudioMaterial.source(root.resolve("rivet/studio/materials").resolve(file)),"name");
                                if(!name.isBlank() && name.length()<=48)labels.addProperty(file,name);
                            }catch(Exception invalid){ /* Keep invalid files visible for diagnosis. */ }
                        }
                        reply.add("labels",labels);
                        reply.add("packages",Json.GSON.toJsonTree(StudioPackage.catalog(root)));
                    }
                    else{
                        var material=StudioMaterial.read(root,Json.str(q,"name"));
                        commands=material.layers().stream().anyMatch(c->c.command()!=null);
                        reply.add("material",Json.GSON.toJsonTree(material));
                    }
                }catch(Exception invalid){reply.addProperty("error",true);}
                boolean restricted=commands;
                p.server.execute(()->{
                    if(store!=runtime || !assets(p))return;
                    if(restricted && !canExecute(p)){reply.remove("material");reply.addProperty("error",true);}
                    ServerFeatures.send(p,reply);
                });
            });
            return;
        }
        if(op.equals("catalog") || op.equals("image")){
            if(!assets(p) || !ServerIntegration.supports(p,"studio-audio"))throw new SecurityException();
            StudioImages.browse(p,q,reply,op.equals("image"));
            return;
        }
        if(op.equals("leaveFlight")){StudioTerrain.leave(p);return;}
        if(op.equals("flight")){
            if(!can(p,"cameras") || !p.isAlive())throw new CommunityFailure(CommunityFailure.Code.FORBIDDEN,Messages.text("rivet.core.insufficient_permissions_3f48d3d9"));
            reply.addProperty("kind","studioFlight");
            reply.addProperty("distance",ServerDatabase.settings().number("studio.cameraDistance"));
            reply.addProperty("stream",StudioTerrain.enabled(p));
            if(q.has("pose")){
                var pose=Json.GSON.fromJson(q.get("pose"),StudioPath.Pose.class);
                if(StudioTerrain.allowed(p,pose))StudioTerrain.flight(p,pose);
                else reply.addProperty("outside",true);
            }
            ServerFeatures.send(p,reply);
            return;
        }
        if(op.equals("moveActor")){
            if(p!=director || show==null || holdUntil!=0 || !cast.group() || !can(p,"direct") || !can(p,"execute")
                || !p.isAlive() || !ServerIntegration.supports(p,"studio-actor"))throw new SecurityException();
            var actor=cast.soloActor().orElseThrow();
            if(!actor.toString().equals(Json.str(q,"actor")))throw new SecurityException();
            var move=show.reserveMove(UUID.fromString(Json.str(q,"run")),q.get("pass").getAsInt(),actor,now());
            if(move!=null){
                boolean moved=StudioActor.move(p.server.getPlayerList().getPlayer(actor),move.target());
                show.finishMove(move,moved);
            }
            broadcast();
            return;
        }
        if(Set.of("pause","resume","previous","next","stop","trigger").contains(op)) {
            if(p!=director || show==null || holdUntil!=0 || !can(p,cast.group()?"direct":"preview")) throw new SecurityException();
            var token=UUID.fromString(Json.str(q,"run"));
            int pass=q.get("pass").getAsInt();
            if(op.equals("trigger"))show.trigger(token,pass,q.get("previous").getAsLong(),q.get("slot").getAsInt(),now());
            else show.control(token,pass,op,now());
            broadcast();
            return;
        }
        boolean manage=Set.of("archive","restore","delete").contains(op);
        boolean activeDelete=op.equals("delete") && q.has("activeProject") && q.get("activeProject").getAsBoolean();
        if(activeDelete && !ServerIntegration.supports(p,"studio-delete"))throw new SecurityException();
        boolean archived=op.equals("list") && q.has("archived") && q.get("archived").getAsBoolean();
        if((manage || archived) && (!sequence || !ServerIntegration.supports(p,"studio-archive")))throw new SecurityException();
        var edit=sequence && op.equals("save")?StudioSequence.decode(q.getAsJsonObject("project")):null;
        var draft=edit!=null?edit.playback():op.equals("save")?StudioProject.decode(q.getAsJsonObject("project")):null;
        boolean warm=op.equals("prepare");
        if(warm && (!sequence || !ServerIntegration.supports(p,"studio-rfx") || q.has("live")))throw new SecurityException();
        boolean starting=warm || op.equals("play");
        var audience=starting?audience(p,q):null;
        String right=switch(op) {
            case "list","open" -> "access";
            case "archive","restore","delete" -> "edit";
            case "save" -> draft.revision()==0?"create":"edit";
            case "apply" -> {if(!sequence || show==null || director!=p)throw new SecurityException();yield cast.group()?"direct":"preview";}
            case "play","prepare" -> audience.group()?"direct":"preview";
            default -> throw new IllegalArgumentException();
        };
        boolean needsCamera=draft!=null && draft.hasCamera();
        boolean needsImages=draft!=null && draft.hasMedia();
        boolean needsCommands=draft!=null && draft.hasCommands();
        if(needsCommands && !canExecute(p))throw new SecurityException();
        boolean needsActor=draft!=null && draft.hasActorTarget();
        if(needsActor && (!can(p,"execute") || !ServerIntegration.supports(p,"studio-actor")))throw new SecurityException();
        if(draft!=null && (!StudioPreparation.supportsProject(p,draft) || draft.hasSound() && !ServerIntegration.supports(p,"studio-audio")) || needsImages && !assets(p) || !can(p,right) || needsCamera && !can(p,"cameras")) throw new SecurityException();
        var server=p.server;
        var mediaRoot=server.getServerDirectory();
        var mediaSettings=ServerDatabase.settings();
        boolean mayShowImages=assets(p);
        long expected=epoch;
        ServerDataRuntime.workers().execute(draft==null && !manage?ServerWorkQueues.Lane.READ:ServerWorkQueues.Lane.WRITE,()->{
            try {
                StudioProject loaded;
                StudioSequence document;
                if(manage){
                    if(!server.submit(()->runtime==store && can(p,right)).get(2,TimeUnit.SECONDS))throw new SecurityException();
                    runtime.manage(owner,UUID.fromString(Json.str(q,"id")),q.get("revision").getAsLong(),
                        activeDelete?StudioStore.Action.DELETE_ACTIVE:StudioStore.Action.valueOf(op.toUpperCase(Locale.ROOT)));
                    document=null;loaded=null;
                }else if(draft!=null) {
                    if(!server.submit(()->runtime==store && can(p,right) && (!needsCamera || can(p,"cameras")) && (!needsImages || assets(p)) && (!needsActor || can(p,"execute")) && (!needsCommands || canExecute(p))).get(2,TimeUnit.SECONDS)) throw new SecurityException();
                    var limit=StudioImages.limit(draft,mediaSettings);
                    if(!limit.isEmpty()){reply.addProperty("reason",limit);throw new IllegalArgumentException();}
                    document=sequence?runtime.save(owner,edit):null;
                    loaded=sequence?document.playback():runtime.save(owner,draft);
                } else if(op.equals("list")) {
                    reply.add("list",Json.GSON.toJsonTree(runtime.list(owner,sequence?2:1,archived)));
                    if(sequence && !archived)reply.addProperty("hasArchive",!runtime.list(owner,2,true).isEmpty());
                    document=null;loaded=null;
                } else {
                    var id=UUID.fromString(Json.str(q,"id"));
                    document=sequence?runtime.openSequence(owner,id):null;
                    loaded=sequence?document.playback():runtime.open(owner,id);
                }
                if(loaded!=null && !starting && !op.equals("apply"))reply.add("project",sequence?document.storage():loaded.json());
                StudioImages media;
                if((starting || op.equals("apply")) && loaded.hasMedia()){
                    var limit=StudioImages.limit(loaded,mediaSettings);
                    if(!limit.isEmpty()){reply.addProperty("reason",limit);throw new IllegalArgumentException();}
                }
                if(starting && loaded.hasMedia()){
                    if(!mayShowImages)throw new SecurityException();
                    int index=q.get("index").getAsInt();
                    try{
                        media=StudioImages.prepare(mediaRoot,StudioAsset.manifest(loaded.scenes().subList(index,loaded.scenes().size())));
                    }catch(Exception missing){
                        reply.addProperty("reason","mediaMissing");
                        throw missing;
                    }
                }else media=new StudioImages(Map.of());
                server.execute(()->{
                    if(store!=runtime || !can(p,right)) return;
                    if((starting || op.equals("apply")) && loaded!=null && loaded.hasCamera() &&
                        (!can(p,"cameras") || loaded.scenes().stream().map(StudioProject.Scene::camera)
                            .filter(Objects::nonNull).anyMatch(path->path.shots().stream().anyMatch(k->!StudioTerrain.allowed(p,k.pose()))))){
                        reply.addProperty("error",true);
                        reply.addProperty("reason",can(p,"cameras")?"camRange":"camDenied");
                        ServerFeatures.send(p,reply);return;
                    }
                    if(op.equals("apply")){
                        try{
                            if(epoch!=expected || director!=p || show==null || holdUntil!=0 || !can(p,"edit")
                                || !show.matches(Json.str(q,"run")) || loaded.revision()!=q.get("revision").getAsLong()
                                || recipients().stream().anyMatch(id->{
                                    var player=server.getPlayerList().getPlayer(id);
                                    return player==null || !StudioPreparation.supportsProject(player,loaded);
                                }))throw new IllegalStateException();
                            show.update(document,now());
                            broadcast();
                        }catch(RuntimeException invalid){reply.addProperty("error",true);}
                    }
                    if(starting) {
                        try {
                            if(loaded.hasMedia() && !assets(p) || loaded.hasCamera() && !can(p,"cameras") || epoch!=expected || show!=null || preparing!=null
                                || loaded.revision()!=q.get("revision").getAsLong())throw new IllegalStateException();
                            if(q.has("live"))reply.addProperty("reason",StudioActions.consoleAllowed(p)?"commandInvalid":"consoleRequired");
                            var pending=new StudioPreparation(p,loaded,audience,q,reply,now(),media);
                            pending.timeline=document;pending.warm=warm;
                            if(sequence && pending.participants.values().stream().anyMatch(player->!ServerIntegration.supports(player,"studio-sequence")
                                || !ServerIntegration.supports(player,"studio-layers") || !ServerIntegration.supports(player,"studio-motion"))){
                                reply.addProperty("reason","mediaUnsupported");throw new IllegalStateException();
                            }
                            reply.remove("reason");
                            pending.request();
                            preparing=pending;
                            epoch++;
                            return;
                        } catch(RuntimeException invalid) { reply.addProperty("error",true); }
                    }
                    if(loaded!=null && (loaded.hasCommands() && !ServerIntegration.supports(p,"studio-commands") || loaded.hasActorTarget() && !ServerIntegration.supports(p,"studio-actor") || !StudioPreparation.supportsProject(p,loaded) || loaded.hasMedia() && !ServerIntegration.supports(p,"studio-images") || loaded.hasSound() && !ServerIntegration.supports(p,"studio-audio"))){
                        reply.remove("project");reply.addProperty("error",true);
                    }
                    ServerFeatures.send(p,reply);
                });
            } catch(Exception failure) {
                reply.addProperty("error",true);
                reply.addProperty("conflict",failure instanceof ConcurrentModificationException);
                if(failure instanceof StudioStore.ProjectLimit)reply.addProperty("reason","projectLimit");
                server.execute(()->{if(store==runtime && can(p,right)) ServerFeatures.send(p,reply);});
            }
        });
    }
}
