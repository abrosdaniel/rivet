package dev.abros.rivet.client;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import org.lwjgl.glfw.GLFW;

/** The native field owns editing. Styled glyph advances drive wrapping, selection and hit testing together. */
final class UiStyledTextBox extends UiMultiLineEditBox {
    private record Row(int start,int end,Component text){}
    private final List<Row> rows=new ArrayList<>();
    private final Font font;
    private final MultilineTextField field;
    private int[] advances={0};
    private boolean selecting;
    private final int line;
    UiStyledTextBox(Font font,int x,int y,int w,int h,Component hint,Component label){
        super(font,x,y,w,h,hint,label);
        this.font=font;
        line=font.lineHeight+3;
        field=((dev.abros.rivet.mixin.MultiLineFieldAccessor)(Object)this).rivet$textField();
        field.setCursorListener(this::reveal);
    }
    void style(IntFunction<Style> at){
        rows.clear();
        var value=getValue();
        advances=new int[value.length()+1];
        int limit=Math.max(1,width-totalInnerPadding()-10);
        int start=0,px=0;
        var text=Component.empty();
        for(int i=0;i<value.length();){
            int next=value.offsetByCodePoints(i,1);
            var glyph=Component.literal(value.substring(i,next)).setStyle(at.apply(i));
            int advance=font.width(glyph);
            boolean newline=value.charAt(i)=='\n';
            if(newline || px>0 && px+advance>limit){
                rows.add(new Row(start,i,text));
                start=newline?next:i;
                px=0;text=Component.empty();
            }
            if(!newline){
                text.append(glyph);
                if(next-i==2)advances[i+1]=px;
                px+=advance;
            }
            advances[next]=px;i=next;
        }
        rows.add(new Row(start,value.length(),text));
        reveal();
    }
    private int row(){
        int index=rows.size()-1;
        while(index>0 && rows.get(index).start()>field.cursor())index--;
        return index;
    }
    private int widthAt(Row r,int index){return index<=r.start()?0:advances[Math.min(index,r.end())];}
    private void reveal(){
        if(rows.isEmpty())return;
        int top=row()*line;
        setScrollAmount(Math.min(top,Math.max(scrollAmount(),top+line+totalInnerPadding()-height)));
    }
    @Override public int getInnerHeight(){return rows==null?0:rows.size()*line;}
    @Override protected boolean scrollbarVisible(){return getInnerHeight()+totalInnerPadding()>height;}
    private void seek(int index,double x,boolean extend){
        var r=rows.get(Math.clamp(index,0,rows.size()-1));
        int pos=r.start();
        while(pos<r.end()){
            int next=getValue().offsetByCodePoints(pos,1);
            if(x<(widthAt(r,pos)+widthAt(r,next))*.5)break;
            pos=next;
        }
        field.setSelecting(extend);field.seekCursor(Whence.ABSOLUTE,pos);field.setSelecting(false);
    }
    private void point(double x,double y,boolean extend){
        seek((int)Math.floor((y-getY()-innerPadding()+scrollAmount())/line),x-getX()-innerPadding(),extend);
    }
    @Override public boolean mouseClicked(double x,double y,int button){
        selecting=active && visible && button==0 && withinContentAreaPoint(x,y);
        if(!selecting)return super.mouseClicked(x,y,button);
        point(x,y,Screen.hasShiftDown());return true;
    }
    @Override public boolean mouseDragged(double x,double y,int button,double dx,double dy){
        if(!selecting || button!=0)return super.mouseDragged(x,y,button,dx,dy);
        point(x,y,true);return true;
    }
    @Override public boolean mouseReleased(double x,double y,int button){
        selecting=false;return super.mouseReleased(x,y,button);
    }
    @Override public boolean keyPressed(int key,int scan,int mods){
        if(!Screen.hasControlDown()){
            int i=row();var r=rows.get(i);
            if(key==GLFW.GLFW_KEY_UP || key==GLFW.GLFW_KEY_DOWN){
                seek(i+(key==GLFW.GLFW_KEY_UP?-1:1),widthAt(r,field.cursor()),Screen.hasShiftDown());return true;
            }
            if(key==GLFW.GLFW_KEY_HOME || key==GLFW.GLFW_KEY_END){
                seek(i,key==GLFW.GLFW_KEY_HOME?0:width,Screen.hasShiftDown());return true;
            }
        }
        return super.keyPressed(key,scan,mods);
    }
    @Override protected void renderContents(GuiGraphics g,int mx,int my,float delta){
        if(getValue().isEmpty()){super.renderContents(g,mx,my,delta);return;}
        var range=field.getSelected();
        int left=getX()+innerPadding(),y=getY()+innerPadding(),current=row();
        for(int i=0;i<rows.size();i++,y+=line){
            if(!withinContentAreaTopBottom(y,y+line))continue;
            var r=rows.get(i);
            int a=widthAt(r,range.beginIndex()),b=widthAt(r,range.endIndex());
            if(b>a)g.fill(left+a,y-1,left+b,y+line-1,0x88000000|(UiKit.accent()&0xffffff));
            g.drawString(font,r.text(),left,y,UiKit.text(),!UiPalette.light());
            if(i==current && isFocused() && net.minecraft.Util.getMillis()/500%2==0){
                int cx=left+widthAt(r,field.cursor());
                g.fill(cx,y-1,cx+1,y+line-1,UiKit.accent());
            }
        }
    }
}
