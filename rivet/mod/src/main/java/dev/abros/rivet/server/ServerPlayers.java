package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;

/** Game-thread capture and delivery around the player-list application service. */
final class ServerPlayers {
    static void request(ServerPlayer player, JsonObject request, CommunityStore store) {
        var copy=request.deepCopy();
        int page=ServerFeatures.bounded(copy,"page",1000);
        var query=new PlayerList.Query(Json.opt(copy,"query",""),Json.opt(copy,"cursor",""),
                !copy.has("all")||!copy.get("all").getAsBoolean());
        var capture=new ArrayList<PlayerList.Online>();
        for(var online:player.server.getPlayerList().getPlayers()) {
            var metadata=ServerIntegration.luckPermsEnabled()?ServerPermissions.profile(online):null;
            capture.add(new PlayerList.Online(online.getUUID(),online.getGameProfile().getName(),
                    metadata==null?null:Json.opt(metadata,"prefix",""),metadata==null?null:Json.opt(metadata,"suffix","")));
        }
        var snapshot=List.copyOf(capture);
        var live=ServerPlayerStatistics.live();var viewer=player.getUUID();
        var service=new PlayerList(store,ServerIntegration.supports(player,"player-statistics")?ServerPlayerStatistics.store():null);
        ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.READ,()->{
            try {
                var result=service.read(viewer,query,snapshot,live);
                var data=ServerFeatures.message("players","");
                data.addProperty("page",page);data.addProperty("request",Json.opt(copy,"request",""));
                data.add("nextCursor",result.get("nextCursor"));data.add("players",result.get("entries"));
                player.server.execute(Messages.capture(()->{
                    if(!current(player,store))return;
                    data.add("actions",ServerExtras.actions(player));
                    ServerFeatures.sendPage(player,copy,data);
                }));
            } catch(Exception failure) {
                player.server.execute(Messages.capture(()->{
                    if(current(player,store))ServerFeatures.sendFailure(player,copy,failure);
                }));
            }
        });
    }

    private static boolean current(ServerPlayer player,CommunityStore store) {
        return ServerFeatures.communityStore()==store&&ServerFeatures.currentPlayer(player)
                &&AuthServer.authenticated(player)&&ServerIntegration.supports(player,"players");
    }
    private ServerPlayers() {}
}
