package dev.abros.rivet.core;

import java.util.*;

/** All keys use source time. Cutting a clip must never restart an envelope. */
public record StudioMotion(Edge in,Edge out,Pause pause,List<Key> keys,Blend blend){
    public enum Blend { NORMAL, ADD, SCREEN, MULTIPLY, OVERLAY }
    public StudioMotion(Edge in,Edge out,Pause pause,List<Key> keys){this(in,out,pause,keys,null);}
    public Blend mode(){return blend==null?Blend.NORMAL:blend;}
    public StudioMotion blend(Blend value){return new StudioMotion(in,out,pause,keys,value==Blend.NORMAL?null:value);}
    public enum Style { NONE, FADE, GROW, SPIN, LEFT, RIGHT, ABOVE, BELOW }
    public enum Pause { FREEZE, CONTINUE, LOOP }
    public enum Channel { SCALE, OPACITY, ANGLE, X, Y, Z, WIDTH, HEIGHT, YAW, PITCH, COLOR, GAIN, SPEED, RADIUS, DUCK;
        public boolean audio(){return this==GAIN || this==SPEED || this==RADIUS || this==DUCK;}
    }
    public enum Ease { LINEAR, OUT, IN, BOTH, STEP, SPRING, BOUNCE, CUSTOM }
    public record Curve(Ease ease,double x1,double y1,double x2,double y2){
        public Curve{
            if(ease==null || !(x1>=0 && x1<=1 && x2>=0 && x2<=1 && y1>=-1 && y1<=2 && y2>=-1 && y2<=2))
                throw new IllegalArgumentException("Invalid control point");
        }
        public static Curve of(Ease ease){
            return switch(ease){
                case IN -> new Curve(ease,.42,0,1,1);
                case OUT -> new Curve(ease,0,0,.58,1);
                case BOTH,CUSTOM -> new Curve(ease,.42,0,.58,1);
                default -> new Curve(ease,.33,.33,.67,.67);
            };
        }
        private static double cubic(double t,double a,double b){
            double s=1-t;
            return 3*s*t*(s*a+t*b)+t*t*t;
        }
        public double at(double t){
            if(t<=0)return 0;
            if(t>=1)return 1;
            return switch(ease){
                case LINEAR -> t;
                case STEP -> 0;
                case SPRING -> 1-Math.cos(4*Math.PI*t)*Math.pow(1-t,4);
                case BOUNCE -> 1-Math.abs(Math.cos(3.5*Math.PI*t))*Math.pow(1-t,2);
                default -> {
                    double low=0,high=1;
                    for(int i=0;i<18;i++){
                        double m=(low+high)/2;
                        if(cubic(m,x1,x2)<t)low=m;else high=m;
                    }
                    yield cubic((low+high)/2,y1,y2);
                }
            };
        }
    }
    public record Edge(Style style,int ms,Curve curve){
        public Edge{
            if(style==null || curve==null || ms<0 || ms>StudioSequence.MAX_TIME)throw new IllegalArgumentException("Invalid transition");
        }
        public double sample(long elapsed){
            return sample(elapsed,ms);
        }
        private double sample(long elapsed,int length){
            return style==Style.NONE || length==0?1:curve.at((double)elapsed/length);
        }
    }
    public record Key(Channel channel,int ms,double value,Curve curve){
        public Key{
            if(channel==null || curve==null || ms<0 || ms>StudioSequence.MAX_TIME || !Double.isFinite(value)
                || !switch(channel){
                    case SCALE,WIDTH,HEIGHT -> value>=0 && value<=1000;
                    case COLOR -> value>=0 && value<=0xffffff && value==Math.rint(value);
                    case SPEED -> value>=50 && value<=200;
                    case RADIUS -> value>=1 && value<=256;
                    case OPACITY,GAIN,DUCK -> value>=0 && value<=100;
                    case X,Y,Z -> Math.abs(value)<=1024;
                    default -> Math.abs(value)<=3600;
                })throw new IllegalArgumentException("Invalid motion key");
        }
    }
    public StudioMotion{
        Objects.requireNonNull(in);Objects.requireNonNull(out);Objects.requireNonNull(pause);
        keys=keys.size()<2?List.copyOf(keys):keys.stream().sorted(Comparator.comparingInt(Key::ms)).toList();

        var seen=new HashSet<String>();
        for(var k:keys)if(!seen.add(k.channel+":"+k.ms))throw new IllegalArgumentException("Duplicate key");
    }
    public void validate(int length){
        if(in.ms+out.ms>length || keys.stream().anyMatch(k->k.ms>length))throw new IllegalArgumentException("Motion exceeds source");
    }
    public static StudioMotion initial(int length,boolean noTransition){
        var edge=new Edge(noTransition?Style.NONE:Style.FADE,noTransition?0:length/4,Curve.of(Ease.BOTH));
        return new StudioMotion(edge,edge,Pause.FREEZE,List.of());
    }
    /** Display the requested edge lengths, shrinking both only while they overlap. */
    private StudioFade times(int length){
        return new StudioFade(0,100,in.ms,out.ms).fit(length);
    }
    public StudioMotion fit(int duration){
        if(duration<1)throw new IllegalArgumentException("Invalid visible duration");
        if((long)in.ms+out.ms<=duration)return this;
        var fit=times(duration);
        return new StudioMotion(new Edge(in.style,fit.inMs(),in.curve),new Edge(out.style,fit.outMs(),out.curve),pause,keys,blend);
    }
    public StudioMotion edge(boolean exit,Edge value){
        return new StudioMotion(exit?in:value,exit?value:out,pause,keys,blend);
    }
    /** A title position created in the monitor is one timeline handle, with two independent curves. */
    public boolean movesWith(Key selected,Key candidate,boolean pairPosition){
        return selected.equals(candidate) || pairPosition && candidate.ms==selected.ms
            && (selected.channel==Channel.X || selected.channel==Channel.Y)
            && (candidate.channel==Channel.X || candidate.channel==Channel.Y);
    }
    public StudioMotion move(Key selected,int destination,boolean pairPosition){
        if(!keys.contains(selected))throw new IllegalArgumentException("Unknown key");
        if(destination==selected.ms)return this;
        var changed=new ArrayList<Key>();
        for(var k:keys)changed.add(movesWith(selected,k,pairPosition)?new Key(k.channel,destination,k.value,k.curve):k);
        changed.sort(Comparator.comparingInt(Key::ms));
        return new StudioMotion(in,out,pause,changed,blend);
    }
    public StudioMotion key(Key prior,Key next){
        var changed=new ArrayList<>(keys);
        if(prior!=null)changed.remove(prior);
        if(next!=null)changed.add(next);
        changed.sort(Comparator.comparingInt(Key::ms));
        return new StudioMotion(in,out,pause,changed,blend);
    }
    /** Replace the two position channels atomically at source time, keeping each easing curve. */
    public StudioMotion position(int ms,double x,double y){
        var result=this;
        for(var axis:List.of(Channel.X,Channel.Y)){
            var prior=keys.stream().filter(k->k.channel==axis && k.ms==ms).findFirst().orElse(null);
            result=result.key(prior,new Key(axis,ms,axis==Channel.X?x:y,
                prior==null?Curve.of(Ease.BOTH):prior.curve));
        }
        return result;
    }
    public double value(Channel channel,long ms){
        Key a=null,b=null;
        for(var k:keys)if(k.channel==channel){
            if(k.ms<=ms && (a==null || k.ms>a.ms))a=k;
            if(k.ms>ms && (b==null || k.ms<b.ms))b=k;
        }
        if(a==null && b==null)return switch(channel){case SCALE,OPACITY,WIDTH,HEIGHT,SPEED,GAIN -> 100;case RADIUS -> 16;default -> 0;};
        if(a==null)return b.value;
        if(b==null)return a.value;
        double t=a.curve.at((double)(ms-a.ms)/(b.ms-a.ms));
        if(channel==Channel.COLOR)return StudioBinding.rgb((int)a.value,(int)b.value,t);
        return a.value+(b.value-a.value)*t;
    }
    public float alpha(long ms,int length){
        return alpha(ms,ms,length);
    }
    public float alpha(long ms,long edgeTime,int length){
        var edges=times(length);
        return (float)Math.clamp(in.sample(edgeTime,edges.inMs())*out.sample(length-edgeTime,edges.outMs())*value(Channel.OPACITY,ms)/100,0,1);
    }
    public record Pose(double scale,double angle,double x,double y,double z,double width,double height,double yaw,double pitch){
        public static final Pose STILL=new Pose(1,0,0,0,0,1,1,0,0);
    }
    public Pose pose(long ms,int length){
        return pose(ms,ms,length);
    }
    public Pose pose(long ms,long edgeTime,int length){
        double scale=value(Channel.SCALE,ms)/100,angle=value(Channel.ANGLE,ms);
        double x=value(Channel.X,ms),y=value(Channel.Y,ms);
        var edges=times(length);
        for(int i=0;i<2;i++){
            Edge e=i==0?in:out;
            double v=e.sample(i==0?edgeTime:length-edgeTime,i==0?edges.inMs():edges.outMs());
            switch(e.style){
                case GROW -> scale*=v;
                case SPIN -> angle+=180*(1-v);
                case LEFT -> x-=100*(1-v);
                case RIGHT -> x+=100*(1-v);
                case ABOVE -> y+=100*(1-v);
                case BELOW -> y-=100*(1-v);
                default -> {}
            }
        }
        return new Pose(Math.clamp(scale,0,10),angle,x,y,value(Channel.Z,ms),
            Math.clamp(value(Channel.WIDTH,ms)/100,0,10),Math.clamp(value(Channel.HEIGHT,ms)/100,0,10),
            value(Channel.YAW,ms),value(Channel.PITCH,ms));
    }
}
