package dev.abros.rivet.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.network.Protocol;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Observer never manually refreshes after the other administrator's committed packet. */
@EventBusSubscriber(modid="rivet",value=Dist.CLIENT)
public final class ReportsHarness {
    private static String address,role,request;
    private static int phase=-1;
    private static long deadline,settled,committedAt,prunedAt;
    private static int leakedHints;
    private static boolean seeded,mutatorReady,go,committed,revoked,probeReady,pruned,finish,done;
    private static JsonObject reply;
    @SubscribeEvent public static void chat(net.neoforged.neoforge.client.event.ClientChatReceivedEvent event) {
        if(address==null)return;
        switch(event.getMessage().getString()) {
            case "RIVET_REPORTS_SEEDED"->seeded=true;
            case "RIVET_REPORTS_MUTATOR_READY"->mutatorReady=true;
            case "RIVET_REPORTS_GO"->go=true;
            case "RIVET_REPORTS_COMMITTED"->{committed=true;committedAt=System.currentTimeMillis();}
            case "RIVET_REPORTS_REVOKED"->revoked=true;
            case "RIVET_REPORTS_PROBE_READY"->probeReady=true;
            case "RIVET_REPORTS_PRUNED"->{pruned=true;prunedAt=System.currentTimeMillis();}
            case "RIVET_REPORTS_FINISH"->finish=true;
        }
    }
    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event) {
        address=System.getenv("RIVET_REPORTS_ADDRESS");if(address==null||done)return;
        var mc=Minecraft.getInstance();long now=System.currentTimeMillis();
        try {
            if(phase<0) {
                if(!(mc.screen instanceof TitleScreen))return;
                role=System.getenv("RIVET_REPORTS_ROLE");deadline=now+120000;
                var handler=Protocol.featureState;Protocol.featureState=packet->{if(revoked&&role.equals("mutator")&&Json.opt(packet,"kind","").equals("changed")&&java.util.Set.of("reports","myReports").contains(Json.opt(packet,"section","")))leakedHints++;if(request!=null&&request.equals(Json.opt(packet,"request","")))reply=packet.deepCopy();handler.accept(packet);};
                mc.options.guiScale().set(2);mc.resizeDisplay();
                ConnectScreen.startConnecting(new TitleScreen(),mc,ServerAddress.parseString(address),new ServerData("Reports test",address,ServerData.Type.OTHER),false,null);
                phase=0;return;
            }
            if(now>deadline)throw new IllegalStateException("Reports timeout phase="+phase+" role="+role);
            if(finish){if(leakedHints!=0)throw new IllegalStateException("Revoked/non-owner client received report change hints");System.out.println("RIVET_REPORTS_CLIENT_OK role="+role+" actualQueue=true actualPacket=true retention=true noPrivateHints=true");done=true;mc.stop();return;}
            if(mc.player==null||!ServerMenuClient.available())return;
            if(role.equals("mutator")&&revoked){
                if(leakedHints!=0)throw new IllegalStateException("Revoked/non-owner client received report change hints");
                if(phase==5){
                    mc.setScreen(null);settled=now+700;phase=6;
                }else if(phase==6&&now>=settled){request=UUID.randomUUID().toString();reply=null;
                    var probe=Json.parse("{\"action\":\"subscribe\",\"section\":\"reports\",\"id\":\"\"}");probe.addProperty("request",request);
                    ServerMenuClient.request(probe);phase=7;
                }else if(phase==7&&reply!=null){if(!reply.has("error")||!Json.opt(reply,"code","").equals("FORBIDDEN"))throw new IllegalStateException("Forged reports subscription was accepted after revocation");command("probe");phase=8;}
                return;
            }
            if(!ServerMenuClient.may("rivet.reports"))return;
            if(phase==0) {
                if(mc.screen!=null)return;
                if(role.equals("observer")){command("seed");phase=1;}
                else {mc.setScreen(new ReportQueueScreen(null,"all"));phase=2;}
                return;
            }
            if(phase==1){if(!seeded)return;mc.setScreen(new ReportQueueScreen(null,"all"));phase=2;return;}
            if(!(mc.screen instanceof ReportQueueScreen screen))throw new IllegalStateException("Report queue was replaced");
            if((boolean)field(screen,"busy"))return;
            if((boolean)field(screen,"failed"))throw new IllegalStateException("Report queue request failed");
            var rows=(JsonArray)field(screen,"rows");
            if(phase==2) {
                if(rows.size()!=1||rows.get(0).getAsJsonObject().get("revision").getAsLong()!=1)return;
                UiGeometryHarness.verify(screen);
                if(role.equals("observer"))System.out.println("RIVET_REPORTS_WATCH_READY");else command("ready");
                phase=3;return;
            }
            if(role.equals("observer")) {
                if(phase==3&&mutatorReady) {
                    // The second login invalidates menus. Let that existing refresh settle before the mutation.
                    if((long)field(screen,"dirtyAt")!=0){settled=0;return;}
                    if(settled==0){settled=now+1000;return;}if(now<settled)return;
                    command("go");phase=4;return;
                }
                if(phase==4&&committed) {
                    if(rows.size()==1&&rows.get(0).getAsJsonObject().get("revision").getAsLong()==2) {
                        if(!Json.str(rows.get(0).getAsJsonObject(),"priority").equals("high"))throw new IllegalStateException("Updated queue has wrong priority");
                        UiGeometryHarness.verify(screen);command("revoke");phase=5;return;
                    }
                    if(now>committedAt+8000)throw new IllegalStateException("Committed report change did not refresh the other administrator's open queue");
                }
                if(phase==5&&probeReady){command("prune");phase=6;return;}
                if(phase==6&&pruned){
                    if(rows.isEmpty()&&now>=prunedAt+1500){UiGeometryHarness.verify(screen);command("finish");phase=7;return;}
                    if(now>prunedAt+8000)throw new IllegalStateException("Committed retention did not refresh the open queue");
                }
            } else {
                if(phase==3&&go) {
                    var row=rows.get(0).getAsJsonObject();var packet=Json.parse("{\"action\":\"reportManage\",\"operation\":\"classify\",\"category\":\"technical\",\"priority\":\"high\"}");
                    packet.add("id",row.get("id"));packet.add("revision",row.get("revision"));
                    request=UUID.randomUUID().toString();packet.addProperty("request",request);
                    packet.addProperty("operationId",UUID.randomUUID().toString());packet.addProperty("issuedAt",now);
                    ServerMenuClient.request(packet);phase=4;return;
                }
                if(phase==4&&reply!=null) {
                    if(reply.has("error")||!reply.has("report")||reply.getAsJsonObject("report").get("revision").getAsLong()!=2)throw new IllegalStateException("Actual report mutation failed");
                    command("committed");phase=5;
                }
            }
        } catch(Throwable failure){System.out.println("RIVET_REPORTS_CLIENT_FAILED role="+role+" phase="+phase);failure.printStackTrace();done=true;mc.stop();}
    }
    private static Object field(ReportQueueScreen screen,String name)throws Exception {var field=ReportQueueScreen.class.getDeclaredField(name);field.setAccessible(true);return field.get(screen);}
    private static void command(String command){Minecraft.getInstance().player.connection.sendCommand("reportsFixture "+command);}
    private ReportsHarness(){}
}
