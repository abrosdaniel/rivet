package dev.abros.rivet.core;

import java.util.*;
import static dev.abros.rivet.core.StudioEffect.Type.*;
import dev.abros.rivet.core.StudioEffect.Type;
import dev.abros.rivet.core.StudioPackage.Parameter;

/** Screen parameter contracts. The explicit codes and parameter order match studio_film.fsh. */
public final class StudioOptics {
    private StudioOptics(){}
    public record Spec(int code,String folder,StudioPackage.Definition definition){
        void validate(StudioBinding binding){
            binding.values().forEach(this::check);
            for(var k:binding.keys())check(k.id(),k.value());
        }
        private void check(String id,double value){
            for(var p:definition.parameters())if(p.id().equals(id) && p.clamp(value)==value)return;
            throw new IllegalArgumentException("Invalid screen parameter "+id);
        }
    }
    private static final Map<Type,Spec> TYPES=new EnumMap<>(Type.class);
    public static Spec spec(Type type){return Objects.requireNonNull(TYPES.get(type));}
    private static Parameter num(String id,double min,double max,double base){return new Parameter(id,id,"number",min,max,base);}
    private static Parameter color(int rgb){return new Parameter("color","color","color",0,0xffffff,rgb);}
    private static Parameter flag(String id){return new Parameter(id,id,"bool",0,1,0);}
    private static void add(Type type,int code,String folder,Parameter... extra){
        var parameters=new ArrayList<Parameter>();
        parameters.add(num("intensity",0,100,100));
        Collections.addAll(parameters,extra);
        var def=new StudioPackage.Definition(1,type.name().toLowerCase(Locale.ROOT),type.name(),"Rivet",
            type.duration,1,1,parameters,null);
        TYPES.put(type,new Spec(code,folder,def));
    }
    static {
        add(BURNING,1,"effects",num("height",10,180,100),num("sparks",0,100,70),num("speed",0,3,1),color(0xff730f));
        add(FILM_GRAIN,2,"effects",num("grain",1,5,1),num("rate",1,60,24));
        add(TECHNOLOGICAL_GLITCH,3,"effects",num("shift",0,3,1),num("split",0,3,1),num("rate",1,40,18));
        add(FLASH,4,"effects",color(0xfffcf4));
        add(VIGNETTE,5,"effects",num("radius",5,95,53),num("softness",1,100,65),color(0x07040b));
        add(ASHES,6,"effects",num("density",0,100,70),num("wind",-100,100,32),num("speed",0,3,1),color(0xe5dfd4));
        add(MEMORY,7,"effects",num("x",0,100,20),num("y",0,100,18),color(0xffcf80));
        add(BLINK,8,"effects",num("hold",0,85,12),color(0x000000));
        add(SPEED_LINES,9,"effects",num("density",10,200,100),num("speed",0,3,1),num("x",0,100,50),num("y",0,100,50),color(0xffffff));
        add(HEARTBEAT,10,"effects",num("bpm",30,180,72),color(0x34000a));
        add(LETTERBOX,11,"cinemaBin",num("height",0,45,14),num("ramp",1,50,12),color(0x000000));
        add(DEFOCUS,12,"cinemaBin",num("radius",0,36,12));
        add(LENS_FLARE,13,"cinemaBin",num("x",0,100,25),num("y",0,100,28),num("radius",5,100,46),color(0xffdf9a));
        add(GRADE,14,"cinemaBin",num("temperature",-100,100,20),num("saturation",0,200,112),num("contrast",0,200,110),num("brightness",-100,100,3));
        add(MONOCHROME,15,"cinemaBin",num("contrast",0,200,105));
        add(OLD_FILM,16,"cinemaBin",num("scratches",0,100,55),num("flicker",0,100,28),color(0xffe1a0));
        add(BLOOM,17,"cinemaBin",num("threshold",0,100,66),num("radius",1,48,16),num("gain",0,3,1.3));
        add(SHAKE,18,"motionBin",num("amplitude",0,10,2),num("frequency",1,30,9),num("direction",0,360,30));
        add(SHOCKWAVE,19,"motionBin",num("x",0,100,50),num("y",0,100,50),num("width",1,40,10),num("amplitude",0,10,4));
        add(RADIAL_BLUR,20,"motionBin",num("x",0,100,50),num("y",0,100,50),num("zoom",0,100,28));
        add(DISTORTION,21,"motionBin",num("amplitude",0,10,2),num("frequency",1,24,6),num("speed",0,3,1));
        add(CHROMATIC,22,"motionBin",num("split",0,40,9),num("direction",0,360,0));
        add(DAZZLE,23,"motionBin",num("gain",0,5,3),num("radius",0,32,18),color(0xfff9e0));
        add(FOG,24,"weatherBin",num("density",0,100,60),num("wind",-100,100,30),num("speed",0,3,1),color(0xdce4ed),num("horizon",0,100,0));
        add(MOTES,25,"weatherBin",num("density",0,100,54),num("wind",-100,100,18),num("speed",0,3,1),color(0xfff2bd));
        add(SNOW,26,"weatherBin",num("density",0,100,68),num("wind",-100,100,-20),num("speed",0,3,1),color(0xf3faff));
        add(RAINDROPS,27,"weatherBin",num("density",0,100,65),num("refraction",0,5,1),num("speed",0,3,1));
        add(FROST,28,"weatherBin",num("coverage",0,100,62),color(0xb2eaff));
        add(SPARKS,29,"weatherBin",num("density",0,100,65),num("wind",-100,100,25),num("speed",0,3,1),color(0xffac44));
        add(UNDERWATER,30,"weatherBin",num("refraction",0,5,1),num("density",0,100,38),num("speed",0,3,1),color(0x148ca9));
        add(BLACKOUT,31,"storyBin",num("radius",0,35,15),num("hold",0,80,15));
        add(DIZZY,32,"storyBin",num("amplitude",0,20,6),num("speed",0,3,1));
        add(NOSTALGIA,33,"storyBin",num("radius",0,28,8),num("saturation",0,200,54),color(0xffe1b2));
        add(VHS,34,"storyBin",num("shift",0,3,1),num("split",0,10,3),num("grain",0,3,1));
        add(HALLUCINATION,35,"storyBin",num("shift",0,4,1),num("speed",0,3,1));
        add(PORTAL,36,"storyBin",num("x",0,100,50),num("y",0,100,50),num("twist",-12,12,6),num("radius",5,150,85),color(0x9855ff));
        add(DISSOLVE,37,"transitions",num("softness",1,100,82),color(0x101322));
        add(BLUR_CUT,38,"transitions",num("radius",1,60,38),color(0xefeeea));
        add(IRIS,39,"transitions",num("x",0,100,50),num("y",0,100,50),num("softness",0,50,3),color(0x000000));
        add(PARTICLE_CUT,40,"transitions",num("grain",2,60,18),color(0x0b1021));
        add(BURN_CUT,41,"transitions",num("direction",0,360,40),color(0xff8a24));
        add(INK,42,"transitions",num("x",0,100,42),num("y",0,100,45),color(0x131125));
        add(WIPE_X,43,"transitions",num("softness",0,40,4),flag("reverse"),color(0x0c101c));
        add(WIPE_Y,44,"transitions",num("softness",0,40,4),flag("reverse"),color(0x0c101c));
        add(PIXELATE,45,"transitions",num("grain",2,120,52),color(0x101222));
    }
}
