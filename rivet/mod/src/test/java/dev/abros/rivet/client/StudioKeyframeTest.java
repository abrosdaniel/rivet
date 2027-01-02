package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import dev.abros.rivet.core.StudioProject.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioKeyframeTest {
    private static final StudioMotion.Curve STEP=StudioMotion.Curve.of(StudioMotion.Ease.STEP);
    @Test void moveAndCopyColorAndDensityTogether(){
        var type=StudioEffect.Type.FOG;
        var q=StudioStarters.cinema(type);
        var b=new StudioBinding(null,Map.of(),List.of(
            new StudioBinding.Key("color",200,0x184062,STEP),
            new StudioBinding.Key("density",200,57,STEP)));
        var keyed=new Cue(q.id(),q.kind(),q.start(),q.duration(),"",null,null,null,null,null,null,null,null,q.effect().bind(b));
        var both=StudioKeyframe.at(keyed,200);
        assertEquals(2,both.parameters().size());
        var moved=both.move(keyed,600);
        assertEquals(Set.of(600),StudioKeyframe.times(moved));
        var copied=both.paste(q,900);
        assertEquals(2,StudioKeyframe.at(copied,900).parameters().size());
        assertTrue(StudioKeyframe.times(StudioKeyframe.at(moved,600).remove(moved)).isEmpty());
    }
    private Cue effect(){
        var binding=new StudioBinding(null,Map.of("gain",2d),List.of(
            new StudioBinding.Key("speed",230,1,STEP),new StudioBinding.Key("density",230,3,STEP),
            new StudioBinding.Key("speed",510,5,STEP)));
        var motion=StudioMotion.initial(900,true).position(230,33,-7)
            .key(null,new StudioMotion.Key(StudioMotion.Channel.ANGLE,230,90,STEP))
            .key(null,new StudioMotion.Key(StudioMotion.Channel.OPACITY,40,85,STEP));
        return new Cue(UUID.randomUUID(),Kind.EFFECT,700,600,"",null,null,null,null,null,null,null,null,
            StudioEffect.DEFAULT.bind(binding),null,new Source(100,900),motion);
    }
    @Test void moveAndRemoveOneMarkerAcrossMotionAndEffectProperties(){
        var q=effect();
        assertEquals(Set.of(230,510),StudioKeyframe.times(q));
        var key=StudioKeyframe.at(q,230);
        var moved=key.move(q,300);
        assertEquals(Set.of(300,510),StudioKeyframe.times(moved));
        assertEquals(90,moved.motion().value(StudioMotion.Channel.ANGLE,300));
        assertEquals(3,StudioKeyframe.at(moved,300).motion().size());
        assertEquals(2,StudioKeyframe.at(moved,300).parameters().size());
        assertTrue(StudioKeyframe.at(moved,300).parameters().stream().allMatch(k->k.curve().equals(STEP)));
        var removed=StudioKeyframe.at(moved,300).remove(moved);
        assertEquals(Set.of(510),StudioKeyframe.times(removed));
        assertEquals(40,removed.motion().keys().getFirst().ms());
        assertEquals(q.effect().binding().values(),removed.effect().binding().values());
        assertEquals(q,key.paste(removed,230));
    }
    @Test void occupiedAndTrimmedTimesStayIntact(){
        var q=effect();var frame=StudioKeyframe.at(q,230);
        assertThrows(IllegalArgumentException.class,()->frame.move(q,510));
        assertThrows(IllegalArgumentException.class,()->frame.paste(q,230));
        assertThrows(IllegalArgumentException.class,()->frame.move(q,99));
        assertThrows(IllegalArgumentException.class,()->frame.move(q,701));
        assertEquals(Set.of(100,230,510),StudioKeyframe.times(frame.paste(q,100)));
        assertEquals(Set.of(230,510),StudioKeyframe.times(q));
    }

    @Test void independentPropertyMayShareATimeWithAnotherChannel(){
        var q=effect();
        var selected=StudioKeyframe.at(q,230).only(":X");
        var moved=selected.move(q,510);
        assertEquals(2,StudioKeyframe.at(moved,230).motion().size());
        assertEquals(2,StudioKeyframe.at(moved,230).parameters().size());
        assertEquals(33,StudioKeyframe.at(moved,510).motion().getFirst().value());
        var density=StudioKeyframe.at(moved,230).only("density");
        assertEquals(2,StudioKeyframe.at(density.move(moved,510),510).parameters().size());
        assertThrows(IllegalArgumentException.class,()->StudioKeyframe.at(q,230).only("speed").move(q,510));
    }

    @Test void moveSeveralTimesAsOneTransaction(){
        var q=effect();
        var keys=List.of(StudioKeyframe.at(q,230).only("speed"),StudioKeyframe.at(q,510).only("speed"));
        var moved=StudioKeyframe.transfer(q,keys,100,false);
        assertEquals(Set.of(230,330,610),StudioKeyframe.times(moved));
        assertEquals(Set.of(230,330,510,610),StudioKeyframe.times(StudioKeyframe.transfer(q,keys,100,true)));
        assertThrows(IllegalArgumentException.class,()->StudioKeyframe.transfer(q,keys,200,false));
        assertEquals(Set.of(230,510),StudioKeyframe.times(q));
    }
    @Test void newAxisKeepsPreviousPoseAndUsesTrimmedTime(){
        var q=effect();
        assertFalse(StudioKeyframe.recording(q,699,true));
        assertTrue(StudioKeyframe.recording(q,830,false));
        assertTrue(StudioKeyframe.recording(q,900,false));
        int ms=(int)q.sourceTime(900);
        var motion=StudioKeyframe.preserve(q,ms,StudioPlacement.adjustKey(q.animation(),StudioMotion.Channel.Z,ms,14),false);
        assertEquals(0,motion.value(StudioMotion.Channel.Z,230));
        assertEquals(14,motion.value(StudioMotion.Channel.Z,300));
        assertEquals(q.animation().value(StudioMotion.Channel.X,300),motion.value(StudioMotion.Channel.X,300));
        assertEquals(2,motion.keys().stream().filter(k->k.channel()==StudioMotion.Channel.Z).count());
    }
    @Test void addingMaterialAtMotionKeyKeepsEarlierValue(){
        var q=effect();
        var gain=new StudioPackage.Parameter("gain","Gain","number",0,10,1);
        var binding=StudioKeyframe.write(q,gain,510,8,STEP,false,false);
        assertEquals(2,binding.value(gain,230));
        assertEquals(8,binding.value(gain,510));
        assertEquals(5,binding.keys().size());
        var plain=StudioStarters.cinema(StudioEffect.Type.FOG);
        assertFalse(StudioKeyframe.recording(plain,plain.start(),false));
        var still=StudioKeyframe.write(plain,gain,500,4,STEP,false,false);
        assertEquals(4,still.value(gain,0));
        assertTrue(still.keys().isEmpty());
        var auto=StudioKeyframe.write(plain,gain,500,4,STEP,false,true);
        assertEquals(1,auto.value(gain,0));
        assertEquals(4,auto.value(gain,500));
    }
    @Test void absoluteWorldEditKeepsAnchorAndEarlierPose(){
        var q=effect();
        var origin=new StudioPoint("minecraft:overworld",100,80,40);
        var world=StudioSpatial.place(q,origin);
        var before=StudioSpatial.values(world,830);
        var target=StudioSpatial.values(world,1110);
        target[0]=142;target[1]=81;target[2]=55;target[4]=20;target[6]=11;
        var edited=StudioSpatial.set(world,1110,target,true);
        edited=edited.animate(StudioKeyframe.preserve(world,510,edited.animation(),false));
        assertEquals(origin,edited.effect().anchor());
        assertArrayEquals(before,StudioSpatial.values(edited,830),.0001);
        assertArrayEquals(target,StudioSpatial.values(edited,1110),.0001);
    }
}
