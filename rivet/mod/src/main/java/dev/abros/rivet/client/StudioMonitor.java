package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.TextureTarget;
import dev.abros.rivet.core.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import java.util.UUID;
import static org.lwjgl.opengl.GL30.*;

/** One world pass. Fit the composited viewer frame into the monitor, preserving its aspect ratio. */
final class StudioMonitor {
    private TextureTarget target;
    private String pending="",problem="";
    private long next,expires;
    private boolean streaming;
    private StudioPath.Pose requested;
    private Object level;
    private int cx,cz;

    record Area(int x,int y,int w,int h){}
    static Area fit(int x,int y,int w,int h,int width,int height){
        double scale=Math.min((double)w/Math.max(1,width),(double)h/Math.max(1,height));
        int a=Math.max(1,(int)Math.round(scale*width)),b=Math.max(1,(int)Math.round(scale*height));
        return new Area(x+(w-a)/2,y+(h-b)/2,a,b);
    }

    void present(GuiGraphics g,Area area){
        var main=Minecraft.getInstance().getMainRenderTarget();
        int w=main.viewWidth,h=main.viewHeight;
        if(w<=0 || h<=0 || g.guiWidth()<=0 || g.guiHeight()<=0)return;
        int left=Math.round(area.x*(float)w/g.guiWidth()),bottom=h-Math.round((area.y+area.h)*(float)h/g.guiHeight());
        int sw=Math.max(1,Math.round(area.w*(float)w/g.guiWidth())),sh=Math.max(1,Math.round(area.h*(float)h/g.guiHeight()));
        UiCanvas.flush(g);g.flush();
        int read=glGetInteger(GL_READ_FRAMEBUFFER_BINDING),draw=glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        if(draw!=main.frameBufferId)return;
        int texture=glGetInteger(GL_TEXTURE_BINDING_2D);
        try{
            if(target==null)target=new TextureTarget(sw,sh,false,Minecraft.ON_OSX);
            else if(target.width!=sw || target.height!=sh)target.resize(sw,sh,Minecraft.ON_OSX);
            glBindFramebuffer(GL_READ_FRAMEBUFFER,main.frameBufferId);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,target.frameBufferId);
            glBlitFramebuffer(0,0,w,h,0,0,sw,sh,GL_COLOR_BUFFER_BIT,GL_LINEAR);
            glBindFramebuffer(GL_READ_FRAMEBUFFER,target.frameBufferId);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,main.frameBufferId);
            glBlitFramebuffer(0,0,sw,sh,left,bottom,left+sw,bottom+sh,GL_COLOR_BUFFER_BIT,GL_NEAREST);
        }finally{
            com.mojang.blaze3d.platform.GlStateManager._bindTexture(texture);
            glBindFramebuffer(GL_READ_FRAMEBUFFER,read);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,draw);
        }
    }

    void tick(StudioPath.Pose pose,long now){
        var mc=Minecraft.getInstance();
        if(pose==null || mc.level==null || !ServerMenuClient.available()){
            leave();return;
        }
        int x=net.minecraft.util.Mth.floor(pose.x())>>4,z=net.minecraft.util.Mth.floor(pose.z())>>4;
        if(!pending.isEmpty() && now>=expires){pending="";problem="timeout";}
        if(!pending.isEmpty() || now<next && (x==cx && z==cz || now<next-300))return;
        if(!streaming && StudioTerrainClient.loaded(pose.x(),pose.z())){problem="";return;}
        requested=pose;cx=x;cz=z;level=mc.level;
        pending=UUID.randomUUID().toString();
        next=now+450;expires=now+2500;
        var q=new JsonObject();
        q.addProperty("action","studio");q.addProperty("op","flight");q.addProperty("request",pending);
        q.add("pose",Json.GSON.toJsonTree(pose));
        ServerMenuClient.request(q);
    }
    boolean receive(JsonObject reply){
        if(pending.isEmpty() || !pending.equals(Json.opt(reply,"request","")))return false;
        pending="";
        if(!"studioFlight".equals(Json.opt(reply,"kind",""))){problem="camDenied";return true;}
        streaming=reply.has("stream") && reply.get("stream").getAsBoolean();
        problem=reply.has("outside")?"camRange":streaming?"":"camOther";
        return true;
    }
    String issue(StudioPath.Pose pose){
        if(pose==null || StudioTerrainClient.loaded(pose.x(),pose.z()))return "";
        return problem.isEmpty()?"frameLoading":problem;
    }
    private void leave(){
        if(requested!=null && level==Minecraft.getInstance().level && ServerMenuClient.available()){
            var q=new JsonObject();
            q.addProperty("action","studio");q.addProperty("op","leaveFlight");
            q.addProperty("request",UUID.randomUUID().toString());
            ServerMenuClient.request(q);
        }
        next=0;requested=null;pending=problem="";level=null;streaming=false;
    }
    void close(){
        leave();
        if(target!=null){target.destroyBuffers();target=null;}
    }
}
