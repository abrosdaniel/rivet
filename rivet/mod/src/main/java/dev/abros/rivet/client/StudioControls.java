package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioRun;
import net.minecraft.client.gui.components.Button;
import java.util.List;

/** Only the common HUD cursor can dispatch director actions. Layout previews are inert. */
final class StudioControls {
    private String lastHint="";
    private List<Button> attached=List.of();

    static StudioRun.Snapshot active(){
        return ClientStudio.director ? ClientStudio.active() : null;
    }
    static boolean editable(){
        return active()!=null || ClientStudio.available() &&
            (ClientStudio.canPreview() || ServerMenuClient.may("rivet.studio.direct"));
    }
    void sync(HudInteractionScreen screen){
        var run=active();
        List<Button> next=run==null || screen.layoutEditing()?List.of():
            StudioHud.INSTANCE.controls(screen.width,screen.height,run);
        if(run!=null && next.size()>=2){
            String waiting=ClientStudio.outside;
            var pause=next.get(1);
            String hint=pause.getMessage().getString()+(waiting.isBlank()?"":" · "+Client.text("studio.absent")+" · "+waiting);
            if(!ClientStudio.loading.isBlank())hint+="\n"+Client.text("studio.camLoading")+" "+ClientStudio.loading;
            if(!hint.equals(lastHint) || next!=attached){
                pause.setTooltip(net.minecraft.client.gui.components.Tooltip.create(net.minecraft.network.chat.Component.literal(hint)));
                lastHint=hint;
            }
        }
        if(next==attached)return;
        screen.attachStudio(next);
        attached=next;
    }
    void reset(){attached=List.of();}
}
