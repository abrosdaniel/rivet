package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioEffect;
import dev.abros.rivet.core.StudioPoint;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioPlacementTest {
    @Test void moveRelativeToGestureStart(){
        var origin=new StudioPoint("minecraft:overworld",10,72,-8);
        var drag=new StudioPlacement(300,150,origin,new StudioPlacement.Axis(1,0,0),new StudioPlacement.Axis(0,1,0),.125);
        assertEquals(new StudioPoint(origin.dimension(),12,73,-8),drag.move(316,142));
        assertEquals(origin,drag.move(300,150));
    }

    @Test void constrainedGestures(){
        var origin=new StudioPoint("minecraft:overworld",10,72,-8);
        var drag=new StudioPlacement(300,150,origin,new StudioPlacement.Axis(1,0,0),new StudioPlacement.Axis(0,1,0),.125);
        assertEquals(new StudioPoint(origin.dimension(),12,72,-8),drag.move(316,142,StudioPlacement.Constraint.X));
        assertEquals(new StudioPoint(origin.dimension(),10,72,-7),drag.move(316,142,StudioPlacement.Constraint.Z));
        var fx=new StudioEffect(StudioEffect.Type.RIFT,80,origin);
        var rotated=drag.drag(fx,320,145,StudioPlacement.Tool.ROTATE,StudioPlacement.Constraint.Z);
        assertEquals(new StudioEffect.Transform(8,8,0,0,20),rotated.placement());
        var scaled=drag.drag(rotated,320,145,StudioPlacement.Tool.SCALE,StudioPlacement.Constraint.X);
        assertTrue(scaled.placement().width()>8);
        assertEquals(8,scaled.placement().height());
        assertEquals(20,scaled.placement().roll());
        assertEquals(origin,scaled.anchor());
    }

    @Test void scaleBothAxesAndKeepAngles(){
        var base=new StudioEffect.Transform(12,6,40,15,175);
        var max=StudioPlacement.adjust(base,1000,false);
        var min=StudioPlacement.adjust(base,-1000,false);
        assertEquals(256,max.width());
        assertEquals(128,max.height());
        assertEquals(.2,min.width());
        assertEquals(.1,min.height());
        assertEquals(new StudioEffect.Transform(12,6,40,15,-175),StudioPlacement.adjust(base,2,true));
    }
}
