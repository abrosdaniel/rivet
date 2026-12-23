package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.*;
import java.util.*;
import java.util.function.BiConsumer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;

/** Build a reusable shape with the same renderer and file format as server compositions. */
final class StudioDrawing extends Screen implements UiParentScreen,RivetUiScreen {
    private final StudioWorkbench parent;
    private final BiConsumer<String,JsonObject> save;
    private final List<StudioEffect.Point> points=new ArrayList<>();
    private UiDialog dialog;
    private EditBox name;
    private int x,y,side,copies=6,speed=15,weight=15,color=0xffac57;
    private boolean invalid;
    StudioDrawing(StudioWorkbench parent,BiConsumer<String,JsonObject> save){
        super(Client.tr("studio.makeShape"));this.parent=parent;this.save=save;
        star();
    }
    private void star(){
        points.clear();points.add(new StudioEffect.Point(0,0));points.add(new StudioEffect.Point(.9,0));
        points.add(new StudioEffect.Point(.3,.2));
    }
    public Screen parentScreen(){return parent;}
    @Override public boolean isPauseScreen(){return false;}
    @Override public void onClose(){minecraft.setScreen(parent);}
    private String tr(String key){return Client.text("studio."+key);}
    private void control(int x,int y,int w,String label,Runnable action){
        addRenderableWidget(UiActions.button(net.minecraft.network.chat.Component.literal(label),UiActions.Tone.NORMAL,"",b->{
            action.run();rebuildWidgets();
        }).bounds(x,y,w,20).build());
    }
    @Override protected void init(){
        dialog=UiDialog.fit(width,height,426,326);
        var body=dialog.body();
        x=body.x();y=body.y()+25;
        side=Math.max(24,Math.min(body.width()/2,body.height()-45));
        name=addRenderableWidget(UiFields.text(font,x,body.y(),body.width(),20,tr("compositionName"),tr("compositionName"),41,
            name==null?"":name.getValue(),s->invalid=false));
        int left=x+side+6,w=body.width()-side-6;
        boolean compact=body.height()<151;
        int row=compact?Math.max(20,Math.min(25,(body.height()-25)/3)):Math.min(25,(body.height()-25)/6);
        if(compact)w=w/2-2;
        int second=compact?left+w+4:left,base=compact?y:y+3*row;
        control(left,y,w,tr("shapeCopies")+" "+copies,()->copies=copies%12+1);
        control(left,y+row,w,tr("shapeSpeed")+" "+speed+"°",()->speed=speed>=90?-90:speed+15);
        control(left,y+2*row,w,tr("shapeWidth")+" "+weight,()->weight=weight>=60?5:weight+5);
        control(second,base,w,tr("color"),()->color=switch(color){
            case 0xffac57 -> 0xb086ff;case 0xb086ff -> 0x66eeff;case 0x66eeff -> 0xffffff;default -> 0xffac57;});
        control(second,base+row,w,tr("shapeStar"),this::star);
        control(second,base+2*row,w,tr("shapeClear"),()->{points.clear();copies=1;speed=0;});
        var f=dialog.footer();
        UiActions.row(new NativeLayout.Box(f.x(),f.bottom()-20,f.width(),20),this::addRenderableWidget,
            UiActions.primary(tr("saveComposition"),this::publish,true),UiActions.action(Client.text("cancel"),this::onClose,true));
    }
    private StudioEffect effect(){
        return new StudioEffect(StudioEffect.Type.PULSE,100,null,null,null,new StudioEffect.Shape(points,copies,speed,weight*.001));
    }
    private void publish(){
        String value=name.getValue().strip();
        if(points.size()<2 || !value.matches("[\\p{L}0-9_-][\\p{L}0-9 _-]{0,40}")){invalid=true;return;}
        var key=new StudioProject.Key(0,100,color,StudioProject.Curve.LINEAR);
        var cue=new StudioProject.Cue(UUID.randomUUID(),StudioProject.Kind.EFFECT,0,8000,"",null,null,null,List.of(key),null,null,null,null,effect());
        var data=StudioMaterial.export(value,List.of(cue));
        onClose();save.accept(value,data);
    }
    @Override public boolean mouseClicked(double mx,double my,int key){
        if(mx>=x && mx<x+side && my>=y && my<y+side){
            if(key==1 && !points.isEmpty())points.removeLast();
            if(key==0 && points.size()<32)points.add(new StudioEffect.Point(2*(mx-x)/side-1,2*(my-y)/side-1));
            invalid=false;return true;
        }
        return super.mouseClicked(mx,my,key);
    }
    @Override public void renderBackground(GuiGraphics g,int mx,int my,float delta){
        var f=dialog.frame();UiDialog.surface(g,f.x(),f.y(),f.width(),f.height());
    }
    @Override public void render(GuiGraphics g,int mx,int my,float delta){
        UiDialog.render(parent,this,g,delta,()->{
            super.render(g,mx,my,delta);
            var h=dialog.header();
            UiHeading.dialog(g,font,title,h.x(),dialog.frame().y(),h.width());
            UiKit.rounded(g,x,y,side,side,3,UiKit.surface(UiKit.Surface.INPUT));
            UiCanvas.flush(g);
            if(points.size()>1)StudioEffects.draw(g,new StudioEffect.Sample(effect(),(int)(ClientStudio.now()%24000),1,color),x,y,side,side);
            for(var p:points){
                int a=x+(int)((p.x()+1)*side/2),b=y+(int)((p.y()+1)*side/2);
                g.fill(a-1,b-1,a+2,b+2,UiKit.text());
            }
            var f=dialog.footer();
            String hint=invalid?tr("shapeInvalid"):points.size()+"/32 · "+tr("shapeHint");
            g.drawString(font,UiKit.fit(font,hint,f.width()),f.x(),f.y()+4,UiKit.muted());
        });
    }
}
