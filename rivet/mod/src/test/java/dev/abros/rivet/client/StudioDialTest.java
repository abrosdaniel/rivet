package dev.abros.rivet.client;
import dev.abros.rivet.core.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioDialTest{
    @Test void fineStepsAndBounds(){
        var x=StudioDial.motion(StudioMotion.Channel.X,true);
        assertEquals(12001,x.shift(12000,10,false));
        assertEquals(11999.9,x.shift(12000,-10,true),.0001);
        assertEquals(140,StudioDial.camera(StudioPath.Axis.FOV).shift(139,100,false));
        assertEquals(50,StudioDial.motion(StudioMotion.Channel.SPEED,false).shift(100,-300,false));
        assertEquals(0,StudioDial.material(0,4).shift(.2,-200,false));
        assertEquals(1.02,StudioDial.material(0,4).shift(1,10,true),.00001);
    }
}
