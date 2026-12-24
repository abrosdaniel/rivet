package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioMotion;
import dev.abros.rivet.core.StudioMotion.Channel;
import net.minecraft.client.gui.GuiGraphics;

/** Screen layer bounds in monitor coordinates. Scaling uses the same centre as playback. */
record StudioOverlayBox(double cx, double cy, double halfWidth, double halfHeight, double cos, double sin, StudioMonitor.Area area) {
    enum Grip {
        MOVE(0,0), ROTATE(0,-1), LEFT(-1,0), RIGHT(1,0), TOP(0,-1), BOTTOM(0,1),
        NW(-1,-1), NE(1,-1), SW(-1,1), SE(1,1);

        final int x, y;
        Grip(int x, int y) { this.x=x; this.y=y; }
        Channel channel() { return this==ROTATE ? Channel.ANGLE : x==0 ? Channel.HEIGHT : y==0 ? Channel.WIDTH : Channel.SCALE; }
    }

    static StudioOverlayBox fit(StudioMonitor.Area area, int width, int height, int inkWidth, int inkHeight, StudioMotion.Pose p) {
        double angle=Math.toRadians(p.angle());
        return new StudioOverlayBox(area.x()+area.w()*(.5+p.x()/100), area.y()+area.h()*(.5-p.y()/100),
            Math.max(10, 3+.5*inkWidth*area.w()/width*p.scale()*p.width()),
            Math.max(10, 3+.5*inkHeight*area.h()/height*p.scale()*p.height()),Math.cos(angle),Math.sin(angle),area);
    }

    // If the top is crowded, keep rotation outside tall layers instead of covering the text.
    private boolean fits(double x,double y){
        return x>=area.x()+5 && x<area.x()+area.w()-5 && y>=area.y()+5 && y<area.y()+area.h()-5;
    }
    private boolean rotateFromRight(){
        return !fits(cx+sin*(halfHeight+16),cy-cos*(halfHeight+16))
            && fits(cx+cos*(halfWidth+16),cy+sin*(halfWidth+16));
    }
    // Keep grips reachable when an image fills the monitor.
    private double rotationRadius(){
        double outer=halfHeight+16;
        double x=cx+sin*outer,y=cy-cos*outer;
        if(fits(x,y))return outer;
        if(rotateFromRight())return halfWidth+16;
        return Math.max(0,Math.min(halfHeight-17,Math.min(
            distance(cx,sin,area.x(),area.w()),distance(cy,-cos,area.y(),area.h()))-16));
    }
    private static double distance(double pos,double direction,int origin,int size){
        if(Math.abs(direction)<1e-8)return Double.POSITIVE_INFINITY;
        return ((direction>0?origin+size:origin)-pos)/direction;
    }
    private double rx(Grip g){return g==Grip.ROTATE && rotateFromRight()?halfWidth+16:g.x*halfWidth;}
    private double ry(Grip g){return g==Grip.ROTATE?(rotateFromRight()?0:-rotationRadius()):g.y*halfHeight;}
    private static int inset(double pos,int start,int length){
        int pad=Math.min(5,length/2);
        return (int)Math.round(Math.clamp(pos,start+pad,start+length-pad));
    }
    int x(Grip g){return inset(cx+cos*rx(g)-sin*ry(g),area.x(),area.w());}
    int y(Grip g){return inset(cy+sin*rx(g)+cos*ry(g),area.y(),area.h());}

    double direction(double x,double y){return Math.toDegrees(Math.atan2(y-cy,x-cx));}
    static double snap(double delta,boolean enabled){
        return enabled && Math.abs(delta)<=4 ? 0 : delta;
    }

    Grip hit(double x, double y) {
        for(var g:Grip.values())if(g!=Grip.MOVE && (g!=Grip.ROTATE || rotationRadius()>=8) && Math.hypot(x-x(g),y-y(g))<=5)return g;
        double dx=x-cx,dy=y-cy;
        return Math.abs(dx*cos+dy*sin)<=halfWidth && Math.abs(dy*cos-dx*sin)<=halfHeight ? Grip.MOVE : null;
    }

    double resize(Grip g,double dx,double dy,double initial) {
        double u=g.x*(halfWidth-3),v=g.y*(halfHeight-3);
        double factor=1+((dx*cos+dy*sin)*u+(dy*cos-dx*sin)*v)/(u*u+v*v);
        return Math.clamp(Math.round(Math.max(1,initial)*factor),1,1000);
    }

    void draw(GuiGraphics graphics,double mx,double my,boolean guides) {
        var hover=hit(mx,my);
        graphics.enableScissor(area.x(),area.y(),area.x()+area.w(),area.y()+area.h());
        try {
            if(guides){
                int midX=area.x()+area.w()/2,midY=area.y()+area.h()/2;
                int vertical=Math.abs(cx-area.x()-area.w()*.5)<.01?UiKit.accent():UiKit.muted();
                int horizontal=Math.abs(cy-area.y()-area.h()*.5)<.01?UiKit.accent():UiKit.muted();
                for(int i=0;i<area.w();i+=6)graphics.fill(area.x()+i,midY,area.x()+i+3,midY+1,horizontal);
                for(int i=0;i<area.h();i+=6)graphics.fill(midX,area.y()+i,midX+1,area.y()+i+3,vertical);
            }
            var a=Grip.SW;
            for(var b:new Grip[]{Grip.NW,Grip.NE,Grip.SE,Grip.SW}){
                UiIcons.line(graphics,(int)Math.round(cx+cos*a.x*halfWidth-sin*a.y*halfHeight),
                    (int)Math.round(cy+sin*a.x*halfWidth+cos*a.y*halfHeight),
                    (int)Math.round(cx+cos*b.x*halfWidth-sin*b.y*halfHeight),
                    (int)Math.round(cy+sin*b.x*halfWidth+cos*b.y*halfHeight),UiKit.accent());
                a=b;
            }
            if(rotationRadius()>=8){
                int x=x(Grip.ROTATE),y=y(Grip.ROTATE);
                var base=rotateFromRight()?Grip.RIGHT:Grip.TOP;
                UiIcons.line(graphics,x(base),y(base),x,y,UiKit.accent());
                UiKit.rounded(graphics,x-5,y-5,10,10,5,UiKit.surface(UiKit.Surface.CANVAS));
                UiKit.rounded(graphics,x-4,y-4,8,8,4,hover==Grip.ROTATE?UiKit.text():UiKit.accent());
                UiKit.rounded(graphics,x-2,y-2,4,4,2,UiKit.surface(UiKit.Surface.CANVAS));
            }
            for(var g:Grip.values())if(g!=Grip.MOVE && g!=Grip.ROTATE){
                UiKit.rounded(graphics,x(g)-3,y(g)-3,7,7,2,UiKit.surface(UiKit.Surface.CANVAS));
                UiKit.rounded(graphics,x(g)-2,y(g)-2,5,5,1,g==hover?UiKit.text():UiKit.accent());
            }
        }finally{graphics.disableScissor();}
    }
}
