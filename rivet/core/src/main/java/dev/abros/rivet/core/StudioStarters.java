package dev.abros.rivet.core;

import java.util.List;
import java.util.UUID;
import static dev.abros.rivet.core.StudioMotion.*;
import static dev.abros.rivet.core.StudioProject.Cue;
import static dev.abros.rivet.core.StudioProject.Kind;

/** Each insertion is an ordinary editable cue with its own identity. */
public final class StudioStarters {
    private StudioStarters(){}

    public static Cue intro(String text){
        var enter=new Edge(Style.BELOW,750,Curve.of(Ease.OUT));
        var leave=new Edge(Style.FADE,650,Curve.of(Ease.IN));
        var motion=new StudioMotion(enter,leave,Pause.FREEZE,List.of(
            new Key(Channel.SCALE,0,92,Curve.of(Ease.OUT)),
            new Key(Channel.SCALE,1100,100,Curve.of(Ease.BOTH)),
            new Key(Channel.SCALE,5000,105,Curve.of(Ease.BOTH))));
        return new Cue(UUID.randomUUID(),Kind.TITLE,0,5000,text).animate(motion);
    }

    public static Cue flash(){
        var fade=new StudioFade(0xffffff,85,180,620);
        return new Cue(UUID.randomUUID(),Kind.FADE,0,900,"",null,null,null,fade.keys(900));
    }

    public static Cue chime(StudioAsset asset){
        if(!StudioAsset.CHIME.equals(asset.name()))throw new IllegalArgumentException("Expected bundled chime");
        var mix=new StudioMix(75,false,false,"",null);
        var motion=new StudioMotion(new Edge(Style.NONE,0,Curve.of(Ease.LINEAR)),
            new Edge(Style.FADE,150,Curve.of(Ease.BOTH)),Pause.FREEZE,List.of());
        return new Cue(UUID.randomUUID(),Kind.SOUND,0,2000,"",null,null,null,null,null,null,asset,mix,null).animate(motion);
    }
}
