package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;

/** Server-thread state bound to the exact authenticated connections used in the readiness check. */
final class StudioPreparation {
    final UUID ticket=UUID.randomUUID();
    final Map<UUID,ServerPlayer> participants=new HashMap<>();
    final Set<UUID> ready=new HashSet<>();
    final StudioCast cast;
    final StudioActions actions;
    final StudioImages media;
    private final Set<UUID> sent=new HashSet<>();
    private final int idle,terrainWait;
    private final com.google.gson.JsonElement manifest;
    private final Set<String> hashes;
    private final boolean large;
    private static StudioDelivery.Key key(UUID id){return new StudioDelivery.Key(id,false);}
    private final Map<UUID,Long> expires=new HashMap<>();
    final StudioProject project;
    StudioSequence timeline;
    final int index,position;
    final long deadline;
    final ServerPlayer author;
    final JsonObject reply;
    String problem="";
    boolean warm;
    private final boolean film;
    boolean joiningLive(){return film && timeline!=null && cast.group() && !warm;}
    boolean canStart(){
        return joiningLive()?ready.contains(author.getUUID()):ready.containsAll(participants.keySet());
    }
    int reported=-1;
    long lastReport;
    private final Map<UUID,Long> rendered=new HashMap<>();
    private final Set<UUID> mediaReady=new HashSet<>();
    int materials(){return mediaReady.size();}
    boolean rendered(ServerPlayer p,long now){
        return participants.get(p.getUUID())==p && ready.contains(p.getUUID()) &&
            (cast.controlsBody(p.getUUID()) || rendered.getOrDefault(p.getUUID(),0L)>now);
    }
    private void fail(ServerPlayer player,String reason){

        if(!problem.isEmpty() || joiningLive() && player!=author)return;
        problem=reason;
        reply.addProperty("participant",player.getGameProfile().getName());
    }

    StudioPreparation(ServerPlayer author,StudioProject project,StudioCast cast,JsonObject q,JsonObject reply,long now,StudioImages media) {
        this.media=media;
        film=media.chunks().keySet().stream().anyMatch(StudioAsset::video);
        var settings=ServerDatabase.settings();
        // One full round of 22 KiB chunks plus room for disk reads and network jitter.
        int ceiling=settings.number("studio.mediaBandwidthKiBps");
        int minimum=ceiling==0?1024:Math.min(1024,ceiling);
        long round=(22L*cast.assignments().size()+minimum-1)/minimum;
        round=Math.max(round,(long)Math.ceil(cast.assignments().size()/(20.0*settings.number("studio.mediaBlocksPerTick"))));
        // Nine initial chunks per viewer share the same packet budget.
        terrainWait=Math.clamp(settings.number("studio.readyWorldSeconds")+
            (int)Math.ceil(cast.assignments().size()*9d/(20*settings.number("studio.cameraPackets"))),1,3600);
        idle=(int)Math.max(Math.max(Math.max(film?300:0,settings.number("studio.mediaIdleSeconds")),Math.min(600,round+15)),project.hasCamera()?terrainWait+3:0)*1000;
        manifest=Json.GSON.toJsonTree(media.manifest());
        hashes=media.chunks().keySet().stream().map(StudioAsset::hash).collect(java.util.stream.Collectors.toUnmodifiableSet());
        large=hashes.size()>8 || media.chunks().keySet().stream().mapToLong(StudioAsset::size).sum()>1048576 ||
            media.chunks().keySet().stream().mapToLong(a->(long)a.width()*a.height()).sum()>4194304;
        this.author=author;this.project=project;this.cast=cast;this.reply=reply;
        index=q.get("index").getAsInt();position=q.get("position").getAsInt();
        if(position<0 || position>=project.scenes().get(index).length())throw new IllegalArgumentException();
        nextReport=now+(Json.opt(q,"op","").equals("prepare")?0:500);
        deadline=now+(media.chunks().isEmpty()?(project.hasCamera()?terrainWait*1000L+3000:6000):idle);
        for(var id:cast.assignments().keySet()) {
            var p=author.server.getPlayerList().getPlayer(id);
            if(!available(p)){

                if(p!=null)fail(p,"disconnected");
                reply.addProperty("reason","disconnected");
                throw new IllegalStateException();
            }
            if(large && !ServerIntegration.supports(p,"studio-stream") || !supportsProject(p,project) || !media.chunks().isEmpty() && (!ServerIntegration.supports(p,"studio-images") || project.hasSound() && !ServerIntegration.supports(p,"studio-audio"))){

                fail(p,"mediaUnsupported");reply.addProperty("reason",problem);throw new IllegalStateException();
            }
            participants.put(id,p);
        }
        actions=q.has("live") && q.get("live").getAsBoolean()?new StudioActions(this):null;
    }
    static boolean supportsProject(ServerPlayer p,StudioProject project){
        return (ServerIntegration.supports(p,"studio-pack") || project.scenes().stream().flatMap(scene->scene.cues().stream())
            .noneMatch(c->c.resource()!=null && (c.resource().video() || c.resource().name().startsWith("@fx-clip_"))))
            && (ServerIntegration.supports(p,"studio-models") || project.scenes().stream().flatMap(scene->scene.cues().stream())
            .noneMatch(q->q.effect()!=null && q.effect().model()))
            && (ServerIntegration.supports(p,"studio-stream") || project.scenes().stream().flatMap(scene->scene.cues().stream())
            .noneMatch(c->c.resource()!=null && c.resource().size()>1024*1024))
            && (ServerIntegration.supports(p,"studio-upload") || project.scenes().stream().flatMap(scene->scene.cues().stream())
            .noneMatch(c->c.resource()!=null && c.resource().size()>256*1024))
            && (ServerIntegration.supports(p,"studio-text") || project.scenes().stream().flatMap(scene->scene.cues().stream())
            .noneMatch(c->c.styles()!=null || c.text().length()>160))
            && (p.connection.hasChannel(dev.abros.rivet.network.StudioTerrainWire.TYPE)
            || project.scenes().stream().noneMatch(scene->scene.camera()!=null && scene.camera().clips()!=null))
            && (!project.hasEffects() || ServerIntegration.supports(p,"studio-fx"))
            && (ServerIntegration.supports(p,"studio-rfx") || project.scenes().stream().flatMap(scene->scene.cues().stream())
                .noneMatch(q->q.effect()!=null && q.effect().binding()!=null))
            && (ServerIntegration.supports(p,"studio-live-v2") || project.scenes().stream().flatMap(scene->scene.cues().stream())
                .noneMatch(q->q.effect()!=null && q.effect().type().screenOnly()))
            && (ServerIntegration.supports(p,"studio-sky") || project.scenes().stream().flatMap(scene->scene.cues().stream())
                .noneMatch(q->q.effect()!=null && q.effect().type()==StudioEffect.Type.AURORA))
            && (!project.hasCuts() || ServerIntegration.supports(p,"studio-cuts"));
    }
    static boolean available(ServerPlayer p) {
        return p!=null && p.isAlive() && ServerFeatures.currentPlayer(p) && AuthServer.authenticated(p) && ServerIntegration.supports(p,"studio")
            && ServerClientDelivery.views().isReady(p.getUUID(),ServerDataRuntime.sessions().current(p.getUUID()));
    }
    void request(){
        participants.values().forEach(p->probe(p,index,false));
    }
    private void probe(ServerPlayer p,int from,boolean joining){
        var packet=ServerFeatures.message("studioProbe","");
        packet.addProperty("ticket",ticket.toString());
        packet.add("images",manifest);StudioImages.policy(packet);
        packet.addProperty("mediaIdleSeconds",idle/1000);
        packet.addProperty("worldWait",terrainWait);
        var paths=project.scenes().stream().skip(from).map(StudioProject.Scene::camera).filter(Objects::nonNull).toList();
        if(!cast.controlsBody(p.getUUID()) && StudioTerrain.enabled(p) && !paths.isEmpty()){
            packet.addProperty("stream",true);
            if(warm)packet.addProperty("nearby",true);
            var scene=project.scenes().get(from);
            int ms=from==index?position:0;
            // Do not wait on the original shot after the show has advanced.
            if(joining)ms=-1;
            else if(scene.camera()!=null && scene.camera().at(ms,scene.length())==null)
                ms=scene.camera().intervals(scene.length()).stream().mapToInt(StudioPath.Clip::start)
                    .filter(t->t>=position).findFirst().orElse(-1);
            if(ms>=0 && scene.camera()!=null && scene.camera().at(ms,scene.length())!=null){
                var pose=scene.camera().sample(ms,scene.length(),new StudioPath.Pose(p.getX(),p.getEyeY(),p.getZ(),0,0,0,70));
                packet.add("startCamera",Json.GSON.toJsonTree(pose));
            }
        }
        // Streaming readiness needs the dimensions and initial pose, not thousands of keys per viewer.
        if(packet.has("stream"))paths=paths.stream().map(path->
            new StudioPath(path.dimension(),List.of(path.shots().getFirst()),0)).toList();
        packet.add("paths",Json.GSON.toJsonTree(cast.controlsBody(p.getUUID())?List.of():paths));
        ServerFeatures.send(p,packet);
    }
    void retain(Set<UUID> current){
        for(var id:notices.keySet())if(!current.contains(id)){
            var p=participants.get(id);
            if(p!=null && ServerFeatures.currentPlayer(p))ServerFeatures.send(p,ServerFeatures.message("studioWaiting",""));
        }
        for(var map:List.of(heard,drifts,totals,delivered,notices))map.keySet().retainAll(current);
        rendered.keySet().retainAll(current);mediaReady.retainAll(current);
        participants.keySet().retainAll(current);ready.retainAll(current);
        sent.retainAll(current);expires.keySet().retainAll(current);
    }
    boolean watching(ServerPlayer p,StudioRun.Snapshot state,long now){
        var id=p.getUUID();
        if(!cast.accepts(id) || !available(p))return false;
        if(participants.get(id)!=p && (large && !ServerIntegration.supports(p,"studio-stream") || !supportsProject(p,project)
            || !ServerIntegration.supports(p,"studio-images") || project.hasSound() && !ServerIntegration.supports(p,"studio-audio")))return false;
        if(timeline!=null && (!ServerIntegration.supports(p,"studio-sequence") || !ServerIntegration.supports(p,"studio-layers")
            || !ServerIntegration.supports(p,"studio-motion")))return false;
        if(participants.get(id)!=p || !ready.contains(id) && now>expires.getOrDefault(id,deadline)+3000){
            participants.put(id,p);
            ready.remove(id);sent.remove(id);StudioImages.delivery.cancel(key(id));
            expires.put(id,now+idle);
            heard.remove(id);drifts.remove(id);delivered.remove(id);totals.remove(id);rendered.remove(id);mediaReady.remove(id);
            probe(p,state.pass(),true);
        }
        if(!ready.contains(id) && !cast.controlsBody(id))
            StudioTerrain.playback(p,state.scene().camera(),state.scene().length(),state.position(),
                state.phase()==StudioRun.Phase.PLAYING);
        return ready.contains(id);
    }
    void acknowledge(ServerPlayer p,JsonObject packet,long now) {
        var id=p.getUUID();
        if(participants.get(id)!=p || !ticket.toString().equals(Json.opt(packet,"ticket","")))return;
        if(ready.contains(id)){
            if(packet.has("visible") && packet.get("visible").isJsonPrimitive()){
                heard.put(id,now);
                if(packet.has("drift"))drifts.put(id,Math.clamp(packet.get("drift").getAsInt(),-600000,600000));
                else drifts.remove(id);
                if(packet.get("visible").getAsBoolean())rendered.put(id,now+3000);
                else rendered.remove(id);
            }
            return;
        }
        if(now>expires.getOrDefault(id,deadline))return;
        String reason=Json.opt(packet,"reason","");
        if(reason.equals("need")){
            if(!sent.add(id))return;
            var missing=new HashSet<String>();
            for(var hash:packet.getAsJsonArray("hashes"))missing.add(hash.getAsString());
            var blocks=media.blocks(missing,packet);
            if(blocks.hasNext()){
                expires.put(id,now+idle);
                totals.put(id,blocks.remaining());
                delivered.remove(id);
                String token=ticket.toString();
                StudioImages.delivery.offer(key(id),
                    ()->ServerStudio.serving(this) && participants.get(id)==p && available(p) &&
                        StudioImages.now()<=expires.getOrDefault(id,deadline),
                    ()->p.connection.getConnection().channel().isWritable() && blocks.ready(),()->{
                        blocks.next().send(p,token);delivered.merge(id,1,Integer::sum);
                        expires.put(id,StudioImages.now()+idle);
                        return blocks.hasNext();
                    });
            }
            return;
        }
        if(reason.equals("ready") || reason.equals("materials")){
            if(!media.chunks().isEmpty()){
                var hashes=new HashSet<String>();
                if(packet.has("hashes"))for(var hash:packet.getAsJsonArray("hashes"))hashes.add(hash.getAsString());
                if(!this.hashes.equals(hashes)){
                    fail(p,"mediaInvalid");return;
                }
            }
            if(!StudioImages.delivery.busy(key(id))){
                if(mediaReady.add(id))expires.put(id,now+idle);
                if(reason.equals("ready") && ready.add(id) && cast.group() && ServerIntegration.supports(p,"studio-models")){
                    // Only the transition ends a pin. Roster refreshes must not extend its lifetime.
                    if(notices.remove(id)!=null || warm){
                        var notice=ServerFeatures.message("studioWaiting","");
                        notice.addProperty("state","readyAudience");
                        ServerFeatures.send(p,notice);
                    }
                }
            }
        }else fail(p,Set.of("dimension","chunks","dead","mediaInvalid").contains(reason)?reason:"error");
    }
    private final Map<UUID,Integer> totals=new HashMap<>(),delivered=new HashMap<>(),drifts=new HashMap<>();
    private final Map<UUID,Long> heard=new HashMap<>();
    private final Map<UUID,String> notices=new HashMap<>();
    private long nextReport,hold;
    private boolean allReported;
    boolean holding(long now){
        if(!ServerIntegration.supports(author,"studio-models"))return false;
        if(hold==0)hold=now+ServerDatabase.settings().number("studio.readyHoldSeconds")*1000L;
        return now<hold;
    }
    void closeNotices(){
        for(var id:notices.keySet()){
            var p=participants.get(id);
            if(p!=null && ServerFeatures.currentPlayer(p))ServerFeatures.send(p,ServerFeatures.message("studioWaiting",""));
        }
        notices.clear();
    }
    void report(long now,boolean live){
        boolean complete=ready.size()==participants.size();
        if(!cast.group() || now<nextReport && (!complete || allReported))return;
        allReported=complete;
        nextReport=now+1000;
        boolean host=ServerFeatures.currentPlayer(author) && ServerIntegration.supports(author,"studio-models");
        var rows=new com.google.gson.JsonArray();
        for(var p:participants.values()){
            var id=p.getUUID();
            boolean done=ready.contains(id);
            String state=!done?(mediaReady.contains(id)?"loadingWorld":"loadingFiles"):
                !live?"readyAudience":!heard.containsKey(id) || now-heard.get(id)>3500?"syncUnknown":
                rendered(p,now)?"sync":"loadingWorld";
            int percent=done?100:(int)Math.min(99,100L*delivered.getOrDefault(id,0)/Math.max(1,totals.getOrDefault(id,1)));
            if(!done && ServerIntegration.supports(p,"studio-models")){
                String value=state+percent;
                if(!value.equals(notices.put(id,value))){
                    var notice=ServerFeatures.message("studioWaiting","");
                    notice.addProperty("state",state);
                    if(!mediaReady.contains(id))notice.addProperty("progress",percent);
                    ServerFeatures.send(p,notice);
                }
            }
            if(!host)continue;
            var row=new JsonObject();row.addProperty("name",p.getGameProfile().getName());
            row.addProperty("state",state);row.addProperty("ping",p.connection.latency());
            if(!mediaReady.contains(id))row.addProperty("progress",percent);
            if(state.equals("sync") && drifts.containsKey(id))row.addProperty("drift",drifts.get(id));
            rows.add(row);
        }
        for(int i=0;i<rows.size();i+=32){
            var packet=ServerFeatures.message("studioStatus","");
            packet.addProperty("ticket",ticket.toString());
            if(i==0)packet.addProperty("first",true);
            if(i+32>=rows.size())packet.addProperty("last",true);
            var part=new com.google.gson.JsonArray();
            for(int j=i;j<Math.min(i+32,rows.size());j++)part.add(rows.get(j));
            packet.add("players",part);ServerFeatures.send(author,packet);
        }
    }
    boolean valid(long now) {
        if(cast.everyone())for(var player:author.server.getPlayerList().getPlayers()){
            if(cast.accepts(player.getUUID()) && !participants.containsKey(player.getUUID()) &&
                AuthServer.authenticated(player) && ServerIntegration.supports(player,"studio")){
                fail(player,"castChanged");break;
            }
        }
        for(var player:participants.values()){
            if(!available(player))fail(player,"disconnected");
            else if(now>expires.getOrDefault(player.getUUID(),deadline) && !ready.contains(player.getUUID()))fail(player,"timeout");
        }
        return problem.isEmpty();
    }
}
