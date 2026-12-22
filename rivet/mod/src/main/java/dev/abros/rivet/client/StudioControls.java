package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioRun;
import net.minecraft.client.gui.components.Button;
import java.util.List;

/** Only the common HUD cursor can dispatch director actions. Layout previews are inert. */
final class StudioControls {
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
        if(next==attached)return;
        screen.attachStudio(next);
        attached=next;
    }
    void reset(){attached=List.of();}
}
