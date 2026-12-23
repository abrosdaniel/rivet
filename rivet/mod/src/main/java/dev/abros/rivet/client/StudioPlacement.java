package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioEffect;
import dev.abros.rivet.core.StudioMotion;
import dev.abros.rivet.core.StudioMotion.Channel;
import dev.abros.rivet.core.StudioPoint;

/** Temporary edits in a camera-parallel plane. The camera itself never moves. */
record StudioPlacement(double x,double y,StudioPoint origin,Axis right,Axis up,double scale){
    record Axis(double x,double y,double z){}

    StudioPoint move(double mouseX,double mouseY){
        double h=(mouseX-x)*scale,v=(y-mouseY)*scale;
        return new StudioPoint(origin.dimension(),round(origin.x()+right.x*h+up.x*v),
            round(origin.y()+right.y*h+up.y*v),round(origin.z()+right.z*h+up.z*v));
    }

    enum Tool { MOVE, ROTATE, SCALE }
    enum Constraint { FREE, X, Y, Z }
    StudioPoint move(double mouseX,double mouseY,Constraint axis){
        if(axis==Constraint.FREE)return move(mouseX,mouseY);
        double h=(mouseX-x)*scale,v=(y-mouseY)*scale;
        double a=axis==Constraint.X?right.x:axis==Constraint.Y?right.y:right.z;
        double b=axis==Constraint.X?up.x:axis==Constraint.Y?up.y:up.z;
        double length=Math.hypot(a,b);
        double delta=length<.2?v:(a*h+b*v)/length;
        return new StudioPoint(origin.dimension(),axis==Constraint.X?round(origin.x()+delta):origin.x(),
            axis==Constraint.Y?round(origin.y()+delta):origin.y(),axis==Constraint.Z?round(origin.z()+delta):origin.z());
    }
    StudioEffect drag(StudioEffect fx,double mouseX,double mouseY,Tool tool,Constraint axis){
        if(mouseX==x && mouseY==y)return fx;
        var point=origin;
        var t=fx.placement();
        double dx=mouseX-x,dy=y-mouseY;
        if(tool==Tool.MOVE)point=move(mouseX,mouseY,axis);
        else if(tool==Tool.ROTATE){
            double yaw=t.yaw(),pitch=t.pitch(),roll=t.roll();
            if(axis==Constraint.FREE || axis==Constraint.Y)yaw=Math.IEEEremainder(yaw+dx,360);
            if(axis==Constraint.FREE || axis==Constraint.X)pitch=Math.IEEEremainder(pitch+dy,360);
            if(axis==Constraint.Z)roll=Math.IEEEremainder(roll+dx,360);
            t=new StudioEffect.Transform(t.width(),t.height(),round(yaw),round(pitch),round(roll));
        }else if(axis==Constraint.X || axis==Constraint.Y){
            double w=t.width(),h=t.height();
            if(axis==Constraint.X)w=round(Math.clamp(w*Math.exp(dx/100),.1,256));
            else h=round(Math.clamp(h*Math.exp(dy/100),.1,256));
            t=new StudioEffect.Transform(w,h,t.yaw(),t.pitch(),t.roll());
        }else t=adjust(t,(dx+dy)/10,false);
        return new StudioEffect(fx.type(),fx.size(),point,fx.audience(),tool==Tool.MOVE?fx.transform():t,fx.shape(),fx.binding());
    }

    /** Convert a gizmo gesture into offsets relative to the unchanged world anchor. */
    static StudioMotion animate(StudioMotion original,int ms,StudioEffect before,StudioEffect after){
        var a=before.anchor();var b=after.anchor();
        var t=before.placement();var u=after.placement();
        var result=original;
        result=adjustKey(result,Channel.X,ms,b.x()-a.x());
        result=adjustKey(result,Channel.Y,ms,b.y()-a.y());
        result=adjustKey(result,Channel.Z,ms,b.z()-a.z());
        result=adjustKey(result,Channel.ANGLE,ms,Math.IEEEremainder(u.roll()-t.roll(),360));
        result=adjustKey(result,Channel.YAW,ms,Math.IEEEremainder(u.yaw()-t.yaw(),360));
        result=adjustKey(result,Channel.PITCH,ms,Math.IEEEremainder(u.pitch()-t.pitch(),360));
        double w=u.width()/t.width(),h=u.height()/t.height();
        if(Math.abs(w-h)<.00001)return adjustKey(result,Channel.SCALE,ms,(w-1)*result.value(Channel.SCALE,ms));
        result=adjustKey(result,Channel.WIDTH,ms,(w-1)*result.value(Channel.WIDTH,ms));
        return adjustKey(result,Channel.HEIGHT,ms,(h-1)*result.value(Channel.HEIGHT,ms));
    }
    private static StudioMotion adjustKey(StudioMotion m,Channel channel,int ms,double delta){
        if(Math.abs(delta)<.000001)return m;
        var prior=m.keys().stream().filter(k->k.channel()==channel && k.ms()==ms).findFirst().orElse(null);
        var curve=prior==null?StudioMotion.Curve.of(StudioMotion.Ease.BOTH):prior.curve();
        return m.key(prior,new StudioMotion.Key(channel,ms,m.value(channel,ms)+delta,curve));
    }

    static StudioEffect.Transform adjust(StudioEffect.Transform before,double steps,boolean rotate){
        double width=before.width(),height=before.height(),roll=before.roll();
        if(rotate)roll=Math.IEEEremainder(roll+steps*5,360);
        else{
            double factor=Math.clamp(Math.pow(1.1,steps),.1/Math.min(width,height),256/Math.max(width,height));
            width=round(width*factor);height=round(height*factor);
        }
        return new StudioEffect.Transform(width,height,before.yaw(),before.pitch(),round(roll));
    }

    private static double round(double value){return Math.round(value*100d)/100d;}
}
