package dev.abros.rivet.core;

/** Orientation of a planar material. The camera looks along +Z at zero yaw. */
public final class StudioFacing {
    private StudioFacing(){}
    public static final String ID="faceViewer";
    public static final StudioPackage.Parameter SWITCH=new StudioPackage.Parameter(ID,"Face viewer","bool",0,1,0);
    public record Angles(double yaw,double pitch){}

    /** Camera-to-centre vector after motion. Keep the saved azimuth at a pole. */
    public static Angles resolve(double x,double y,double z,double yaw,double pitch,boolean follow){
        if(!follow)return new Angles(yaw,pitch);
        double horizontal=Math.hypot(x,z);
        if(horizontal<1e-7 && Math.abs(y)<1e-7)return new Angles(yaw,pitch);
        return new Angles(horizontal<1e-7?yaw:-Math.toDegrees(Math.atan2(x,z)),
            -Math.toDegrees(Math.atan2(y,horizontal)));
    }
}
