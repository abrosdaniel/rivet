package dev.abros.rivet.client;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import java.util.function.Consumer;
/** Shared field initialization; the containing form owns state, validation and submission. */
final class UiFields {
 static UiStyledTextBox styled(Font font,int x,int y,int w,int h,Component hint,Component label){
  return new UiStyledTextBox(font,x,y,w,h,hint,label);
 }
 static UiColorSlider colorSlider(int x,int y,int w,Component label,java.util.function.DoubleToIntFunction gradient,java.util.function.DoubleConsumer change){
  return new UiColorSlider(x,y,w,label,gradient,change);
 }
 private static final java.util.Map<net.minecraft.client.gui.components.AbstractWidget,String> issues=new java.util.WeakHashMap<>();
 static void issue(net.minecraft.client.gui.components.AbstractWidget widget,String message){if(message==null||message.isBlank()){issues.remove(widget);widget.setTooltip(null);}else{issues.put(widget,message);widget.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(widget.getMessage().getString()+": "+message)));}}
 static int outline(net.minecraft.client.gui.components.AbstractWidget widget){return issues.containsKey(widget)?UiPalette.color(0xFFEF7777):widget.isFocused()?UiKit.accent():UiTheme.mix(UiKit.border(),UiKit.muted(),UiTheme.hover(widget)*.35f);}
 static UiEditBox text(Font font,int x,int y,int width,int height,String label,String hint,int limit,String value,Consumer<String> changed){
  var input=new UiEditBox(font,x,y,width,height,Component.literal(label));input.setHint(Component.literal(hint));input.setMaxLength(limit);input.setValue(value);input.setResponder(changed);return input;
 }
 static UiMultiLineEditBox multiline(Font font,int x,int y,int width,int height,String label,String hint,int limit,String value,Consumer<String> changed){
  var input=new UiMultiLineEditBox(font,x,y,width,height,Component.literal(hint),Component.literal(label));input.setCharacterLimit(limit);input.setValue(value);input.setValueListener(changed);return input;
 }
 static UiEditBox text(Font font,int x,int y,int width,int height,Component label){return new UiEditBox(font,x,y,width,height,label);}
 static UiMultiLineEditBox multiline(Font font,int x,int y,int width,int height,Component hint,Component label){return new UiMultiLineEditBox(font,x,y,width,height,hint,label);}
 static PasswordBox password(Font font,int x,int y,int width,Component label,Consumer<net.minecraft.client.gui.components.AbstractWidget> add){var field=new PasswordBox(font,x,y,Math.max(1,width-26),label);add.accept(field);add.accept(new PasswordVisibilityButton(x+width-22,y,field));return field;}
 /** Normalized native slider. Preview updates the adjacent field, commit runs once per drag. */
 static net.minecraft.client.gui.components.AbstractSliderButton slider(int x,int y,int width,Component label,double initial,
     java.util.function.DoubleConsumer preview,Runnable commit){
  return new net.minecraft.client.gui.components.AbstractSliderButton(x,y,width,UiKit.CONTROL_HEIGHT,label,Math.clamp(initial,0,1)){
   @Override public void renderWidget(net.minecraft.client.gui.GuiGraphics g,int mx,int my,float delta){
    int left=getX()+4,cy=getY()+9,length=getWidth()-8,filled=(int)Math.round(length*value);
    UiKit.control(g,left,cy,length,3,UiKit.border());
    if(filled>0)UiKit.control(g,left,cy,filled,3,active?UiKit.accent():UiKit.muted());
    UiKit.control(g,left+filled-3,cy-4,6,11,!active?UiKit.muted():isHoveredOrFocused()?UiKit.text():UiKit.accent());
   }
   @Override protected void updateMessage(){}
   @Override protected void applyValue(){preview.accept(value);}
   @Override public void onRelease(double mx,double my){super.onRelease(mx,my);commit.run();}
   @Override public boolean keyPressed(int key,int scan,int mods){
    double before=value;
    boolean handled=super.keyPressed(key,scan,mods);
    if(before!=value)commit.run();
    return handled;
   }
  };
 }
 private UiFields(){}
}
