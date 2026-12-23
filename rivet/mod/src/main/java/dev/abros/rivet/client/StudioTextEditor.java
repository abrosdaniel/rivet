package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioText;
import dev.abros.rivet.core.StudioText.Style;
import dev.abros.rivet.mixin.StudioTextSelection;
import java.util.function.*;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class StudioTextEditor extends Screen implements UiParentScreen,RivetUiScreen {
    private final StudioWorkbench parent;
    private final Predicate<StudioText> commit;
    private StudioText draft;
    private UiDialog dialog;
    private UiStyledTextBox input;
    private EditBox rgb;
    private String error="";
    private final UiColorSlider[] sliders=new UiColorSlider[3];
    private final float[] hsv={0,0,1};
    private int paletteY,selectionStart=-1,selectionEnd=-1;
    private final Button[] toggles=new Button[4];
    private StudioText displayed;
    private void updateToggles(){
        int a=model().hasSelection()?selectionStart:0,b=model().hasSelection()?selectionEnd:draft.text().length();
        UiActions.quiet(toggles[0],draft.all(a,b,Style::bold));
        UiActions.quiet(toggles[1],draft.all(a,b,Style::italic));
        UiActions.quiet(toggles[2],draft.all(a,b,Style::underline));
        UiActions.quiet(toggles[3],draft.all(a,b,Style::strike));
        displayed=draft;
    }
    private Style styleAt(int index){
        for(var span:draft.spans())if(span.from()<=index && index<span.to())return span.style();
        return Style.DEFAULT;
    }
    private void refreshText(){
        input.style(i->StudioFrame.style(styleAt(i)));
    }
    private void syncColor(int color){
        java.awt.Color.RGBtoHSB(color>>16&255,color>>8&255,color&255,hsv);
        for(int i=0;i<3;i++)sliders[i].sync(hsv[i]);
        rgb.setValue(String.format("#%06X",color));
    }
    private int gradient(int index,double v){
        return java.awt.Color.HSBtoRGB(index==0?(float)v:hsv[0],index==0?1:index==1?(float)v:hsv[1],
            index==0?1:index==1?Math.max(.25f,hsv[2]):(float)v)&0xffffff;
    }
    private void slide(int index,double value){
        hsv[index]=(float)value;
        if(index==0 && hsv[1]==0){hsv[1]=1;sliders[1].sync(1);}
        if(index!=2 && hsv[2]==0){hsv[2]=1;sliders[2].sync(1);}
        int color=java.awt.Color.HSBtoRGB(hsv[0],hsv[1],hsv[2])&0xffffff;
        rgb.setValue(String.format("#%06X",color));
        paintColor(color);
    }
    private void paintColor(int color){
        format(v->s->new Style(color,s.bold(),s.italic(),s.underline(),s.strike()),s->false);
    }

    StudioTextEditor(StudioWorkbench parent,StudioText draft,Predicate<StudioText> commit){
        super(Client.tr("studio.editText"));
        this.parent=parent;this.draft=draft;this.commit=commit;
    }
    public Screen parentScreen(){return parent;}
    @Override public boolean isPauseScreen(){return false;}
    @Override public void onClose(){minecraft.setScreen(parent);}
    private MultilineTextField model(){return ((StudioTextSelection)(Object)input).rivet$textField();}
    private Button action(int x,int y,int w,String key,String label,Runnable apply){
        var b=addRenderableWidget(UiActions.button(Component.literal(label),UiActions.Tone.NORMAL,"",unused->apply.run())
            .bounds(x,y,w,20).build());
        b.setTooltip(Tooltip.create(Client.tr("studio."+key)));
        return b;
    }
    private void format(Function<Boolean,UnaryOperator<Style>> change,Predicate<Style> matches){
        var range=model().getSelected();
        int a=model().hasSelection()?range.beginIndex():0;
        int b=model().hasSelection()?range.endIndex():draft.text().length();
        // Vanilla cursor movement can stop between the two UTF-16 units of a glyph.
        String text=draft.text();
        if(a>0 && a<text.length() && Character.isSurrogatePair(text.charAt(a-1),text.charAt(a)))a--;
        if(b>0 && b<text.length() && Character.isSurrogatePair(text.charAt(b-1),text.charAt(b)))b++;
        draft=draft.paint(a,b,change.apply(!draft.all(a,b,matches)));
        refreshText();
        error="";
    }
    private void color(){
        String value=rgb.getValue().strip();
        if(!value.matches("#?[0-9a-fA-F]{6}")){error="textRGB";return;}
        int color=Integer.parseInt(value.replace("#",""),16);
        syncColor(color);paintColor(color);
    }
    private void save(){
        if(draft.text().isBlank()){error="emptyText";return;}
        if(!commit.test(draft)){error="projectTooLarge";return;}
        onClose();
    }
    @Override protected void init(){
        dialog=UiDialog.fit(width,height,416,336);
        var body=dialog.body();
        int x=body.x(),y=body.y(),w=body.width();
        int h=Math.max(26,body.height()-104);
        var previous=input==null?null:input.editingState();
        input=addRenderableWidget(UiFields.styled(font,x,y,w,h,Client.tr("studio.text"),title));
        input.setCharacterLimit(StudioText.LIMIT);
        input.setValue(draft.text());refreshText();
        if(previous!=null)input.restoreEditing(previous);
        input.setValueListener(value->{draft=draft.edited(StudioText.cleanInput(value),model().cursor());refreshText();error="";});
        setInitialFocus(input);
        y+=h+15;
        toggles[0]=action(x,y,21,"textBold","B",()->format(v->s->new Style(s.color(),v,s.italic(),s.underline(),s.strike()),Style::bold));
        toggles[1]=action(x+23,y,21,"textItalic","I",()->format(v->s->new Style(s.color(),s.bold(),v,s.underline(),s.strike()),Style::italic));
        toggles[2]=action(x+46,y,21,"textUnderline","U",()->format(v->s->new Style(s.color(),s.bold(),s.italic(),v,s.strike()),Style::underline));
        toggles[3]=action(x+69,y,21,"textStrike","S",()->format(v->s->new Style(s.color(),s.bold(),s.italic(),s.underline(),v),Style::strike));
        int size=Math.min(80,Math.max(58,w-194));
        rgb=addRenderableWidget(UiFields.text(font,x+94,y,size,20,Client.text("studio.color"),"#RRGGBB",7,
            rgb==null?"FFFFFF":rgb.getValue(),s->error=""));
        int rest=(w-100-size)/2;
        action(x+96+size,y,rest,"color",Client.text("studio.color"),this::color);
        action(x+98+size+rest,y,rest,"textReset",Client.text("studio.textReset"),()->{format(v->s->Style.DEFAULT,s->false);syncColor(0xffffff);});
        paletteY=y+23;
        String[] channels={"hue","saturation","brightness"};
        for(int i=0;i<3;i++){
            int index=i;
            var label=Client.tr("studio."+channels[i]);
            sliders[i]=addRenderableWidget(UiFields.colorSlider(x+84,paletteY+21*i,w-112,label,
                v->gradient(index,v),v->slide(index,v)));
            sliders[i].setTooltip(Tooltip.create(label));
            sliders[i].sync(hsv[i]);
        }
        selectionStart=-1;
        var foot=dialog.footer();
        UiActions.row(new dev.abros.rivet.core.NativeLayout.Box(foot.x(),foot.bottom()-20,foot.width(),20),this::addRenderableWidget,
            UiActions.primary(Client.text("studio.acceptEdit"),this::save,true),
            UiActions.action(Client.text("cancel"),this::onClose,true));
    }
    @Override public void renderBackground(GuiGraphics g,int mx,int my,float delta){
        var f=dialog.frame();
        UiDialog.surface(g,f.x(),f.y(),f.width(),f.height());
    }
    @Override public void render(GuiGraphics g,int mx,int my,float delta){
        UiDialog.render(parent,this,g,delta,()->{
            super.render(g,mx,my,delta);
            var h=dialog.header();
            UiHeading.dialog(g,font,title,h.x(),dialog.frame().y(),h.width());
            var footer=dialog.footer();
            var range=model().getSelected();
            if(range.beginIndex()!=selectionStart || range.endIndex()!=selectionEnd){
                selectionStart=range.beginIndex();selectionEnd=range.endIndex();
                var ink=styleAt(Math.min(selectionStart,draft.text().length()-1)).color();
                syncColor(ink==null?0xffffff:ink);
                displayed=null;
            }
            if(displayed!=draft)updateToggles();
            String[] channels={"hue","saturation","brightness"};
            for(int i=0;i<3;i++)g.drawString(font,Client.tr("studio."+channels[i]),h.x(),paletteY+21*i+6,UiKit.text(),false);
            g.fill(h.right()-22,paletteY+4,h.right(),paletteY+58,java.awt.Color.HSBtoRGB(hsv[0],hsv[1],hsv[2]));
            String hint=error.isEmpty()?(model().hasSelection()?"textRange":"textAll"):error;
            g.drawString(font,Client.tr("studio."+hint),h.x(),footer.y()+5,UiKit.text(),false);
        });
    }
}
