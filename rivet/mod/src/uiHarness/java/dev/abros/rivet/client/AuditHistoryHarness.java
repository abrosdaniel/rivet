package dev.abros.rivet.client;

import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.PagedMenuController;
import java.util.HashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Scrolls the real history consumer past 1010 rows, then checks current-N and reconnect. */
@EventBusSubscriber(modid="rivet",value=Dist.CLIENT)
public final class AuditHistoryHarness {
    private static String address,signal="";
    private static int phase=-1,maxRows,checks;
    private static long deadline,next;
    private static boolean done;
    @SubscribeEvent public static void chat(net.neoforged.neoforge.client.event.ClientChatReceivedEvent event){
        if(address!=null&&event.getMessage().getString().startsWith("RIVET_AUDIT_"))signal=event.getMessage().getString();
    }
    @SubscribeEvent public static void tick(net.neoforged.neoforge.client.event.ClientTickEvent.Post event){
        address=System.getenv("RIVET_AUDIT_HISTORY_ADDRESS");if(address==null||done)return;
        var mc=Minecraft.getInstance();long now=System.currentTimeMillis();
        try{
            if(phase<0){if(!(mc.screen instanceof TitleScreen))return;deadline=now+240000;mc.options.guiScale().set(2);mc.resizeDisplay();connect();phase=0;return;}
            if(now>deadline)throw new IllegalStateException("History consumer deadline phase="+phase+" maxRows="+maxRows+" screen="+(mc.screen==null?"none":mc.screen.getClass().getSimpleName()));
            if(phase==7){if(now<next)return;connect();phase=8;return;}
            if(mc.player==null||!ServerMenuClient.available()||!ServerMenuClient.admin())return;
            if(phase==0){if(mc.screen!=null)return;command("seed");phase=1;return;}
            if(phase==1){if(!signal.equals("RIVET_AUDIT_SEED"))return;FeatureListScreen.open(null,"history");phase=2;return;}
            if(phase==3){if(!signal.equals("RIVET_AUDIT_LOWER"))return;FeatureListScreen.open(null,"history");phase=4;maxRows=0;return;}
            if(phase==5){if(!signal.equals("RIVET_AUDIT_CLEANUP"))return;mc.level.disconnect();mc.disconnect();next=now+1000;phase=7;return;}
            if(phase==8){if(mc.screen!=null)return;FeatureListScreen.open(null,"history");phase=9;maxRows=0;return;}
            if(phase==10){if(!signal.equals("RIVET_AUDIT_FINISH"))return;done=true;System.out.println("RIVET_AUDIT_HISTORY_OK largeRows=1100 retained=100 reconnect=true checks="+checks);mc.stop();return;}
            if(!(mc.screen instanceof FeatureListScreen screen)||!screen.kind.equals("history"))throw new IllegalStateException("History screen was replaced at phase="+phase);
            var controller=(PagedMenuController)field(screen,"controller");
            check(!controller.failed(),"History request failed: "+controller.error());if(controller.busy())return;
            var rows=controller.entries();int expected=phase==2?1100:100;
            if(rows.size()>maxRows){maxRows=rows.size();if(maxRows%100==0)System.out.println("RIVET_AUDIT_PROGRESS phase="+phase+" rows="+maxRows+" loadedPage="+controller.loadedPage());}
            check(rows.size()<=expected,"History escaped the current visible limit");
            var ids=new HashSet<String>();for(int i=0;i<rows.size();i++){var row=rows.get(i).getAsJsonObject();check(ids.add(Json.str(row,"id")),"History contains duplicate rows");check(Json.str(row,"detail").equals("detail "+(1099-i)),"History cursor changed newest-first order");}
            if(controller.more()){
                if(controller.nextAllowed()){var box=screen.scrollLayout().viewport();screen.mouseScrolled(box.x()+box.width()/2d,box.y()+5,0,-1000);}
                return;
            }
            check(rows.size()==expected,"History ended before all retained rows");UiGeometryHarness.verify(screen);
            if(phase==2){System.out.println("RIVET_AUDIT_LARGE_OK rows=1100");command("lower");phase=3;}
            else if(phase==4){command("cleanup");phase=5;}
            else if(phase==9){command("finish");phase=10;}
        }catch(Throwable failure){done=true;System.out.println("RIVET_AUDIT_HISTORY_FAILED phase="+phase+" maxRows="+maxRows);failure.printStackTrace();mc.stop();}
    }
    private static Object field(Object target,String name)throws Exception{var field=target.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(target);}
    private static void command(String operation){Minecraft.getInstance().player.connection.sendCommand("auditHistoryFixture "+operation);}
    private static void connect(){var mc=Minecraft.getInstance();ConnectScreen.startConnecting(new TitleScreen(),mc,ServerAddress.parseString(address),new ServerData("Audit history",address,ServerData.Type.OTHER),false,null);}
    private static void check(boolean condition,String message){checks++;if(!condition)throw new IllegalStateException(message);}
    private AuditHistoryHarness(){}
}
