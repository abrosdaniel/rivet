package dev.abros.rivet.client;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Camera;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import java.util.*;
import dev.abros.rivet.core.StudioProject.Cue;
import dev.abros.rivet.core.StudioPoint;
import dev.abros.rivet.client.StudioPlacement.Constraint;

/** Camera-relative projection shared with the world renderer. Handles stay a constant size in GUI pixels. */
final class StudioGizmo {
    record Dot(int x,int y,double distance){
        double gap(double a,double b){return Math.hypot(a-x,b-y);}
    }
    private final Matrix4f pv=new Matrix4f();
    private Vec3 eye,right,up;
    private double focal;
    private int width,height;
    private final Map<Constraint,Dot> handles=new EnumMap<>(Constraint.class);
    private record Target(Dot dot,double rx,double ry){
        boolean contains(double x,double y){return Math.hypot((x-dot.x)/rx,(y-dot.y)/ry)<=1;}
    }
    private final Map<UUID,Target> dots=new LinkedHashMap<>();
    private static final Vec3[] AXES={Vec3.ZERO,new Vec3(1,0,0),new Vec3(0,1,0),new Vec3(0,0,1)};
    private static final int[] COLORS={0xffffffff,0xffff676d,0xff65e59b,0xff71b3ff};
    void capture(Camera camera,int width,int height){
        this.width=width;this.height=height;
        eye=camera.getPosition();
        right=new Vec3(camera.getLeftVector()).scale(-1);
        up=new Vec3(camera.getUpVector());
        var projection=RenderSystem.getProjectionMatrix();
        focal=Math.max(1,Math.abs(projection.m11())*height/2);
        pv.set(projection).mul(RenderSystem.getModelViewMatrix());
    }
    Dot project(Vec3 point){
        if(eye==null)return null;
        var d=point.subtract(eye);
        var clip=pv.transform(new Vector4f((float)d.x,(float)d.y,(float)d.z,1));
        if(!(clip.w>.05))return null;
        double x=(1+clip.x/clip.w)*width*.5,y=(1-clip.y/clip.w)*height*.5;
        if(x<0 || y<0 || x>width || y>height)return null;
        return new Dot((int)Math.round(x),(int)Math.round(y),clip.w);
    }
    StudioPlacement grab(Vec3 center,String dimension,double x,double y){
        var dot=project(center);
        if(dot==null)return null;
        return new StudioPlacement(x,y,new StudioPoint(dimension,center.x,center.y,center.z),
            new StudioPlacement.Axis(right.x,right.y,right.z),new StudioPlacement.Axis(up.x,up.y,up.z),dot.distance/focal);
    }
    void begin(){dots.clear();handles.clear();}
    void marker(GuiGraphics g,Cue q,int head){
        boolean sound=q.sound()!=null;
        var center=StudioSpatial.center(q,head);
        var d=project(center);if(d==null)return;
        double rx=10,ry=10;
        if(!sound){
            var matrix=StudioWorldEffects.matrix(q.effect(),q.poseAt(head),(int)q.sourceTime(head),center.subtract(eye));
            for(int x:new int[]{-1,1})for(int y:new int[]{-1,1}){
                var corner=matrix.transform(new Vector4f(x,y,0,1));
                pv.transform(corner);
                if(corner.w<=.05f)continue;
                rx=Math.max(rx,Math.abs((1+corner.x/corner.w)*width*.5-d.x));
                ry=Math.max(ry,Math.abs((1-corner.y/corner.w)*height*.5-d.y));
            }
        }
        dots.put(q.id(),new Target(d,rx,ry));
        UiKit.control(g,d.x-5,d.y-5,11,11,UiKit.surface());
        UiKit.control(g,d.x-3,d.y-3,7,7,sound?0xffffc170:UiKit.text());
    }
    void axes(GuiGraphics g,net.minecraft.client.gui.Font font,Vec3 center,Constraint axis,boolean scale2d){
        var d=project(center);if(d==null)return;
        handles.put(Constraint.FREE,d);
        for(var a:Constraint.values()){
            if(a==Constraint.FREE || a==Constraint.Z && scale2d)continue;
            var v=AXES[a.ordinal()];
            double x=v.dot(right),y=-v.dot(up),norm=Math.hypot(x,y);
            if(norm<.2)continue;
            int ex=d.x+(int)Math.round(40*x/norm),ey=d.y+(int)Math.round(40*y/norm);
            int color=COLORS[a.ordinal()];
            handles.put(a,new Dot(ex,ey,d.distance));
            UiIcons.line(g,d.x,d.y,ex,ey,color);
            UiKit.control(g,ex-7,ey-7,15,15,axis==a?color:UiKit.surface());
            Ui.text(g,font,a.name(),ex-3,ey-4,axis==a?0xff121212:color,false);
        }
        UiKit.control(g,d.x-5,d.y-5,11,11,UiKit.accent());
    }
    Constraint hit(double x,double y){
        for(var entry:handles.entrySet())if(entry.getValue().gap(x,y)<=9)return entry.getKey();
        return null;
    }
    UUID pick(double x,double y,UUID selected){
        boolean exact=dots.values().stream().anyMatch(t->t.dot.gap(x,y)<10);
        var ids=dots.entrySet().stream().filter(e->exact?e.getValue().dot.gap(x,y)<10:e.getValue().contains(x,y))
            .sorted(Comparator.comparingDouble(e->e.getValue().dot.distance)).map(Map.Entry::getKey).toList();
        return ids.isEmpty()?null:ids.get((ids.indexOf(selected)+1)%ids.size());
    }
    static void link(GuiGraphics g,Dot a,Dot b){
        if(a!=null && b!=null)UiIcons.line(g,a.x,a.y,b.x,b.y,UiKit.accent());
    }
}
