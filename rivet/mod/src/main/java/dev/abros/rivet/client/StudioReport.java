package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import java.util.*;

/** One live inspector for the current audience or the editor's project snapshot. */
final class StudioReport extends Screen implements UiParentScreen,RivetUiScreen {
    private static List<String> rows=List.of();
    private static String batch="";
    private static final List<String> staging=new ArrayList<>();
    private final Screen parent;
    private final StudioProject.Scene scene;
    private final int head;
    private UiDialog dialog;
    private int page,perPage,lastSize;
    static String tr(String name){return Client.text("studio."+name);}
    StudioReport(Screen parent,StudioProject.Scene scene,int head){
        super(Client.tr(scene==null?"studio.viewers":"studio.diagnostics"));
        this.parent=parent;this.scene=scene;this.head=head;
    }
    static void viewers(Screen parent){Minecraft.getInstance().setScreen(new StudioReport(parent,null,0));}
    static void clear(){rows=List.of();staging.clear();batch="";}
    static void update(JsonObject packet){
        var key=Json.str(packet,"ticket");
        if(!key.equals(batch) || packet.has("first")){staging.clear();batch=key;}
        for(var e:packet.getAsJsonArray("players")){
            var row=e.getAsJsonObject();
            String state=tr(Json.str(row,"state"));
            if(row.has("progress"))state+=" "+row.get("progress").getAsInt()+"%";
            String sync=row.has("drift")?row.get("drift").getAsInt()+" "+tr("msUnit"):"—";
            staging.add(Json.str(row,"name")+"   ·   "+state+"   ·   "+tr("pingLabel")+" "+row.get("ping").getAsInt()+" "+tr("msUnit")+"   ·   Δ "+sync);
        }
        if(packet.has("last"))rows=List.copyOf(staging);
    }
    private List<String> summary;
    private int revision,quality;
    private List<String> metrics(){
        int lod=StudioMeshes.lodRangeSquared();
        if(summary!=null && revision==StudioMeshes.revision() && quality==lod)return summary;
        quality=lod;
        revision=StudioMeshes.revision();
        var keys=new TreeMap<Integer,long[]>();
        var seen=new HashSet<String>();
        long files=0,bytes=0,objects=0,triangles=0,peak=0,high=0,now=0,current=0;
        boolean missing=false;
        for(var cue:scene.cues()){
            if(Boolean.TRUE.equals(cue.disabled()))continue;
            var file=cue.resource();if(file==null)continue;
            boolean first=seen.add(file.hash());
            if(first)files+=file.size();
            if(!file.model())continue;
            var model=StudioMeshes.model(file);
            if(model==null){missing=true;continue;}
            if(first)bytes+=model.gpuBytes;
            var start=keys.computeIfAbsent(cue.start(),i->new long[2]);
            var end=keys.computeIfAbsent(cue.start()+cue.duration(),i->new long[2]);
            start[0]++;end[0]--;start[1]+=model.triangles;end[1]-=model.triangles;
            if(head>=cue.start() && head<cue.start()+cue.duration()){now++;current+=model.triangles;}
        }
        for(var key:keys.values()){
            objects+=key[0];triangles+=key[1];
            peak=Math.max(peak,objects);high=Math.max(high,triangles);
        }
        var result=new ArrayList<String>();
        result.add(tr("perfMedia")+"   "+seen.size()+"  ·  "+mib(files));
        result.add(tr("perfVram")+"   "+mib(bytes));
        result.add(tr("perfNow")+"   "+now+" / "+current);
        result.add(tr("perfPeak")+"   "+peak+" / "+high);
        result.add(tr("perfQuality")+"   "+(int)Math.sqrt(quality)+" m");
        if(missing)result.add(tr("perfMissing"));
        if(bytes>128*1048576L)result.add(tr("perfMemoryWarning"));
        if(high>500000)result.add(tr("perfWarning"));
        summary=List.copyOf(result);
        return summary;
    }
    private static String mib(long bytes){return String.format(Locale.ROOT,"%.2f MiB",bytes/1048576d);}
    @Override public Screen parentScreen(){return parent;}
    @Override public void onClose(){minecraft.setScreen(parent);}
    @Override public boolean isPauseScreen(){return false;}
    @Override protected void init(){
        dialog=UiDialog.fit(width,height,430,310);
        perPage=Math.max(1,dialog.body().height()/18);
        lastSize=scene==null?rows.size():metrics().size();
        page=Math.clamp(page,0,Math.max(0,lastSize-1)/perPage);
        var b=dialog.footer();
        addRenderableWidget(UiActions.tool(Client.tr("studio.prevAnchor"),UiIcons.PREV,b.x(),b.bottom()-20,()->{page--;rebuildWidgets();})).active=page>0;
        addRenderableWidget(UiActions.tool(Client.tr("studio.next"),UiIcons.NEXT,b.right()-20,b.bottom()-20,()->{page++;rebuildWidgets();})).active=(page+1)*perPage<lastSize;
        UiActions.close(new NativeLayout.Box(b.x()+26,b.bottom()-20,b.width()-52,20),this::addRenderableWidget,this::onClose);
    }
    @Override public void tick(){if(lastSize!=(scene==null?rows.size():metrics().size()))rebuildWidgets();}
    @Override public void renderBackground(GuiGraphics g,int x,int y,float dt){
        var f=dialog.frame();UiDialog.surface(g,f.x(),f.y(),f.width(),f.height());
    }
    @Override public void render(GuiGraphics g,int x,int y,float dt){
        UiDialog.render(parent,this,g,dt,()->{
            super.render(g,x,y,dt);
            var b=dialog.body();
            var lines=scene==null?rows:metrics();
            UiHeading.dialog(g,font,Component.literal(title.getString()+(scene==null?" · "+lines.size():"")),b.x(),dialog.frame().y(),b.width());
            for(int i=0;i<perPage && page*perPage+i<lines.size();i++)
                Ui.text(g,font,UiKit.fit(font,lines.get(page*perPage+i),b.width()),b.x(),b.y()+18*i,UiKit.text(),false);
            if(lines.isEmpty())Ui.text(g,font,tr("preflight"),b.x(),b.y(),UiKit.muted(),false);
        });
    }
}
