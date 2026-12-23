package dev.abros.rivet.core;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.abros.rivet.core.StudioProject.*;

class StudioEffectTest {
    @Test void effectOrbitsCloseAtTheCutWithoutRetimingKeys(){
        var edge=StudioMotion.initial(9000,true).in();
        var motion=new StudioMotion(edge,edge,StudioMotion.Pause.LOOP,List.of());
        for(var type:List.of(StudioEffect.Type.RIFT,StudioEffect.Type.AURORA,StudioEffect.Type.PULSE)){
            var cue=new Cue(UUID.randomUUID(),Kind.EFFECT,100,3377,"",null,null,null,null,null,null,null,null,
                new StudioEffect(type,70,null),null,new Source(675,9000),motion);
            var scene=new Scene(UUID.randomUUID(),"Loop",5000,false,List.of(cue));
            var first=scene.frame(100).effect();
            assertEquals(675,first.elapsed());
            assertEquals(3377,first.period());
            var last=scene.frame(500,0,0,2976).effect();
            assertEquals(4051,last.elapsed());
            assertEquals(first,scene.layers(500,0,0,2977).getFirst().effect());
            var end=new StudioEffect.Sample(first.effect(),4052,1,first.color(),first.pose(),3377);
            for(double speed:new double[]{0,.35,1,1.7,4}){
                assertEquals(first.shaderSeconds(speed),end.shaderSeconds(speed));
                assertEquals(first.radians(speed),end.radians(speed));
                assertEquals(first.cycles(-speed),end.cycles(-speed));
            }
            assertNotEquals(first.shaderSeconds(1),scene.frame(600).effect().shaderSeconds(1));
            assertEquals(first.shaderSeconds(1)-scene.frame(3476).effect().shaderSeconds(1),
                scene.frame(101).effect().shaderSeconds(1)-first.shaderSeconds(1),1e-10);
            assertNull(scene.frame(3477,0,0,100).effect());
        }
    }

    static StudioProject project(){
        var anchor=new StudioPoint("minecraft:overworld",2.5,64,5);
        var fx=new StudioEffect(StudioEffect.Type.STREAMS,80,anchor);
        var layer=new Cue(UUID.randomUUID(),Kind.EFFECT,100,1000,"",null,null,null,null,null,null,null,null,fx);
        var voice=new StudioMix(75,false,true,"Привет",anchor);
        var wav=new StudioAsset("voice.wav","1".repeat(64),16044,0,0,16000);
        var sound=new Cue(UUID.randomUUID(),Kind.SOUND,0,1500,"",null,null,null,null,null,null,wav,voice,null);
        var scene=new Scene(UUID.randomUUID(),"A",2000,false,List.of(layer,sound));
        return new StudioProject(UUID.randomUUID(),1,0,UUID.randomUUID(),"FX",List.of(scene));
    }

    @Test void anEffectStaysVisibleUntilItsEndUnlessTheAuthorAddsATransition(){
        var original=project().scenes().getFirst().cues().getFirst();
        assertEquals(StudioMotion.Style.NONE,original.animation().in().style());
        assertEquals(StudioMotion.Style.NONE,original.animation().out().style());
        assertEquals(1f,original.opacity(100));
        assertEquals(1f,original.opacity(1099));
        assertEquals(0f,original.opacity(1100));
        var edge=new StudioMotion.Edge(StudioMotion.Style.FADE,200,StudioMotion.Curve.of(StudioMotion.Ease.LINEAR));
        var edited=original.animate(original.animation().edge(true,edge));
        assertEquals(1f,edited.opacity(100));
        assertEquals(1f,edited.opacity(900));
        assertEquals(.5f,edited.opacity(1000));
        assertEquals(.005f,edited.opacity(1099),.0001f);
        assertEquals(1f,edited.animate(original.animation()).opacity(1099));
    }

    @Test void mixerUsesScaledSampleTime(){
        var audio=project().scenes().getFirst().cues().getLast().sound();
        var mix=new StudioMix(90,false,true,"",null,new StudioMix.Playback(200,24,80));
        assertEquals(498,mix.sampleTime(249));
        assertTrue(mix.audible(audio,249));
        assertFalse(mix.audible(audio,250));
        assertThrows(IllegalArgumentException.class,()->new StudioMix.Playback(201,16,0));
        assertThrows(IllegalArgumentException.class,()->new StudioMix.Playback(100,0,0));
        assertThrows(IllegalArgumentException.class,()->new StudioMix.Playback(100,16,101));
    }

    @Test void seekAndTrim(){
        var p=project();
        var scene=StudioProject.decode(p.json()).scenes().getFirst();
        assertEquals(p.scenes().getFirst(),scene);
        assertNull(scene.frame(99).effect());
        var frame=scene.frame(499);
        assertEquals(399,frame.effect().elapsed());
        assertEquals(1f,frame.effect().strength());
        assertEquals("Привет",frame.caption());
        assertEquals("",scene.frame(500).caption());
        assertNull(scene.frame(1100).effect());
        assertEquals(frame,scene.frame(499));
        var moved=StudioTimeline.drag(scene,0,StudioTimeline.Grip.BODY,200,0);
        assertEquals(frame.effect(),moved.frame(699).effect());
        assertEquals(scene.cues().getLast().mix(),StudioTimeline.drag(scene,1,StudioTimeline.Grip.END,300,0).cues().getLast().mix());
    }

    @Test void audience(){
        var hostOnly=new StudioEffect(StudioEffect.Type.PULSE,60,null,StudioCast.Role.HOST);
        assertFalse(hostOnly.visibleTo(Set.of(StudioCast.Role.PARTICIPANT)));
        assertTrue(hostOnly.visibleTo(Set.of(StudioCast.Role.OPERATOR,StudioCast.Role.HOST)));
        assertTrue(StudioEffect.DEFAULT.visibleTo(Set.of(StudioCast.Role.MONSTER)));
    }

    @Test void simultaneousAnchorsAndAnglesSurviveSaveAndSeek(){
        var original=project();
        var scene=original.scenes().getFirst();
        var second=new StudioEffect(StudioEffect.Type.RIFT,70,new StudioPoint("minecraft:overworld",2.5,145,5),
            null,new StudioEffect.Transform(24.5,32,32,80,-25));
        var layer=new Cue(UUID.randomUUID(),Kind.EFFECT,200,1500,"",null,null,null,null,null,null,null,null,second);
        var composed=new Scene(scene.id(),scene.name(),2000,false,List.of(scene.cues().getFirst(),layer));
        var p=new StudioProject(original.id(),1,0,original.owner(),"Sky",List.of(composed));
        var restored=StudioProject.decode(p.json()).scenes().getFirst();
        var frame=restored.frame(700);
        assertEquals(2,frame.effects().size());
        assertEquals(600,frame.effects().getFirst().elapsed());
        assertEquals(500,frame.effects().getLast().elapsed());
        assertEquals(second,frame.effects().getLast().effect());
        assertEquals(1,restored.frame(1200).effects().size());
        assertTrue(restored.frame(1700).effects().isEmpty());
        assertEquals(frame,restored.frame(700));
        var shifted=StudioTimeline.drag(restored,1,StudioTimeline.Grip.BODY,300,0);
        assertEquals(second,shifted.frame(800).effects().getLast().effect());
        assertEquals(1,shifted.frame(400).effects().size());
    }

    @Test void bounds(){
        assertThrows(IllegalArgumentException.class,()->new StudioEffect.Transform(0,32,0,0,0));
        assertThrows(IllegalArgumentException.class,()->new StudioEffect.Transform(1,257,0,0,0));
        assertThrows(IllegalArgumentException.class,()->new StudioEffect.Transform(1,1,Double.NaN,0,0));
        assertThrows(IllegalArgumentException.class,()->new StudioEffect.Transform(1,1,0,181,0));
        assertThrows(IllegalArgumentException.class,()->new StudioPoint("minecraft:overworld",Double.NaN,0,0));
        assertThrows(IllegalArgumentException.class,()->new StudioMix(101,true,false,"",null));
        assertThrows(IllegalArgumentException.class,()->new StudioEffect(StudioEffect.Type.HAZE,151,null));
        assertThrows(IllegalArgumentException.class,()->new StudioEffect(StudioEffect.Type.HAZE,0,null));
    }
}
