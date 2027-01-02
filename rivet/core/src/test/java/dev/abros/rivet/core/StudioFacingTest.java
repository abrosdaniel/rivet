package dev.abros.rivet.core;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioFacingTest {
    private static final StudioPackage.Parameter FACE=new StudioPackage.Parameter("faceViewer","К зрителю","bool",0,1,0);
    @Test void firstSwitchDoesNotRewritePastFrames(){
        var track=new StudioBinding(null,Map.of(),List.of(
            new StudioBinding.Key("faceViewer",500,1,StudioMotion.Curve.of(StudioMotion.Ease.LINEAR)),
            new StudioBinding.Key("faceViewer",900,0,StudioMotion.Curve.of(StudioMotion.Ease.LINEAR))));
        assertEquals(0,track.value(FACE,499));
        assertEquals(1,track.value(FACE,500));
        assertEquals(1,track.value(FACE,899));
        assertEquals(0,track.value(FACE,900));
    }
    @Test void preserveAuthorControlsAndCatchDeadData(){
        var x=new StudioPackage.Parameter("amount","Amount","number",0,10,1);
        var params=List.of(FACE,x);
        var legacy=StudioPackage.controls(params,StudioRfx.analyze("// faceViewer\nfloat a=amount;a=1;return vec4(a);",params,false));
        assertEquals(FACE,legacy.facing());
        assertEquals(List.of("amount"),legacy.unused());
        var custom=StudioPackage.controls(params,StudioRfx.analyze("return vec4(faceViewer*amount);",params,false));
        assertNull(custom.facing());
        assertTrue(custom.unused().isEmpty());
        var loop=StudioRfx.analyze("float a=0;float b=0;repeat 2 {a=b;b=amount;}return vec4(a);",params,false);
        assertEquals(Set.of("amount"),loop.used());
    }
    @Test void worldNormalsFollowIndependentCameras(){
        for(double[] v:List.of(new double[]{3,4,12},new double[]{-3,-4,-12},new double[]{0,6,0},new double[]{0,-6,0})){
            var a=StudioFacing.resolve(v[0],v[1],v[2],30,10,true);
            double y=Math.toRadians(-a.yaw()),p=Math.toRadians(a.pitch()),d=Math.hypot(Math.hypot(v[0],v[2]),v[1]);
            assertArrayEquals(new double[]{v[0]/d,v[1]/d,v[2]/d},
                new double[]{Math.sin(y)*Math.cos(p),-Math.sin(p),Math.cos(y)*Math.cos(p)},1e-8);
        }
        assertEquals(new StudioFacing.Angles(12,9),StudioFacing.resolve(0,0,0,12,9,true));
        assertEquals(new StudioFacing.Angles(12,9),StudioFacing.resolve(10,-1,1,12,9,false));
    }
    @Test void defaultControlsDoNotModifyBundledPrograms()throws Exception{
        for(String id:List.of("rift","aurora","pulse")){
            var pack=StudioPackage.bundled(id);
            assertFalse(pack.faces(null,0));
            assertTrue(pack.faces(new StudioBinding(null,Map.of("faceViewer",1d),List.of()),0));
            assertFalse(pack.inspector(false).parameters().contains(pack.facing()));
            assertTrue(pack.inspector(true).parameters().contains(pack.facing()));
        }
    }
}
