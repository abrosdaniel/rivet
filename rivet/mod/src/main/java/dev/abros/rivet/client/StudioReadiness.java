package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

final class StudioReadiness {
    private static JsonObject pending;
    private static long deadline;
    private static java.util.Set<String> prepared=java.util.Set.of();
    private static String reported="";
    private static long reportAt;
    private static boolean last;
    static void reset(){
        pending=null;current=reported="";reportAt=0;prepared=java.util.Set.of();
    }
    static void report(String ticket,StudioRun.Snapshot state,Integer drift,boolean free){
        if(ticket.isEmpty())return;
        var path=state.scene().camera();
        long ms=ClientStudio.position(state);
        boolean visible=true;
        if(!free && path!=null && path.at(ms,state.scene().length())!=null){
            var mc=Minecraft.getInstance();
            if(mc.level==null || mc.player==null)return;
            var pose=path.sample(ms,state.scene().length(),StudioCamera.body());
            visible=mc.level.dimension().location().toString().equals(path.dimension()) &&
                StudioTerrainClient.loaded(pose.x(),pose.z());
        }
        if(ticket.equals(reported) && ClientStudio.now()<reportAt && last==visible)return;
        last=visible;reported=ticket;reportAt=ClientStudio.now()+1000;
        var q=new JsonObject();q.addProperty("action","studioAck");q.addProperty("ticket",ticket);
        if(drift!=null)q.addProperty("drift",drift);
        q.addProperty("visible",visible);ServerMenuClient.request(q);
    }
    static void tick(){
        if(pending==null)return;
        if(Minecraft.getInstance().level==null){pending=null;return;}
        if(!loaded(pending) && ClientStudio.now()<deadline)return;
        var probe=pending;pending=null;
        if(!loaded(probe))answer(Json.str(probe,"ticket"),"chunks",java.util.Set.of());
        else answer(Json.str(probe,"ticket"),reason(probe),prepared);
        prepared=java.util.Set.of();
    }
    private static boolean loaded(JsonObject probe){
        if(!probe.has("startCamera"))return true;
        var pose=Json.GSON.fromJson(probe.get("startCamera"),StudioPath.Pose.class);
        if(!probe.has("nearby"))return StudioTerrainClient.loaded(pose.x(),pose.z());
        var level=Minecraft.getInstance().level;
        if(level==null)return false;
        int cx=net.minecraft.util.Mth.floor(pose.x())>>4,cz=net.minecraft.util.Mth.floor(pose.z())>>4;
        for(int x=cx-1;x<=cx+1;x++)for(int z=cz-1;z<=cz+1;z++){
            if(level.getWorldBorder().isWithinBounds(new BlockPos(x*16+8,0,z*16+8)) &&
                !StudioTerrainClient.loaded(x*16+8,z*16+8))return false;
        }
        return true;
    }
    private static String current="";
    static void respond(JsonObject probe) {
        StudioTextures.policy(probe);
        pending=null;prepared=java.util.Set.of();
        String ticket=Json.str(probe,"ticket");
        String issue=reason(probe);
        long wait=probe.has("worldWait")?Math.clamp(probe.get("worldWait").getAsInt(),1,3600)*1000L:13000;
        current=ticket;deadline=ClientStudio.now()+wait;
        if(!issue.equals("ready") || !probe.has("images")){
            answer(ticket,issue,java.util.Set.of());return;
        }
        var manifest=java.util.List.of(Json.GSON.fromJson(probe.get("images"),StudioAsset[].class));
        var hashes=manifest.stream().map(StudioAsset::hash).collect(java.util.stream.Collectors.toSet());
        StudioTextures.prepare(ticket,manifest,true,ok->{
            boolean complete=ok && manifest.stream().allMatch(StudioTextures::ready);
            if(!ticket.equals(current))return;
            if(complete && !loaded(probe)){
                deadline=ClientStudio.now()+wait;pending=probe;prepared=hashes;
                answer(ticket,"materials",hashes);
            }else answer(ticket,complete?reason(probe):"mediaInvalid",hashes);
        },needed->answer(ticket,"need",needed));
    }
    private static void answer(String ticket,String reason,java.util.Set<String> hashes){
        var reply=new JsonObject();
        reply.addProperty("action","studioAck");
        reply.addProperty("ticket",ticket);
        reply.addProperty("reason",reason);
        if(!hashes.isEmpty())reply.add("hashes",Json.GSON.toJsonTree(java.util.List.copyOf(hashes)));
        if(reason.equals("need"))StudioTextures.offsets(reply,hashes);
        ServerMenuClient.request(reply);
    }

    private static String reason(JsonObject probe) {
        var mc=Minecraft.getInstance();
        if(mc.level==null || mc.player==null || !mc.player.isAlive())return "dead";
        var origin=StudioCamera.body();
        int remaining=1024;
        for(var element:probe.getAsJsonArray("paths")){
            var path=Json.GSON.fromJson(element,StudioPath.class);
            if(!mc.level.dimension().location().toString().equals(path.dimension()))return "dimension";
            if(probe.has("stream"))continue;
            var previous=origin;
            for(int i=0;i<=path.shots().size();i++) {
                if(i==path.shots().size() && path.returnMs()==0)break;
                var pose=i==path.shots().size()?origin:path.shots().get(i).pose();
                double distance=Math.hypot(previous.x()-pose.x(),previous.z()-pose.z());
                int steps=Math.max(1,(int)Math.ceil(distance/4));
                if(steps>remaining)return "chunks";
                remaining-=steps;
                for(int n=1;n<=steps;n++){
                    var sample=previous.interpolate(pose,n/(float)steps);
                    if(!StudioTerrainClient.loaded(sample.x(),sample.z()))return "chunks";
                }
                previous=pose;
            }
        }
        return "ready";
    }
    private StudioReadiness(){}
}
