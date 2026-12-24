package dev.abros.rivet.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.abros.rivet.core.StudioEffect;
import org.joml.Matrix4f;
import static java.lang.Math.*;

/** Screen-space materials. Coordinates span [-1,1]; seeds and motion depend only on the sampled clip. */
final class StudioCinema {
    private final Matrix4f matrix;
    private final VertexConsumer mesh;
    private final StudioEffect.Sample sample;
    private final float x,y,w,h;
    private static final double TURN=2*PI;
    StudioCinema(Matrix4f matrix,VertexConsumer mesh,StudioEffect.Sample sample,float x,float y,int width,int height){
        this.matrix=matrix;this.mesh=mesh;this.sample=sample;this.x=x;this.y=y;
        w=width*sample.effect().size()/200f;h=height*sample.effect().size()/200f;
    }
    private void vertex(double u,double v,int rgb,double opacity){
        int alpha=(int)(255*sample.strength()*clamp(opacity,0,1));
        mesh.addVertex(matrix,x+(float)u*w,y+(float)v*h,0).setColor(alpha<<24|rgb);
    }
    private void rect(double l,double t,double r,double b,int rgb,double a){
        vertex(l,t,rgb,a);vertex(l,b,rgb,a);vertex(r,b,rgb,a);vertex(r,t,rgb,a);
    }
    private static double random(int i){
        int z=i*0x9e3779b9+0x846ca68b;
        z=(z^(z>>>16))*0x7feb352d;
        return ((z^(z>>>15))&0x7fffffff)/2147483648d;
    }
    private static double fract(double x){return x-floor(x);}
    private static double bell(double x){return exp(-x*x);}
    private double phase(double hz){return TURN*sample.cycles(hz);}

    void draw(){
        switch(sample.effect().type()){
            case FLASH -> rect(-1,-1,1,1,0xfffcf4,1);
            case TECHNOLOGICAL_GLITCH -> glitch();
            case FILM_GRAIN -> grain();
            case VIGNETTE -> ring(.4,1,0,0,.81,0);
            case BURNING -> {
                ring(.5,.91,0xf44709,0,.72,.10);
                ring(.91,.97,0xffad29,.72,1,.10);
                ring(.97,1.14,0x1e0801,0,1,.10);
                particles(true);
            }
            case ASHES -> particles(false);
            case MEMORY -> {
                rect(-1,-1,1,1,0xf9ad47,.12);
                ring(.28,1,0xffd68a,0,.47+.12*sin(phase(.25)),0);
                glow(-.72+.1*sin(phase(.125)),-.8,.95,0xfffadc,.48);
            }
            case BLINK -> blink();
            case SPEED_LINES -> speed();
            case HEARTBEAT -> {
                double t=fract(sample.cycles(1.2));
                double beat=bell((t-.3)*15)+.66*bell((t-.52)*19);
                ring(.55-.35*beat,1,0x260009,0,.35+.6*beat,0);
                rect(-1,-1,1,1,0x160005,.15*beat);
            }
            default -> throw new IllegalArgumentException("Expected screen effect");
        }
    }
    // Interpolate a circular inner contour to a rectangular screen perimeter.
    private void ring(double inner,double outer,int color,double low,double high,double noise){
        double t=phase(.5);
        for(int i=0;i<128;i++){
            edge(i,inner,noise,t,color,low);edge(i+1,inner,noise,t,color,low);
            edge(i+1,outer,noise,t,color,high);edge(i,outer,noise,t,color,high);
        }
    }
    private void edge(int i,double r,double noise,double t,int rgb,double alpha){
        double a=TURN*i/128,dx=cos(a),dy=sin(a);
        double wave=noise==0?0:noise*(.56*sin(11*a+t)+.28*sin(23*a-2*t)+.16*cos(39*a+t));
        double scale=(r+wave)*(1+min(1,r)*(1/max(abs(dx),abs(dy))-1));
        vertex(dx*scale,dy*scale,rgb,alpha);
    }
    private void glow(double u,double v,double radius,int rgb,double alpha){
        for(int i=0;i<24;i++){
            double a=TURN*i/24,b=TURN*(i+1)/24;
            vertex(u,v,rgb,alpha);vertex(u+cos(b)*radius,v+sin(b)*radius,rgb,0);
            vertex(u+cos(a)*radius,v+sin(a)*radius,rgb,0);vertex(u,v,rgb,alpha);
        }
    }
    private void blink(){
        double t=sample.period()>0?sample.elapsed()/(double)sample.period():sample.elapsed()/1400d;
        double open=clamp(.5+.62*cos(TURN*t),0,1);
        for(int i=0;i<64;i++){
            double a=i/32d-1,b=a+1/32d;
            double l=open*(1.3-.3*a*a),r=open*(1.3-.3*b*b);
            vertex(a,-1,0,1);vertex(a,-min(1,l),0,1);vertex(b,-min(1,r),0,1);vertex(b,-1,0,1);
            vertex(a,min(1,l),0,1);vertex(a,1,0,1);vertex(b,1,0,1);vertex(b,min(1,r),0,1);
        }
    }
    private void particles(boolean sparks){
        int count=w<40?18:110;
        for(int i=0;i<count;i++){
            double t=fract(random(i)+sample.cycles((sparks?.26:.07)*(1+i%3)));
            double u=random(i+217)*2-1+.07*sin(TURN*t+7*i);
            double v=sparks?1-.56*t:2*t-1;
            double d=(.002+.007*random(i+71))*min(w,h);
            rect(u-d/w,v-d/h,u+d/w,v+d/h,sparks?0xffba57:i%3==0?0x423e3d:0xf2eee6,.85*sin(PI*t));
        }
    }
    private void speed(){
        for(int i=0;i<96;i++){
            double a=i*TURN/96+.03*random(i),u=cos(a),v=sin(a);
            double t=fract(sample.cycles(1.5+i%3)+random(i+99)),d=.002+.01*random(i);
            double start=.24+.66*t,end=start+.25+.5*random(2*i);
            vertex(u*start,v*start,0xffffff,0);vertex(u*end-v*d,v*end+u*d,0xffffff,.82*sin(PI*t));
            vertex(u*end+v*d,v*end-u*d,0xffffff,.82*sin(PI*t));vertex(u*start,v*start,0xffffff,0);
        }
    }
    private void glitch(){
        int frame=(int)floor(sample.cycles(12)*997);
        for(int i=0;i<19;i++){
            double l=random(frame+i)*2-1,t=random(frame+i+19)*2-1;
            double r=l+.12+random(frame+i+38),b=t+.004+.04*random(frame+i+57);
            rect(l,t,r,b,0x34faff,.46);rect(l+.06,b,r+.06,b+.009,0xff2288,.64);
            rect(l-.04,t,r-.14,b,0x16172e,.54);
        }
        for(int i=0;i<64;i++)rect(-1,i/32d-1,1,i/32d-.995,0x181521,.18);
    }
    private void grain(){
        int frame=(int)floor(sample.cycles(18)*997);
        int count=clamp((int)(w*h/10),64,4500);
        double d=sqrt(w*h/count)*.28;
        for(int i=0;i<count;i++){
            double u=2*random(frame+i)-1,v=2*random(frame+i+count)-1;
            rect(u,v,u+d/w,v+d/h,i%2==0?0:0xffffff,.14);
        }
    }
}
