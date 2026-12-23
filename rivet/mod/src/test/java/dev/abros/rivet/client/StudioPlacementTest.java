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

    @Test void worldDragEditsTheSelectedTimeOnly(){
        var anchor=new StudioPoint("minecraft:overworld",10,72,-8);
        var fx=new StudioEffect(StudioEffect.Type.RIFT,80,anchor);
        var drag=new StudioPlacement(300,150,anchor,new StudioPlacement.Axis(1,0,0),new StudioPlacement.Axis(0,1,0),.125);
        var moved=drag.drag(fx,316,142,StudioPlacement.Tool.MOVE,StudioPlacement.Constraint.FREE);
        var m=dev.abros.rivet.core.StudioMotion.initial(1000,true).position(0,0,0).position(500,3,7);
        var next=StudioPlacement.animate(m,500,fx,moved);
        assertEquals(4,next.keys().size());
        assertEquals(0,next.pose(0,1000).x());
        assertEquals(5,next.pose(500,1000).x());
        assertEquals(8,next.pose(500,1000).y());
        assertEquals(anchor,fx.anchor());
        assertEquals(m,StudioPlacement.animate(m,500,fx,fx));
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
