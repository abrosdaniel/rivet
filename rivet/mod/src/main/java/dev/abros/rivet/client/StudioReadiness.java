package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

final class StudioReadiness {
    static void respond(JsonObject probe) {
        String ticket=Json.str(probe,"ticket");
        String issue=reason(probe);
        if(!issue.equals("ready") || !probe.has("images")){
            answer(ticket,issue,java.util.Set.of());return;
        }
        var manifest=java.util.List.of(Json.GSON.fromJson(probe.get("images"),StudioAsset[].class));
        var hashes=manifest.stream().map(StudioAsset::hash).collect(java.util.stream.Collectors.toSet());
        StudioTextures.prepare(ticket,manifest,true,ok->{
            boolean complete=ok && manifest.stream().allMatch(StudioTextures::ready);
            answer(ticket,complete?reason(probe):"mediaInvalid",hashes);
        },needed->answer(ticket,"need",needed));
    }
    private static void answer(String ticket,String reason,java.util.Set<String> hashes){
        var reply=new JsonObject();
        reply.addProperty("action","studioAck");
        reply.addProperty("ticket",ticket);
        reply.addProperty("reason",reason);
        if(!hashes.isEmpty())reply.add("hashes",Json.GSON.toJsonTree(java.util.List.copyOf(hashes)));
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
                    if(!mc.level.hasChunkAt(BlockPos.containing(sample.x(),sample.y(),sample.z())))return "chunks";
                }
                previous=pose;
            }
        }
        return "ready";
    }
    private StudioReadiness(){}
}
