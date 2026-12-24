package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioMotion;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioOverlayBoxTest {
    @Test void allHandlesFollowRotatedTextAndMonitor(){
        for(double angle:new double[]{0,45,90,170,-60}){
            var box=StudioOverlayBox.fit(new StudioMonitor.Area(10,20,400,200),800,400,100,60,
                new StudioMotion.Pose(1,angle,10,20,0,2,1,0,0));
            assertEquals(250,box.cx());
            assertEquals(80,box.cy());
            assertNull(box.hit(11,21));
            for(var g:StudioOverlayBox.Grip.values()){
                assertEquals(g,box.hit(box.x(g),box.y(g)));
                if(g==StudioOverlayBox.Grip.MOVE || g==StudioOverlayBox.Grip.ROTATE)continue;
                double x=g.x*50,y=g.y*15;
                assertEquals(200,box.resize(g,x*box.cos()-y*box.sin(),x*box.sin()+y*box.cos(),100));
            }
        }
    }
    @Test void fullFrameImageHandlesStayInsideAndSnapIsOptional(){
        var box=StudioOverlayBox.fit(new StudioMonitor.Area(40,20,400,200),800,400,800,400,StudioMotion.Pose.STILL);
        for(var g:StudioOverlayBox.Grip.values()){
            assertTrue(box.x(g)>40 && box.x(g)<440 && box.y(g)>20 && box.y(g)<220);
            assertEquals(g,box.hit(box.x(g),box.y(g)));
        }
        assertEquals(0,StudioOverlayBox.snap(4,true));
        assertEquals(-3,StudioOverlayBox.snap(-3,false));
        assertEquals(5,StudioOverlayBox.snap(5,true));
        assertEquals(90,box.direction(240,150)-box.direction(250,120));
    }
    @Test void rotationClearsTallCredits(){
        var box=StudioOverlayBox.fit(new StudioMonitor.Area(0,0,320,250),640,500,240,450,StudioMotion.Pose.STILL);
        var grip=StudioOverlayBox.Grip.ROTATE;
        assertTrue(box.x(grip)>box.x(StudioOverlayBox.Grip.RIGHT));
        assertEquals(grip,box.hit(box.x(grip),box.y(grip)));
    }
    @Test void draggingPastCentreOrFarAwayStaysEditable(){
        var box=new StudioOverlayBox(10,20,10,10,1,0,new StudioMonitor.Area(0,0,60,60));
        assertEquals(1,box.resize(StudioOverlayBox.Grip.LEFT,100,0,100));
        assertEquals(1000,box.resize(StudioOverlayBox.Grip.LEFT,-100,0,100));
        assertEquals(100,box.resize(StudioOverlayBox.Grip.TOP,40,0,100));
    }
}
