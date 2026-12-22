package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.MenuViewLease.Topic;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** A view unknown to production routing receives a real lease and relinquishes it on close. */
final class MenuViewChecks {
    private static final class View extends Screen implements RivetUiScreen,MenuView {
        private int changes;
        View(){super(Component.literal("Menu lease check"));}
        public Topic menuTopic(){return new Topic("groups","");}
        public void menuChanged(JsonObject hint){changes++;}
    }
    private static View view;
    private static JsonObject probe;
    private static int phase,before;
    private static long next,deadline;

    static boolean receive(JsonObject packet){
        if(!Json.opt(packet,"kind","").equals("menuViewFixture"))return false;
        probe=packet.deepCopy();return true;
    }
    static boolean step(){
        var mc=Minecraft.getInstance();long now=System.currentTimeMillis();
        if(phase==0){deadline=now+15_000;view=new View();mc.setScreen(view);phase=1;next=now+750;return false;}
        if(now>deadline)throw new IllegalStateException("Menu lease timeout phase="+phase);
        if(now<next)return false;
        if(phase==1){probe=null;mc.player.connection.sendCommand("menuViewFixture probe");phase=2;return false;}
        if(phase==2){
            if(probe==null)return false;
            require(Json.str(probe,"section").equals("groups"),"New view did not declare its server subscription");
            before=view.changes;mc.setScreen(new ChoicePopup(new ChoicePopup(view,"Inner",java.util.List.of("One"),n->{}),"Outer",java.util.List.of("Two"),n->{}));
            mc.player.connection.sendCommand("menuViewFixture change");phase=3;return false;
        }
        if(phase==3){
            if(view.changes<=before)return false;
            before=view.changes;mc.setScreen(new PauseScreen(false));next=now+750;phase=4;return false;
        }
        if(phase==4){probe=null;mc.player.connection.sendCommand("menuViewFixture probe");phase=5;return false;}
        if(phase==5){
            if(probe==null)return false;
            require(Json.str(probe,"section").isEmpty(),"Closed view kept its server subscription");
            mc.player.connection.sendCommand("menuViewFixture change");next=now+750;phase=6;return false;
        }
        require(mc.screen instanceof PauseScreen,"Invalidation reopened a closed menu");
        require(view.changes==before,"Closed view received another invalidation");
        mc.setScreen(null);
        System.out.println("RIVET_MENU_VIEW_LEASE_OK newView=true nestedChoice=true close=true");
        return true;
    }
    private static void require(boolean ok,String message){if(!ok)throw new IllegalStateException(message);}
}
