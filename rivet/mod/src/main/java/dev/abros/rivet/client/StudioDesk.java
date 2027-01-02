package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioProject.*;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import java.util.Locale;

/** The monitor is an opening onto the world already rendered by Minecraft. */
final class StudioDesk {
    final int width,height,header,rail,inspector,monitorX,monitorY,monitorEnd,monitorBottom;
    final int transport,deck,ruler,lanes,laneCount,scaleX,scaleW,sceneY,sceneH,sceneRows;
    final boolean wide,shortWindow,focus;
    StudioDesk(int width,int height,int tracks,boolean focus) {
        this.focus=focus;
        this.width=width;this.height=height;
        var workspace=UiWorkspace.fit(width,height);
        shortWindow=height<310;
        wide=!focus && !workspace.compact() && height>=410 && width>=610;
        header=shortWindow?28:36;
        rail=Math.clamp(width/5,width>=370?112:96,212);
        inspector=wide?Math.clamp(width/4,156,246):0;
        sceneY=header+28;
        sceneH=shortWindow?24:36;
        monitorX=focus?8:rail+8;
        monitorY=header+(shortWindow?4:24);
        monitorEnd=width-inspector-8;
        int maxRows=shortWindow?2:height<410?3:height<600?5:8;
        laneCount=Math.clamp(tracks,shortWindow?1:2,maxRows);
        lanes=height-8-24*laneCount;
        ruler=lanes-18;
        deck=ruler-28;
        transport=deck-26;
        monitorBottom=transport-4;
        sceneRows=Math.max(1,(deck-sceneY-48)/sceneH);
        scaleX=rail+6;
        scaleW=Math.max(1,width-14-scaleX);
    }
    static String tickLabel(int ms,int step){
        String label=time(ms);
        return step>=1000?label.substring(0,label.indexOf('.')):step>=10?label:label+(ms%10);
    }
    static String time(int ms) {
        return String.format(Locale.ROOT,"%02d:%02d.%02d",ms/60000,ms/1000%60,ms/10%100);
    }
    private static void block(GuiGraphics g,int x,int y,int w,int h,UiKit.Surface role) {
        UiKit.surface(g,x,y,w,h,UiKit.surface(role));
    }
    void background(GuiGraphics g) {
        block(g,0,0,width,header,UiKit.Surface.PANEL);
        if(!focus)block(g,0,header,rail,deck-header,UiKit.Surface.PANEL);
        block(g,width-inspector,header,inspector,deck-header,UiKit.Surface.PANEL);
        block(g,monitorX-8,header,monitorEnd-monitorX+16,monitorY-header,UiKit.Surface.CANVAS);
        block(g,monitorX-8,monitorY,8,monitorBottom-monitorY,UiKit.Surface.CANVAS);
        block(g,monitorEnd,monitorY,8,monitorBottom-monitorY,UiKit.Surface.CANVAS);
        block(g,monitorX-8,monitorBottom,monitorEnd-monitorX+16,deck-monitorBottom,UiKit.Surface.CANVAS);
        block(g,0,deck,width,height-deck,UiKit.Surface.CANVAS);
        block(g,0,deck,width,26,UiKit.Surface.PANEL);
        block(g,0,ruler,rail,height-ruler,UiKit.Surface.PANEL);
        UiKit.surface(g,0,header-1,width,1,UiKit.border());
        UiKit.surface(g,0,deck,width,1,UiKit.border());
        if(!focus)UiKit.surface(g,rail,header,1,deck-header,UiKit.border());
        if(wide)UiKit.surface(g,width-inspector,header,1,deck-header,UiKit.border());
    }
    void monitor(GuiGraphics g,Scene scene,int ms){
        StudioFrame.draw(g,scene.frame(ms),monitorX,monitorY,monitorEnd-monitorX,monitorBottom-monitorY);
    }
    int pixel(int time,int start,int span) {
        return scaleX+(int)((long)(time-start)*scaleW/span);
    }
    void drawTimeline(GuiGraphics g,Font font,Scene data,int start,int span,int ms,int selected,int first) {
        // Keep ticks anchored to project time when the viewport pans.
        int step=1;
        while((long)step*scaleW<66L*span) {
            if(2L*step*scaleW>=66L*span){step*=2;break;}
            if(5L*step*scaleW>=66L*span){step*=5;break;}
            step*=10;
        }
        int minor=Math.max(1,step/(step%5==0?5:2));
        int right=scaleX;
        for(int t=start+(minor-start%minor)%minor;t<=start+span;t+=minor){
            int px=pixel(t,start,span);
            boolean major=t%step==0;
            UiKit.surface(g,px,lanes-(major?6:3),1,major?5:2,UiKit.border());
            if(!major)continue;
            String mark=tickLabel(t,step);
            int label=Math.clamp(px-font.width(mark)/2,scaleX,Math.max(scaleX,width-8-font.width(mark)));
            if(label<right)continue;
            Ui.text(g,font,mark,label,ruler+1,UiKit.muted(),false);
            right=label+font.width(mark)+6;
        }
        for(int row=0;row<laneCount;row++) {
            int yy=lanes+row*24,index=first+row;
            UiKit.control(g,scaleX,yy,scaleW,21,UiKit.surface(UiKit.Surface.INPUT));
            if(index>=data.cues().size())continue;
            var item=data.cues().get(index);
            int a=pixel(item.start(),start,span),b=pixel(item.start()+item.duration(),start,span);
            if(a>=scaleX+scaleW || b<=scaleX)continue;
            int lo=Math.max(scaleX,a),hi=Math.min(scaleX+scaleW,Math.max(a+7,b));
            boolean focus=selected==index;
            int channel=item.kind()==Kind.TITLE?UiKit.accent():UiKit.muted();
            if(Boolean.TRUE.equals(item.disabled()))channel=UiKit.border();
            int fill=UiTheme.mix(UiKit.surface(),channel,focus?.44f:.25f);
            UiKit.control(g,lo,yy+1,hi-lo,19,fill);
            if(focus)UiKit.ring(g,lo,yy+1,hi-lo,19,4,UiKit.accent());
            if(item.sound()!=null){
                var audio=StudioTextures.samples(item.sound());
                if(audio!=null)for(int px=lo+font.width(item.sound().name())+14;px<hi-4;px+=3){
                    int sampleTime=start+(int)((long)(px-scaleX)*span/scaleW)-item.start();
                    if(!item.mixer().audible(item.sound(),sampleTime,item.motion()))continue;
                    int amplitude=audio.normalizedPeak((int)item.mixer().sampleTime(sampleTime,item.motion()));
                    UiKit.surface(g,px,yy+10-amplitude,1,1+2*amplitude,UiTheme.mix(fill,UiKit.accent(),.45f));
                }
            }
            if(hi-lo>20){
                String title=item.command()!=null?"/"+item.command().line():item.effect()!=null?Client.text("studio.fx."+item.effect().type()):item.asset()!=null?item.asset().name():item.kind()==Kind.TITLE?item.text():Client.text("studio.fade");
                Ui.text(g,font,UiKit.fit(font,title,hi-lo-14),lo+7,yy+6,UiKit.text(),false);
                if(focus)for(int handle:new int[]{lo+3,hi-4})UiKit.surface(g,handle,yy+6,1,9,UiKit.accent());
            }
            if(item.keys()!=null)for(var key:item.keys()){
                int k=pixel(item.start()+key.ms(),start,span);
                if(k>=lo && k<=hi-3)UiKit.surface(g,k,yy+16,3,3,UiKit.text());
            }
        }
        if(data.markers()!=null)for(int marker:data.markers()){
            int k=pixel(marker,start,span);
            if(k>=scaleX && k<width-8)UiKit.surface(g,k,lanes-7,3,6,UiKit.accent());
        }
        int head=pixel(ms,start,span);
        if(head>=scaleX && head<=width-8){
            UiKit.surface(g,head,lanes-5,1,laneCount*24+3,UiKit.text());
            UiKit.control(g,head-3,lanes-7,7,5,UiKit.text());
        }
    }
}
