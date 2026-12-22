package dev.abros.rivet.server;

import dev.abros.rivet.core.CommunityReports;
import dev.abros.rivet.core.Json;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Coordinates two real clients; the mutation itself uses the ordinary reportManage packet. */
@EventBusSubscriber(modid="rivet")
public final class ReportsFixture {
    private static String report;
    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if(!"true".equals(System.getenv("RIVET_REPORTS_FIXTURE")))return;
        var root=Commands.literal("reportsFixture").requires(source->source.getEntity() instanceof ServerPlayer p&&java.util.Set.of("RivetReportA","RivetReportB").contains(p.getGameProfile().getName()));
        for(String operation:java.util.List.of("seed","ready","go","committed","revoke","probe","prune","finish"))
            root.then(Commands.literal(operation).executes(context->run(context.getSource().getPlayerOrException(),operation)));
        event.getDispatcher().register(root);
    }
    private static int run(ServerPlayer player,String operation) {
        var server=player.server;String name=player.getGameProfile().getName();
        if(operation.equals("seed")) {
            if(!name.equals("RivetReportA")||report!=null)throw new IllegalStateException("Wrong seed owner");
            var who=player.getUUID();
            ServerFeatures.storage(()->{
                try {
                    String created=new CommunityReports(ServerFeatures.communityStore()).submit(who,"Report owner",Json.parse("{\"message\":\"Two administrator regression\"}"),System.currentTimeMillis());
                    server.execute(()->{report=created;signal(server,"SEEDED");});
                } catch(Exception failure){failed(failure);}
            });
        } else if(operation.equals("ready")) {
            if(!name.equals("RivetReportB")||report==null||server.getPlayerCount()!=2)throw new IllegalStateException("Two connected administrators are required");
            signal(server,"MUTATOR_READY");
        } else if(operation.equals("go")) {
            if(!name.equals("RivetReportA"))throw new IllegalStateException("Wrong observer");
            signal(server,"GO");
        } else if(operation.equals("committed")) {
            if(!name.equals("RivetReportB"))throw new IllegalStateException("Wrong mutator");
            var expected=report;
            ServerFeatures.storage(()->{
                try {
                    var current=ServerFeatures.communityStore().record("reports",expected);
                    if(current==null||current.get("revision").getAsLong()!=2||!Json.str(current,"priority").equals("high"))throw new IllegalStateException("Real mutation did not commit");
                    server.execute(()->{System.out.println("RIVET_REPORTS_MUTATION_COMMITTED packet=true administrators=2");signal(server,"COMMITTED");});
                } catch(Exception failure){failed(failure);}
            });
        } else if(operation.equals("revoke")) {
            if(!name.equals("RivetReportA"))throw new IllegalStateException("Wrong observer");
            var other=server.getPlayerList().getPlayerByName("RivetReportB");
            if(other==null)throw new IllegalStateException("Missing mutator");
            server.getPlayerList().deop(other.getGameProfile());
            if(ServerFeatures.allowedAction(other,"reports"))throw new IllegalStateException("Fixture did not revoke report access");
            ServerFeatures.sendState(other,false);signal(server,"REVOKED");
        } else if(operation.equals("probe")) {
            if(!name.equals("RivetReportB")||ServerFeatures.allowedAction(player,"reports"))throw new IllegalStateException("Access must remain revoked");
            signal(server,"PROBE_READY");
        } else if(operation.equals("prune")) {
            if(!name.equals("RivetReportA"))throw new IllegalStateException("Wrong observer");
            var other=server.getPlayerList().getPlayerByName("RivetReportB");
            // Preserve a stale formerly-authorized lease to test delivery-time permission checks.
            ServerClientDelivery.views().subscribe(other.getUUID(),ServerDataRuntime.sessions().current(other.getUUID()),"reports","",System.currentTimeMillis());
            ServerFeatures.storage(()->{try{
                var store=ServerFeatures.communityStore();
                store.transaction(()->{var row=store.record("reports",report);row.addProperty("status","resolved");row.addProperty("resolvedAt",System.currentTimeMillis()-40*86400000L);store.record("reports",report,row);new CommunityReports(store).prune(System.currentTimeMillis());});
                if(store.record("reports",report)!=null)throw new IllegalStateException("Retention did not commit");
                server.execute(()->{System.out.println("RIVET_REPORTS_RETENTION_COMMITTED bounded=true");signal(server,"PRUNED");});
            }catch(Exception failure){failed(failure);}});
        } else {
            if(!name.equals("RivetReportA"))throw new IllegalStateException("Wrong observer");
            System.out.println("RIVET_REPORTS_SERVER_OK packet=true administrators=2 retention=true revokedLease=true");signal(server,"FINISH");
        }
        return 1;
    }
    private static void signal(MinecraftServer server,String event) {
        for(var player:server.getPlayerList().getPlayers())player.sendSystemMessage(Component.literal("RIVET_REPORTS_"+event));
    }
    private static void failed(Exception failure){System.out.println("RIVET_REPORTS_SERVER_FAILED");failure.printStackTrace();}
    private ReportsFixture(){}
}
