package dev.abros.rivet.client;

import java.util.function.DoubleConsumer;
import java.util.function.DoubleToIntFunction;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.network.chat.Component;

/** A colour channel with a live gradient and native slider keyboard controls. */
final class UiColorSlider extends AbstractSliderButton {
    private final DoubleToIntFunction gradient;
    private final DoubleConsumer change;
    private final Component label;
    UiColorSlider(int x,int y,int w,Component label,DoubleToIntFunction gradient,DoubleConsumer change){
        super(x,y,w,20,label,0);
        this.label=label;this.gradient=gradient;this.change=change;
    }
    void sync(double v){value=Math.clamp(v,0,1);updateMessage();}
    @Override protected void updateMessage(){
        if(label!=null)setMessage(label.copy().append(" "+Math.round(value*100)+"%"));
    }
    @Override protected void applyValue(){change.accept(value);}
    @Override public void renderWidget(GuiGraphics g,int mx,int my,float dt){
        int left=getX()+4,y=getY()+4,w=getWidth()-8;
        for(int i=0;i<w;i+=2)g.fill(left+i,y,left+Math.min(i+2,w),y+12,0xff000000|gradient.applyAsInt(i/(double)w));
        int p=left+(int)Math.round(w*value);
        g.fill(p-2,y-2,p+2,y+14,0xff101010);
        g.fill(p-1,y-1,p+1,y+13,0xffffffff);
        if(isHoveredOrFocused())UiKit.focus(g,getX(),getY(),getWidth(),getHeight());
    }
}
