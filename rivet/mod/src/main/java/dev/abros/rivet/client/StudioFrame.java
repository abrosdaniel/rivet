package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioProject;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

/** Same title layout for the monitor and the audience. No second world render. */
final class StudioFrame {
    private StudioFrame(){}

    static void compose(GuiGraphics g,StudioProject.Scene scene,long ms,int pad,long padTime,long paused,int x,int y,int width,int height){
        if(width<=0 || height<=0)return;
        g.enableScissor(x,y,x+width,y+height);
        try{
            for(var layer:scene.layers(ms,pad,padTime,paused)){
                if(layer.effect()!=null && layer.effect().effect().anchor()!=null)continue;
                var p=layer.pose();
                if(p.scale()==0 || p.width()==0 || p.height()==0)continue;
                if(layer.blend()!=null)UiCanvas.flush(g);
                boolean blend=StudioBlend.begin(g,layer.blend());
                g.pose().pushPose();
                try{
                    if(p!=dev.abros.rivet.core.StudioMotion.Pose.STILL){
                        float cx=x+width*.5f,cy=y+height*.5f;
                        g.pose().translate(cx+width*p.x()/100,cy-height*p.y()/100,0);
                        g.pose().mulPose(com.mojang.math.Axis.ZP.rotationDegrees((float)p.angle()));
                        g.pose().scale((float)(p.scale()*p.width()),(float)(p.scale()*p.height()),1);
                        g.pose().translate(-cx,-cy,0);
                    }
                    draw(g,layer,x,y,width,height);
                    UiCanvas.flush(g);g.flush();
                }finally{g.pose().popPose();if(blend)StudioBlend.finish(g,layer.blend());}
            }
        }finally{g.disableScissor();}
    }

    static net.minecraft.network.chat.Style style(dev.abros.rivet.core.StudioText.Style s){
        var style=net.minecraft.network.chat.Style.EMPTY.withBold(s.bold()).withItalic(s.italic())
            .withUnderlined(s.underline()).withStrikethrough(s.strike());
        return s.color()==null?style:style.withColor(s.color());
    }
    static Component title(dev.abros.rivet.core.StudioText value){
        var result=Component.empty();
        int start=0;
        for(var span:value.spans()){
            if(start<span.from())result.append(Component.literal(value.text().substring(start,span.from())));
            var s=span.style();
            var style=style(s);
            result.append(Component.literal(value.text().substring(span.from(),span.to())).setStyle(style));
            start=span.to();
        }
        if(start<value.text().length())result.append(Component.literal(value.text().substring(start)));
        return result;
    }

    static void draw(GuiGraphics g,StudioProject.Frame frame,int x,int y,int width,int height){
        if(width<=0 || height<=0)return;
        if(frame.image()!=null)StudioTextures.draw(g,frame.image(),frame.imageOpacity(),x,y,width,height);
        for(var sample:frame.effects()){
            if(sample.effect().anchor()==null)StudioEffects.draw(g,sample,x,y,width,height);
        }
        if(frame.fade()>0)g.fill(x,y,x+width,y+height,Math.round(frame.fade()*255)<<24|frame.background());
        var font=UiFont.get();
        if(!frame.caption().isEmpty()){
            var subtitles=font.split(Component.literal(frame.caption()),width-24);
            int count=Math.min(3,subtitles.size());
            int top=y+height-10-count*(font.lineHeight+3);
            for(int i=0;i<count && top>=y+3;i++){
                var line=subtitles.get(i);
                int ink=font.width(line),left=x+(width-ink)/2;
                g.fill(left-4,top-2,left+ink+4,top+font.lineHeight+1,0xb0000000);
                UiCanvas.text(g,font,line,left,top,0xffffffff,true);
                top+=font.lineHeight+3;
            }
        }
        if(frame.opacity()<=.02f)return;

        var layout=layout(new dev.abros.rivet.core.StudioText(frame.title(),frame.styles()),width,height);
        float scale=layout.scale();
        int lineHeight=layout.lineHeight(),count=layout.lines().size();
        var lines=layout.lines();
        int ink=Math.round(frame.opacity()*255)<<24|frame.ink();
        int top=-(count*lineHeight)/2+1;
        g.pose().pushPose();
        try{
            g.pose().translate(x+width/2f,y+height/2f,0);
            g.pose().scale(scale,scale,1);
            for(int i=0;i<count;i++){
                var line=lines.get(i);
                UiCanvas.text(g,font,line,-font.width(line)/2,top+i*lineHeight,ink,true);
            }
        }finally{
            g.pose().popPose();
        }
    }

    record Layout(java.util.List<net.minecraft.util.FormattedCharSequence> lines,float scale,int lineHeight,int widest){
        int height(){return (int)Math.ceil(lines.size()*lineHeight*(double)scale);}
        int width(){return (int)Math.ceil(widest*(double)scale);}
    }
    static Layout layout(dev.abros.rivet.core.StudioText value,int width,int height){
        var font=UiFont.get();
        var title=title(value);
        int scale=width>=290?2:1;
        int lineHeight=font.lineHeight+3;
        var lines=font.split(title,Math.max(1,width/scale-12));
        if(scale==2 && (lines.size()>3 || lines.size()*lineHeight*scale>height-8)){
            scale=1;
            lines=font.split(title,Math.max(1,width-12));
        }
        // Fit all lines before applying the author's scale, rotation and position.
        int widest=0;
        for(var line:lines)widest=Math.max(widest,font.width(line));
        float fit=Math.min(scale,Math.min(Math.max(1,height-Math.min(60,height/10))/(lineHeight*(float)Math.max(1,lines.size())),
            Math.max(1,width-6)/(float)Math.max(1,widest)));
        return new Layout(lines,fit,lineHeight,widest);
    }

    static StudioOverlayBox bounds(StudioProject.Cue cue,long time,StudioMonitor.Area area,int width,int height){
        var pose=cue.poseAt(time);
        if(cue.image()!=null){
            var image=cue.image();
            double scale=Math.min((double)width/image.width(),(double)height/image.height());
            return StudioOverlayBox.fit(area,width,height,Math.max(1,(int)(image.width()*scale)),
                Math.max(1,(int)(image.height()*scale)),pose);
        }
        if(cue.effect()!=null){
            if(cue.effect().type().screenOnly()){
                float scale=cue.effect().size()/100f;
                return StudioOverlayBox.fit(area,width,height,Math.round(width*scale),Math.round(height*scale),pose);
            }
            var def=StudioSkyShader.definition(cue.effect());
            if(def!=null && dev.abros.rivet.core.StudioPackage.atlas(def)){
                float ratio=(float)(def.width()/def.height());
                int w=Math.round(Math.min(width,height*ratio)*cue.effect().size()/100f);
                return StudioOverlayBox.fit(area,width,height,w,Math.round(w/ratio),pose);
            }
            int diameter=Math.round(Math.min(width,height)*cue.effect().size()/100f);
            return StudioOverlayBox.fit(area,width,height,diameter,diameter,pose);
        }
        var layout=layout(new dev.abros.rivet.core.StudioText(cue.text(),cue.styles()),width,height);
        return StudioOverlayBox.fit(area,width,height,layout.width(),layout.height(),pose);
    }
}
