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
}
