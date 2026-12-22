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
    private final Map<UUID,ArrayDeque<StudioImages.Block>> transfers=new LinkedHashMap<>();
    private final Map<UUID,Long> expires=new HashMap<>();
    final StudioProject project;
    StudioSequence timeline;
    final int index,position;
    final long deadline;
    final ServerPlayer author;
    final JsonObject reply;
    String problem="";
    boolean warm;
    int reported=-1;
    private void fail(ServerPlayer player,String reason){
        if(timeline!=null && !warm && player!=author)return;
        if(!problem.isEmpty())return;
        problem=reason;
        reply.addProperty("participant",player.getGameProfile().getName());
    }

    StudioPreparation(ServerPlayer author,StudioProject project,StudioCast cast,JsonObject q,JsonObject reply,long now,StudioImages media) {
        this.media=media;
        this.author=author;this.project=project;this.cast=cast;this.reply=reply;
        index=q.get("index").getAsInt();position=q.get("position").getAsInt();
        if(position<0 || position>=project.scenes().get(index).length())throw new IllegalArgumentException();
        deadline=now+(media.chunks().isEmpty()?6000:16000);
        for(var id:cast.assignments().keySet()) {
            var p=author.server.getPlayerList().getPlayer(id);
            if(!available(p)){
                if(q.has("sequence") && !id.equals(author.getUUID()))continue;
                if(p!=null)fail(p,"disconnected");
                reply.addProperty("reason","disconnected");
                throw new IllegalStateException();
            }
            if(!supportsProject(p,project) || !media.chunks().isEmpty() && (!ServerIntegration.supports(p,"studio-images") || project.hasSound() && !ServerIntegration.supports(p,"studio-audio"))){
                if(q.has("sequence") && !id.equals(author.getUUID()) && !Json.str(q,"op").equals("prepare"))continue;
                fail(p,"mediaUnsupported");reply.addProperty("reason",problem);throw new IllegalStateException();
            }
            participants.put(id,p);
        }
        actions=q.has("live") && q.get("live").getAsBoolean()?new StudioActions(this):null;
    }
    static boolean supportsProject(ServerPlayer p,StudioProject project){
        return (!project.hasEffects() || ServerIntegration.supports(p,"studio-fx"))
            && (ServerIntegration.supports(p,"studio-rfx") || project.scenes().stream().flatMap(scene->scene.cues().stream())
                .noneMatch(q->q.effect()!=null && q.effect().binding()!=null))
            && (ServerIntegration.supports(p,"studio-sky") || project.scenes().stream().flatMap(scene->scene.cues().stream())
                .noneMatch(q->q.effect()!=null && q.effect().type()==StudioEffect.Type.AURORA))
            && (!project.hasCuts() || ServerIntegration.supports(p,"studio-cuts"));
    }
    static boolean available(ServerPlayer p) {
        return p!=null && p.isAlive() && ServerFeatures.currentPlayer(p) && AuthServer.authenticated(p) && ServerIntegration.supports(p,"studio")
            && ServerClientDelivery.views().isReady(p.getUUID(),ServerDataRuntime.sessions().current(p.getUUID()));
    }
    void request(){
        participants.values().forEach(p->probe(p,index));
    }
    private void probe(ServerPlayer p,int from){
        var packet=ServerFeatures.message("studioProbe","");
        packet.addProperty("ticket",ticket.toString());
        packet.add("images",Json.GSON.toJsonTree(media.manifest()));
        var paths=project.scenes().stream().skip(from).map(StudioProject.Scene::camera).filter(Objects::nonNull).toList();
        packet.add("paths",Json.GSON.toJsonTree(warm || cast.controlsBody(p.getUUID())?List.of():paths));
        ServerFeatures.send(p,packet);
    }
    void retain(Set<UUID> current){
        participants.keySet().retainAll(current);ready.retainAll(current);
        sent.retainAll(current);transfers.keySet().retainAll(current);expires.keySet().retainAll(current);
    }
    boolean watching(ServerPlayer p,int pass,long now){
        var id=p.getUUID();
        if(!cast.accepts(id) || !available(p) || !supportsProject(p,project) || !ServerIntegration.supports(p,"studio-images") || project.hasSound() && !ServerIntegration.supports(p,"studio-audio"))return false;
        if(timeline!=null && (!ServerIntegration.supports(p,"studio-sequence") || !ServerIntegration.supports(p,"studio-layers")
            || !ServerIntegration.supports(p,"studio-motion")))return false;
        if(participants.get(id)!=p || !ready.contains(id) && now>expires.getOrDefault(id,deadline)+3000){
            participants.put(id,p);
            ready.remove(id);sent.remove(id);transfers.remove(id);
            expires.put(id,now+16000);
            probe(p,pass);
        }
        return ready.contains(id);
    }
    void pump(long now){
        int remaining=16;
        var it=transfers.entrySet().iterator();
        while(it.hasNext() && remaining>0){
            var entry=it.next();
            var player=participants.get(entry.getKey());
            if(!available(player) || expires.getOrDefault(entry.getKey(),deadline)<now){it.remove();continue;}
            var queue=entry.getValue();
            queue.removeFirst().send(player,ticket.toString());
            expires.put(entry.getKey(),now+16000);
            if(queue.isEmpty())it.remove();
            remaining--;
        }
    }
    void acknowledge(ServerPlayer p,JsonObject packet,long now) {
        var id=p.getUUID();
        if(now>expires.getOrDefault(id,deadline) || participants.get(id)!=p || !ticket.toString().equals(Json.opt(packet,"ticket","")) || ready.contains(id))return;
        String reason=Json.opt(packet,"reason","");
        if(reason.equals("need")){
            if(!sent.add(id))return;
            var missing=new HashSet<String>();
            for(var hash:packet.getAsJsonArray("hashes"))missing.add(hash.getAsString());
            var blocks=media.blocks(missing);
            if(!blocks.isEmpty())transfers.put(id,blocks);
            return;
        }
        if(reason.equals("ready")){
            if(!media.chunks().isEmpty()){
                var hashes=new HashSet<String>();
                if(packet.has("hashes"))for(var hash:packet.getAsJsonArray("hashes"))hashes.add(hash.getAsString());
                if(hashes.size()!=media.chunks().size() || media.chunks().keySet().stream().anyMatch(image->!hashes.contains(image.hash()))){
                    fail(p,"mediaInvalid");return;
                }
            }
            if(!transfers.containsKey(id))ready.add(id);
        }else fail(p,Set.of("dimension","chunks","dead","mediaInvalid").contains(reason)?reason:"error");
    }
    boolean valid(long now) {
        for(var player:participants.values()){
            if(!available(player))fail(player,"disconnected");
            else if(now>deadline && !ready.contains(player.getUUID()))fail(player,"timeout");
        }
        return problem.isEmpty();
    }
}
