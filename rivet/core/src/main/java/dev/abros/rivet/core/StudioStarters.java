package dev.abros.rivet.core;

import java.util.List;
import java.util.UUID;
import java.util.Map;
import static dev.abros.rivet.core.StudioEffect.Type.*;
import static dev.abros.rivet.core.StudioMotion.*;
import static dev.abros.rivet.core.StudioProject.Cue;
import static dev.abros.rivet.core.StudioProject.Kind;

/** Each insertion is an ordinary editable cue with its own identity. */
public final class StudioStarters {
    private StudioStarters(){}

    public static Cue cinema(StudioEffect.Type type){
        if(!type.screenOnly())throw new IllegalArgumentException();
        boolean flash=type==StudioEffect.Type.FLASH;
        var enter=new Edge(Style.FADE,flash?30:180,Curve.of(Ease.OUT));
        var leave=new Edge(Style.FADE,flash?870:240,Curve.of(flash?Ease.OUT:Ease.BOTH));
        return new Cue(UUID.randomUUID(),Kind.EFFECT,0,type.duration,"",null,null,null,null,null,null,null,null,
            new StudioEffect(type,100,null)).animate(new StudioMotion(enter,leave,Pause.FREEZE,List.of()));
    }

    public static final List<String> PRESETS=List.of("quake","wake","warp","end","dawn","frost","cinders");

    private static Cue atmosphere(StudioEffect.Type type,Map<String,Double> values){
        var fx=new StudioEffect(type,100,null).bind(new StudioBinding(null,values,List.of()));
        var fade=new Edge(Style.FADE,500,Curve.of(Ease.BOTH));
        return new Cue(UUID.randomUUID(),Kind.EFFECT,0,10000,"",null,null,null,null,null,null,null,null,fx)
            .animate(new StudioMotion(fade,fade,Pause.FREEZE,List.of()));
    }

    // Presets expand into regular editable layers. Each insertion receives fresh identifiers.
    private static Cue layer(StudioEffect.Type type,int start,int duration,String parameter,int... points){
        var keys=new java.util.ArrayList<StudioBinding.Key>();
        for(int i=0;i<points.length;i+=2)
            keys.add(new StudioBinding.Key(parameter,points[i],points[i+1],Curve.of(Ease.BOTH)));
        var fx=new StudioEffect(type,100,null).bind(new StudioBinding(null,Map.of(),keys));
        var enter=new Edge(Style.FADE,Math.min(170,duration/8),Curve.of(Ease.OUT));
        var leave=new Edge(Style.FADE,Math.min(500,duration/3),Curve.of(Ease.BOTH));
        return new Cue(UUID.randomUUID(),Kind.EFFECT,start,duration,"",null,null,null,null,null,null,null,null,fx)
            .animate(new StudioMotion(enter,leave,Pause.FREEZE,List.of()));
    }
    public static List<Cue> preset(String id){
        return switch(id){
            case "dawn" -> List.of(
                atmosphere(FOG,Map.of("horizon",80d,"color",(double)0xffac78,"density",21d)),
                atmosphere(GRADE,Map.of("brightness",10d,"temperature",46d)),
                atmosphere(BLOOM,Map.of("gain",.85)));
            case "frost" -> List.of(
                atmosphere(FOG,Map.of("horizon",95d,"color",(double)0x91bde1,"density",45d)),
                atmosphere(GRADE,Map.of("temperature",-55d,"saturation",65d)),
                atmosphere(SNOW,Map.of("density",54d,"speed",.7)));
            case "cinders" -> List.of(
                atmosphere(FOG,Map.of("horizon",95d,"color",(double)0x963c26,"density",58d)),
                atmosphere(GRADE,Map.of("brightness",-18d,"temperature",72d)),
                atmosphere(ASHES,Map.of("density",62d)),atmosphere(SPARKS,Map.of("density",28d)));
            case "quake" -> List.of(
                layer(SHAKE,0,5000,"amplitude",0,0,650,4,1850,1,2300,5,5000,0),
                layer(MOTES,350,5650,"density",0,5,2200,95,5650,18),
                layer(VIGNETTE,0,5000,"intensity",0,5,900,60,5000,0));
            case "wake" -> List.of(
                layer(DEFOCUS,0,5500,"radius",0,30,1800,14,2400,20,5500,0),
                layer(BLOOM,0,5000,"gain",0,3,5000,0),
                layer(BLINK,1200,1550,"hold",0,6),
                layer(BLACKOUT,0,1650,"intensity",0,100,800,100,1650,0));
            case "warp" -> List.of(
                layer(PORTAL,0,3200,"twist",0,0,1600,10,3200,0),
                layer(RADIAL_BLUR,0,3200,"zoom",0,0,1570,65,3200,0),
                layer(SHOCKWAVE,1400,1700,"amplitude",0,8,1700,1),
                layer(FLASH,1480,750,"intensity",0,100,750,0));
            case "end" -> List.of(
                layer(GRADE,0,9000,"temperature",0,0,4500,95,9000,60),
                layer(ASHES,0,9000,"density",0,14,4300,92),
                layer(SHAKE,1400,6800,"amplitude",0,0,4700,3,6800,0),
                layer(BURNING,2200,6800,"height",0,10,5600,160),
                layer(DAZZLE,6650,2350,"gain",0,5,2350,0));
            default -> throw new IllegalArgumentException("Unknown preset");
        };
    }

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
