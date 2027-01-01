package dev.abros.rivet.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.abros.rivet.core.StudioEffect;
import net.minecraft.client.Minecraft;
import net.minecraft.client.ParticleStatus;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;


/** Shared geometry for fixed world planes and optional screen overlays. All motion is a function of the show clock, even after a seek. */
final class StudioEffects {
    private final Matrix4f matrix;
    private final VertexConsumer mesh;
    private final float x,y,r,alpha;
    private final StudioEffect.Sample sample;
    private final double t;
    private final int ink,count;
    private final StudioEffect.Shape shape;

    static void draw(GuiGraphics g,StudioEffect.Sample sample,int left,int top,int width,int height){
        if(sample==null || sample.strength()<=0)return;
        var mc=Minecraft.getInstance();

        float x=left+width*.5f,y=top+height*.5f;
        float radius=Math.min(width,height)*sample.effect().size()/200f;
        g.enableScissor(left,top,left+width,top+height);
        try{
            if(sample.effect().type().screenOnly()){
                if(StudioFilm.draw(g,sample,x,y,width,height))return;
                new StudioCinema(g.pose().last().pose(),g.bufferSource().getBuffer(RenderType.gui()),sample,x,y,width,height).draw();
            }else if(StudioSkyShader.supports(sample)){
                g.flush();
                var def=StudioSkyShader.definition(sample.effect());
                if(dev.abros.rivet.core.StudioPackage.atlas(def)){
                    float ratio=(float)(def.width()/def.height());
                    radius=Math.min(width,height*ratio)*sample.effect().size()/200f;
                    var matrix=new Matrix4f(g.pose().last().pose()).translate(x,y,0).scale(1,1/ratio,1);
                    StudioSkyShader.draw(matrix,g.bufferSource().getBuffer(StudioSkyShader.LAYER),sample,0,0,radius);
                }else StudioSkyShader.draw(g.pose().last().pose(),g.bufferSource().getBuffer(StudioSkyShader.LAYER),sample,x,y,radius);
            }else new StudioEffects(g.pose().last().pose(),g.bufferSource().getBuffer(RenderType.gui()),sample,x,y,radius,mc.options.particles().get()).render(sample.effect().type());
            g.flush();
        }finally{g.disableScissor();}
    }

    static void world(Matrix4f matrix,VertexConsumer mesh,StudioEffect.Sample sample,ParticleStatus density){
        new StudioEffects(matrix,mesh,sample,0,0,1,density).render(sample.effect().type());
    }

    private StudioEffects(Matrix4f matrix,VertexConsumer mesh,StudioEffect.Sample sample,float x,float y,float radius,ParticleStatus density){
        shape=sample.effect().shape();
        this.x=x;this.y=y;r=radius;this.sample=sample;t=sample.radians(1);alpha=sample.strength();ink=sample.color();
        count=switch(density){case ALL->96;case DECREASED->48;case MINIMAL->24;};
        this.matrix=matrix;this.mesh=mesh;
    }

    private void vertex(double a,double b,int color){
        mesh.addVertex(matrix,x+(float)a*r,y+(float)b*r,0).setColor(color);
    }

    private void band(double ax,double ay,double bx,double by,double dx,double dy,int rgb,double opacity){
        // GUI coordinates grow downwards. Keep the front face for vertical and diagonal bands.
        if(dx*(by-ay)>dy*(bx-ax)){dx=-dx;dy=-dy;}
        int color=(int)(255*alpha*opacity)<<24|rgb;
        vertex(ax-dx,ay-dy,color);vertex(ax+dx,ay+dy,color);
        vertex(bx+dx,by+dy,color);vertex(bx-dx,by-dy,color);
    }

    private void line(double ax,double ay,double bx,double by,double width,int rgb,double opacity){
        double scale=width/Math.max(.0001,Math.hypot(ax-bx,ay-by));
        band(ax,ay,bx,by,(ay-by)*scale,(bx-ax)*scale,rgb,opacity);
    }

    private void ribbon(double a,double b,double h,double start,double end,int rgb,double opacity){
        int color=(int)(255*alpha*opacity)<<24|rgb;
        vertex(a-start,h-1/48d,color);vertex(b-end,h,color);
        vertex(b+end,h,color);vertex(a+start,h-1/48d,color);
    }

    private int mist(double h){
        return (int)(alpha*95*(1-h*h)*(.75+.25*Math.sin(t+7*h)))<<24|ink;
    }

    private void render(StudioEffect.Type type){
        if(shape!=null){
            for(int i=0;i<shape.copies();i++){
                double angle=Math.toRadians(sample.cycles(shape.speed()*shape.copies()/360)*360/shape.copies()+360d*i/shape.copies());
                double c=Math.cos(angle),s=Math.sin(angle),x0=0,y0=0;
                boolean first=true;
                for(var point:shape.points()){
                    double u=point.x()*c-point.y()*s,v=point.x()*s+point.y()*c;
                    if(!first){
                        line(x0,y0,u,v,shape.width()*3,ink,.18);
                        line(x0,y0,u,v,shape.width(),ink,1);
                    }
                    x0=u;y0=v;first=false;
                }
            }
            return;
        }
        switch(type){
            case RIFT,LIGHTNING -> {
                double prior=0,last=0;
                for(int i=1;i<=96;i++){
                    double h=i/48d-1,bulge=1-h*h;
                    double edge=bulge*(.09*Math.sin(7*h+t)+.021*Math.sin(i*37.2)+.012*Math.sin(i*8.6));
                    double half=type==StudioEffect.Type.RIFT?.13*bulge*(.86+.14*Math.sin(i*1.6+t)):0;
                    double taper=Math.min(1,bulge*6);
                    double previous=Math.min(1,(1-(h-1/48d)*(h-1/48d))*6);
                    for(int glow=5;glow>0;glow--){
                        double spread=glow*.028;
                        ribbon(prior,edge,h,last+spread*previous,half+spread*taper,ink,.105);
                    }
                    ribbon(prior,edge,h,last+.024*previous,half+.024*taper,ink,1);
                    ribbon(prior,edge,h,last+.008*previous,half+.008*taper,0xf4eeff,.97);
                    if(type==StudioEffect.Type.RIFT)ribbon(prior,edge,h,last,half,0x0c071b,1);
                    prior=edge;last=half;
                }
                for(int i=0;i<count/2;i++){
                    double phase=(i*.618034+sample.cycles(.15))%1,v=Math.sin(i*72.3)*.95;
                    double u=(i%2==0?1:-1)*(.2+.45*phase)+.09*Math.sin(7*v+t);
                    double size=.009*(1-phase);
                    band(u-size,v,u+size,v,0,size,ink,Math.sin(phase*Math.PI));
                }
            }
            case AURORA -> {
                for(int i=0;i<count;i++){
                    double a=i*2d/count-1,b=(i+1)*2d/count-1;
                    double u=.23*Math.sin(a*5+sample.radians(.35)),v=.23*Math.sin(b*5+sample.radians(.35));
                    int base=(int)(155*alpha*(1-a*a))<<24|0x55ffcb;
                    vertex(a,u,base);vertex(b,v,base);vertex(b,v-.65,0x8855ff);vertex(a,u-.65,0x8855ff);
                }
            }
            case HAZE -> {
                for(int i=0;i<64;i++){
                    double h=i/32d-1;
                    double next=h+1/32d;
                    int upper=mist(h),lower=mist(next);
                    vertex(-1.6,h,upper);vertex(-1.6,next,lower);
                    vertex(1.6,next,lower);vertex(1.6,h,upper);
                }
            }
            case CRACKS -> {
                for(int arm=0;arm<7;arm++){
                    double a=arm*2.4,u=0,v=0;
                    for(int j=1;j<=9;j++){
                        double angle=a+.09*Math.sin(j*47+arm);
                        double size=j*.11*alpha;
                        double p=Math.cos(angle)*size,q=Math.sin(angle)*size;
                        line(u,v,p,q,.0014*(11-j),ink,.9);
                        u=p;v=q;
                    }
                }
            }
            case PULSE -> {
                double phase=(sample.cycles(.55))%1;
                for(int i=0;i<count;i++){
                    double a=i*2*Math.PI/count,b=(i+1)*2*Math.PI/count;
                    line(Math.cos(a)*phase,Math.sin(a)*phase,Math.cos(b)*phase,Math.sin(b)*phase,.022,ink,(1-phase)*Math.min(1,phase*18));
                }
            }
            case STREAMS -> {
                int segments=Math.max(16,count/2);
                for(int arm=0;arm<4;arm++){
                    int tint=switch(arm){case 0->0xff8030;case 1->0x39cfff;case 2->0x7ae46c;default->ink;};
                    double start=arm*Math.PI*.5+sample.radians(.35),px=Math.cos(start),py=Math.sin(start);
                    for(int i=1;i<=segments;i++){
                        double phase=i/(double)segments,angle=start+phase*3.35;
                        double u=Math.cos(angle)*(1-phase),v=Math.sin(angle)*(1-phase);
                        double weight=.5+.5*Math.cos(phase*14-sample.radians(4));
                        double width=.006+.022*Math.sin(phase*Math.PI)+.01*weight;
                        line(px,py,u,v,width*2.7,tint,.22);
                        line(px,py,u,v,width,tint,.95);
                        line(px,py,u,v,width*.34,0xffffff,.5+.48*weight);
                        px=u;py=v;
                    }
                }
            }
            case VORTEX,DUST,DEBRIS -> {
                for(int i=0;i<count;i++){
                    double phase=(i*.618034+sample.cycles(.24))%1;
                    double a=i*2.4+t+phase*5;
                    boolean wind=type==StudioEffect.Type.DUST || type==StudioEffect.Type.DEBRIS;
                    double u=wind?Math.sin(i*63.1)+.09*Math.sin(a):Math.cos(a)*(1-phase);
                    double v=wind?1-2*phase:Math.sin(a)*(1-phase);
                    double size=type==StudioEffect.Type.DEBRIS?.033:.012;
                    band(u-size,v,u+size,v,0,size,ink,Math.sin(phase*Math.PI));
                }
            }
        }
    }
}
