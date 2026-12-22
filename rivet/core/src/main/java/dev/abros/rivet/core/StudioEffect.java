package dev.abros.rivet.core;

import java.util.Objects;

/** A decorative layer. An absent anchor places it at the centre of the frame. */
public record StudioEffect(Type type,int size,StudioPoint anchor,StudioCast.Role audience,Transform transform,Shape shape,StudioBinding binding) {
    public StudioEffect(Type type,int size,StudioPoint anchor,StudioCast.Role audience,Transform transform,Shape shape){
        this(type,size,anchor,audience,transform,shape,null);
    }
    public StudioEffect bind(StudioBinding value){return new StudioEffect(type,size,anchor,audience,transform,shape,value);}
    public StudioEffect(Type type,int size,StudioPoint anchor,StudioCast.Role audience,Transform transform){
        this(type,size,anchor,audience,transform,null);
    }
    public record Point(double x,double y){
        public Point{if(!(Math.abs(x)<=1 && Math.abs(y)<=1))throw new IllegalArgumentException();}
    }
    public record Shape(java.util.List<Point> points,int copies,double speed,double width){
        public Shape{
            points=java.util.List.copyOf(points);
            if(points.size()<2 || points.size()>32 || copies<1 || copies>12 ||
                !(Math.abs(speed)<=360 && width>=.001 && width<=.2))throw new IllegalArgumentException();
        }
    }
    public record Transform(double width,double height,double yaw,double pitch,double roll){
        public Transform{
            if(!(width>=.1 && width<=256 && height>=.1 && height<=256 && Math.abs(yaw)<=360
                && Math.abs(pitch)<=180 && Math.abs(roll)<=360))throw new IllegalArgumentException("Invalid placement");
        }
    }
    public Transform placement(){
        return transform==null?new Transform(size/10d,size/10d,0,0,0):transform;
    }
    public StudioEffect(Type type,int size,StudioPoint anchor,StudioCast.Role audience){this(type,size,anchor,audience,null);}
    public StudioEffect(Type type,int size,StudioPoint anchor){this(type,size,anchor,null);}

    public boolean visibleTo(java.util.Set<StudioCast.Role> roles){
        return audience==null || roles.contains(audience);
    }

    public enum Type { RIFT, HAZE, PULSE, LIGHTNING, CRACKS, DUST, DEBRIS, STREAMS, VORTEX, AURORA, PACKAGE }
    public static final StudioEffect DEFAULT=new StudioEffect(Type.RIFT,70,null);

    public StudioEffect {
        Objects.requireNonNull(type);
        if((type==Type.PACKAGE)!=(binding!=null && binding.file()!=null) || binding!=null && (shape!=null ||
            type!=Type.PACKAGE && type!=Type.AURORA && type!=Type.RIFT && type!=Type.PULSE))throw new IllegalArgumentException();
        if(anchor==null && transform!=null)throw new IllegalArgumentException("Missing world anchor");
        if(size<5 || size>150)throw new IllegalArgumentException("Invalid effect size");
    }

    public record Sample(StudioEffect effect,int elapsed,float strength,int color,StudioMotion.Pose pose) {
        public Sample(StudioEffect effect,int elapsed,float strength,int color){
            this(effect,elapsed,strength,color,StudioMotion.Pose.STILL);
        }
    }
}
