package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioMotion;
import dev.abros.rivet.core.StudioPath;

/** Horizontal movement in GUI pixels. Keep fractional movement between events. */
record StudioDial(double min,double max,double step){
    static StudioDial camera(StudioPath.Axis a){
        return switch(a){
            case X,Z -> new StudioDial(-30000000,30000000,.1);
            case Y -> new StudioDial(-32768,32768,.1);
            case PITCH -> new StudioDial(-90,90,.5);
            case ROLL -> new StudioDial(-180,180,.5);
            case FOV -> new StudioDial(10,140,.5);
            case YAW -> new StudioDial(-Float.MAX_VALUE,Float.MAX_VALUE,.5);
        };
    }
    static StudioDial motion(StudioMotion.Channel a,boolean world){
        return switch(a){
            case X,Y,Z -> world?camera(StudioPath.Axis.valueOf(a.name())):new StudioDial(-1024,1024,.25);
            case WIDTH,HEIGHT -> world?new StudioDial(.1,256,.1):new StudioDial(0,1000,1);
            case SCALE -> new StudioDial(0,1000,1);
            case SPEED -> new StudioDial(50,200,1);
            case RADIUS -> new StudioDial(1,256,1);
            case OPACITY,GAIN,DUCK -> new StudioDial(0,100,.5);
            case PITCH,ANGLE,YAW -> new StudioDial(-3600,3600,.5);
            case COLOR -> throw new IllegalArgumentException("RGB");
        };
    }
    static StudioDial material(double min,double max){
        return new StudioDial(min,max,Math.max(.001,(max-min)/200));
    }
    double shift(double value,double pixels,boolean fine){
        return Math.clamp(value+pixels*step*(fine?.1:1),min,max);
    }
}
