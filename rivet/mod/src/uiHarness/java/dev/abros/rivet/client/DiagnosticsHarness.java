package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.*;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

@EventBusSubscriber(modid="rivet",value=Dist.CLIENT)
public final class DiagnosticsHarness {
    private static final String ADDRESS=System.getenv("RIVET_DIAGNOSTICS_ADDRESS");
    private static int phase=-1,scale=1,saved;private static long deadline,legacyAt;private static boolean done,legacySent;
    private static String last="",lastStatus="";
    @SubscribeEvent public static void chat(net.neoforged.neoforge.client.event.ClientChatReceivedEvent event){
        if(ADDRESS==null)return;String text=event.getMessage().getString();
        if(text.contains("rivet/diagnostics/report-"))saved++;
        if(text.startsWith("DIAGNOSTICS_"))last=text;
        if(text.startsWith("Rivet ")&&text.contains("\nAuth: "))lastStatus=text;
    }
    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event){
        if(ADDRESS==null||done)return;var mc=Minecraft.getInstance();
        try {
            if(phase==-1){if(!(mc.screen instanceof TitleScreen))return;deadline=System.currentTimeMillis()+120000;ConnectScreen.startConnecting(new TitleScreen(),mc,ServerAddress.parseString(ADDRESS),new ServerData("Diagnostics fixture",ADDRESS,ServerData.Type.OTHER),false,null);phase=0;return;}
            if(System.currentTimeMillis()>deadline||last.equals("DIAGNOSTICS_FIXTURE_ERROR"))throw new IllegalStateException("Diagnostics timeout/failure phase="+phase);
            if(mc.player==null||!ServerMenuClient.may("rivet.diagnostics"))return;
            if(phase==0){command("diagnosticsFixture prepare");phase=1;return;}
            if(phase==1){if(!last.equals("DIAGNOSTICS_QUEUE_READY"))return;open();phase=2;return;}
            if(phase==2){if(!dashboard(true))return;if(++scale<=3){open();return;}mc.setScreen(null);lastStatus="";command("rivet status");phase=20;return;}
            if(phase==20){if(lastStatus.isEmpty())return;status(true);scale=1;legacy();phase=21;return;}
            if(phase==21){if(!legacyReady(true))return;if(++scale<=3){legacy();return;}mc.setScreen(null);command("rivet status export");phase=3;return;}
            if(phase==3){if(saved!=1)return;command("diagnosticsFixture healthyReport");phase=4;return;}
            if(phase==4){if(!last.equals("DIAGNOSTICS_HEALTHY_REPORT_OK"))return;command("diagnosticsFixture closePool");phase=5;return;}
            if(phase==5){if(!last.equals("DIAGNOSTICS_POOL_CLOSED"))return;scale=1;open();phase=6;return;}
            if(phase==6){if(!dashboard(false))return;if(++scale<=3){open();return;}mc.setScreen(null);lastStatus="";command("rivet status");phase=22;return;}
            if(phase==22){if(lastStatus.isEmpty())return;status(false);scale=1;legacy();phase=23;return;}
            if(phase==23){if(!legacyReady(false))return;if(++scale<=3){legacy();return;}mc.setScreen(null);command("rivet status export");phase=7;return;}
            if(phase==7){if(saved!=2)return;command("diagnosticsFixture unavailableReport");phase=8;return;}
            if(phase==8){if(!last.equals("DIAGNOSTICS_UNAVAILABLE_REPORT_OK"))return;System.out.println("RIVET_DIAGNOSTICS_OK scales=3 saturation=true poolFailure=true export=true privacy=true legacy=true status=true");done=true;mc.stop();}
        }catch(Throwable failure){done=true;System.out.println("RIVET_DIAGNOSTICS_FAILED phase="+phase);failure.printStackTrace();mc.stop();}
    }
    private static void command(String command){Minecraft.getInstance().player.connection.sendCommand(command);}
    private static String availability(boolean healthy){return Client.text(healthy?"core.available_e9ce37f1":"core.unavailable_b0beb52f");}
    private static void status(boolean healthy){if(!lastStatus.endsWith(availability(healthy)))throw new IllegalStateException("Status command returned misleading database state");}
    private static void legacy(){var mc=Minecraft.getInstance();mc.setScreen(null);mc.options.guiScale().set(scale);mc.resizeDisplay();legacyAt=System.currentTimeMillis()+600;legacySent=false;}
    private static boolean legacyReady(boolean healthy)throws Exception{
        if(!legacySent&&System.currentTimeMillis()>=legacyAt){ServerMenuClient.request("diagnostics");legacySent=true;}
        if(!(Minecraft.getInstance().screen instanceof TextScreen screen))return false;
        var field=TextScreen.class.getDeclaredField("text");field.setAccessible(true);String text=(String)field.get(screen);
        if(!text.contains("PostgreSQL: "+availability(healthy)+" · ")||!text.contains(Minecraft.getInstance().player.getGameProfile().getName()))throw new IllegalStateException("Legacy diagnostics consumer lost data");
        UiGeometryHarness.verify(screen);return true;
    }
    private static void open(){var mc=Minecraft.getInstance();mc.options.guiScale().set(scale);mc.resizeDisplay();mc.setScreen(new AdminDashboardScreen(null,true));}
    private static boolean dashboard(boolean healthy)throws Exception{
        var screen=(AdminDashboardScreen)Minecraft.getInstance().screen;
        var field=AdminDashboardScreen.class.getDeclaredField("busy");field.setAccessible(true);if(field.getBoolean(screen))return false;
        field=AdminDashboardScreen.class.getDeclaredField("data");field.setAccessible(true);var data=(JsonObject)field.get(screen);
        if(!data.has("databaseHealthy")||data.get("databaseHealthy").getAsBoolean()!=healthy||!data.has("queues"))throw new IllegalStateException("Dashboard unavailable or misleading during pool failure");
        field=AdminDashboardScreen.class.getDeclaredField("lines");field.setAccessible(true);String lines=field.get(screen).toString();
        var trade=data.getAsJsonObject("trade");String tradeState=dev.abros.rivet.core.Json.opt(trade,"state","");
        if(healthy?!java.util.Set.of("READY","BUSY").contains(tradeState):!tradeState.equals("FAILED"))throw new IllegalStateException("Dashboard lost Trade health");
        if(!healthy&&!lines.replaceAll("[\\s,\\[\\]]","").contains(Client.text("ui.trade.health.failed").replaceAll("[\\s,\\[\\]]","")))throw new IllegalStateException("Trade recovery guidance missing");
        if(!compact(lines).contains(compact(Client.tr("ui.trade.health.disk",trade.get("journalBytes").getAsLong()/1048576,
            trade.get("checkpointBytes").getAsLong()/1048576,trade.get("usableBytes").getAsLong()/1048576,
            Math.max(0,System.currentTimeMillis()-trade.get("diskCheckedAt").getAsLong())/1000).getString().split(" · ")[0])))throw new IllegalStateException("Trade disk diagnostics missing");
        if(!healthy&&!lines.contains(Client.text("ui.database_unavailable")))throw new IllegalStateException("Unavailable database not explained");
        if(healthy){var row=data.getAsJsonObject("queues").getAsJsonObject("WRITE");if(row.get("queued").getAsInt()!=256||row.get("oldestAgeMillis").getAsLong()==0)throw new IllegalStateException("Queue age missing in actual dashboard");}
        UiGeometryHarness.verify(screen);
        if(healthy&&scale==3)partialTrade(screen,data);
        return true;
    }
    private static String compact(String text){return text.replaceAll("[\\s,\\[\\]]","");}
    private static void partialTrade(AdminDashboardScreen screen,JsonObject original)throws Exception{
        var field=AdminDashboardScreen.class.getDeclaredField("data");field.setAccessible(true);
        try{
            for(String json:java.util.List.of("null","{}","{\"state\":{}}","{\"state\":\"READY\",\"queue\":{}}",
                    "{\"state\":\"FAILED\",\"queue\":false}","{\"diskCheckedAt\":1}",
                    "{\"state\":\"READY\",\"queue\":{\"active\":1.5,\"queued\":-1,\"capacity\":64,\"rejected\":0}}")){
                var partial=original.deepCopy();partial.add("trade",com.google.gson.JsonParser.parseString(json));
                field.set(screen,partial);screen.init(Minecraft.getInstance(),screen.width,screen.height);UiGeometryHarness.verify(screen);
            }
        }finally{field.set(screen,original);screen.init(Minecraft.getInstance(),screen.width,screen.height);}
        System.out.println("RIVET_TRADE_DIAGNOSTICS_PARTIAL_OK cases=7");
    }
}
