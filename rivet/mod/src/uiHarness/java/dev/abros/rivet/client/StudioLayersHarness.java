package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import dev.abros.rivet.core.StudioProject.*;
import dev.abros.rivet.core.StudioSequence.*;
import java.util.*;
import net.minecraft.client.Minecraft;

/** A disposable project in the native fixture. No change to a user's project or server. */
final class StudioLayersHarness {
    private static void set(StudioWorkbench editor,String name,Object value)throws ReflectiveOperationException{
        var field=StudioWorkbench.class.getDeclaredField(name);field.setAccessible(true);field.set(editor,value);
    }
    private static void enter(StudioWorkbench bench,int index,String text)throws ReflectiveOperationException{
        var f=StudioWorkbench.class.getDeclaredField("keyInputs");f.setAccessible(true);
        var fields=(Map<?,?>)f.get(bench);
        if(fields.size()<=index)throw new AssertionError("Missing property "+index+" of "+fields.size());
        var field=(net.minecraft.client.gui.components.EditBox)fields.keySet().toArray()[index];
        bench.mouseClicked(field.getX()+3,field.getY()+5,0);
        field.setValue(text);bench.keyPressed(257,0,0);
    }
    private static StudioAsset bundledChime()throws java.io.IOException{
        var data=StudioAsset.load(java.nio.file.Path.of("."),StudioAsset.CHIME);
        var asset=data.asset();
        var ticket=UUID.randomUUID().toString();
        if(!StudioTextures.expect(ticket,List.of(asset),false,ok->{
            if(!ok)throw new AssertionError("Bundled sound decode");
        }).isEmpty())for(int pos=0;pos<data.bytes().length;pos+=StudioAsset.PART){
            var packet=new com.google.gson.JsonObject();
            packet.addProperty("ticket",ticket);packet.addProperty("hash",asset.hash());
            packet.addProperty("part",pos/StudioAsset.PART);
            packet.addProperty("data",Base64.getEncoder().encodeToString(Arrays.copyOfRange(data.bytes(),pos,
                Math.min(pos+StudioAsset.PART,data.bytes().length))));
            StudioTextures.receive(packet);
        }
        return asset;
    }
    static void open(StudioWorkbench bench)throws ReflectiveOperationException,java.io.IOException{
        var mc=Minecraft.getInstance();
        var tracks=new ArrayList<Track>();
        var curve=StudioMotion.Curve.of(StudioMotion.Ease.BOTH);
        var motion=StudioMotion.initial(12000,true).position(0,-18,0).position(5000,0,4).position(12000,17,0)
            .key(null,new StudioMotion.Key(StudioMotion.Channel.SCALE,0,35,curve))
            .key(null,new StudioMotion.Key(StudioMotion.Channel.SCALE,7000,115,curve));
        for(int i=0;i<20;i++){
            int start=i<3?i*800:14000+i*200;
            var type=i==1?StudioEffect.Type.AURORA:StudioEffect.Type.RIFT;
            var fx=new StudioEffect(type,i==0?75:i==1?100:38,null);
            var m=i==0?motion.blend(StudioMotion.Blend.SCREEN):StudioMotion.initial(12000,true)
                .position(0,i==1?0:24,i==1?0:-8).blend(i==1?StudioMotion.Blend.ADD:StudioMotion.Blend.NORMAL);
            var cue=new Cue(UUID.randomUUID(),Kind.EFFECT,start,12000,"",null,null,null,null,null,null,null,null,fx).animate(m);
            tracks.add(new Track(i==0?"Разлом":i==1?"Сияние":"Слой "+(i+1),false,false,List.of(new Clip(cue,null)),
                i==0?0xffb898ff:i==1?0xff59c9d7:0xffe39972,i<3?null:"Финал"));
        }
        var doc=new StudioSequence(2,UUID.randomUUID(),mc.player.getUUID(),0,"Горизонт",30000,false,
            List.of(new Anchor(3000,"Вход",Stop.PASS),new Anchor(8000,"Импульс",Stop.PASS),
                new Anchor(15000,"Финал",Stop.WAIT)),tracks,null);
        var id=tracks.getFirst().clips().getFirst().cue().id();
        var load=StudioWorkbench.class.getDeclaredMethod("load",StudioSequence.class);load.setAccessible(true);
        load.invoke(bench,StudioSequence.decode(doc.link(Set.of(id),0,Part.CLIP,0).json()));
        set(bench,"head",5000);set(bench,"selected",id);set(bench,"inspected",id);set(bench,"section",3);
        set(bench,"channel",StudioMotion.Channel.X);set(bench,"rowSize",24);set(bench,"deckSize",238);
        bench.resize(mc,bench.width,bench.height);
        int y=bench.height-238+88+16;
        int x=bench.pixel(5000);
        bench.mouseClicked(x,y,0);bench.mouseReleased(x,y,0);
        if(bench.position()!=5000)throw new AssertionError("Click moved a key");
        var fields=StudioWorkbench.class.getDeclaredField("keyInputs");fields.setAccessible(true);
        if(((Map<?,?>)fields.get(bench)).size()<2)throw new AssertionError("Expected X and Y in inspector");
        var rows=StudioWorkbench.class.getDeclaredField("rows");rows.setAccessible(true);
        if(rows.getInt(bench)<6)throw new AssertionError("Expanded properties consumed track space");
        bench.mouseClicked(x,y,0);bench.mouseDragged(bench.pixel(8000)+1,y,0,bench.pixel(8000)+1-x,0);
        bench.mouseReleased(bench.pixel(8000)+1,y,0);
        if(bench.position()!=8000 || StudioKeyframe.at(bench.preview().cues().getLast(),8000).motion().size()!=2)
            throw new AssertionError("Grouped properties did not snap to anchor");
        // A world drag while a transition is open must edit the same instant as a typed coordinate.
        var place=StudioWorkbench.class.getDeclaredMethod("placed",StudioEffect.class);place.setAccessible(true);
        var world=(StudioEffect)place.invoke(bench,StudioEffect.DEFAULT);
        var still=StudioMotion.initial(12000,true)
            .key(null,new StudioMotion.Key(StudioMotion.Channel.SCALE,0,100,curve))
            .key(null,new StudioMotion.Key(StudioMotion.Channel.SCALE,5000,100,curve));
        var object=new Cue(id,Kind.EFFECT,0,12000,"",null,null,null,null,null,null,null,null,world).animate(still);
        var test=doc.edit(List.of(new Track("World",false,false,List.of(new Clip(object,null)))),doc.anchors());
        load.invoke(bench,test);
        set(bench,"head",5000);set(bench,"selected",id);set(bench,"inspected",id);set(bench,"section",3);set(bench,"transitionPanel",1);
        bench.resize(mc,bench.width,bench.height);
        int middle=bench.width/2;
        bench.mouseClicked(middle,130,0);bench.mouseDragged(middle+20,130,0,20,0);bench.mouseReleased(middle+20,130,0);
        var moved=bench.preview().cues().getFirst();
        if(!world.anchor().equals(moved.effect().anchor()) || StudioSpatial.center(moved,0).distanceTo(StudioSpatial.center(object,0))>.001
            || StudioSpatial.center(moved,5000).distanceTo(StudioSpatial.center(object,5000))<.01)
            throw new AssertionError("World drag edited the base or missed the selected frame");
        set(bench,"section",3);bench.resize(mc,bench.width,bench.height);
        var input=(net.minecraft.client.gui.components.EditBox)((Map<?,?>)fields.get(bench)).keySet().iterator().next();
        var target=world.anchor().x()+3;
        bench.mouseClicked(input.getX()+3,input.getY()+5,0);
        input.setValue(Double.toString(target));bench.keyPressed(257,0,0);
        var saved=StudioSequence.decode(test.edit(List.of(new Track("World",false,false,List.of(
            new Clip(bench.preview().cues().getFirst(),null)))),test.anchors()).json()).tracks().getFirst().clips().getFirst().cue();
        if(Math.abs(StudioSpatial.center(saved,5000).x-target)>.001 || !saved.effect().anchor().equals(world.anchor())
            || Math.abs(StudioSpatial.center(saved,0).x-world.anchor().x())>.001)
            throw new AssertionError("World inspector did not round-trip the displayed coordinate");
        // A gesture previews immediately, cancels cleanly and commits only once.
        var history=StudioWorkbench.class.getDeclaredField("undo");history.setAccessible(true);
        var undo=(Deque<?>)history.get(bench);int depth=undo.size();
        for(boolean cancel:new boolean[]{true,false}){
            var field=(net.minecraft.client.gui.components.EditBox)((Map<?,?>)fields.get(bench)).keySet().iterator().next();
            int left=field.getX()+4,top=field.getY()+7;
            bench.mouseClicked(left,top,0);
            bench.mouseDragged(left+5,top,0,5,0);
            bench.mouseDragged(left+10,top,0,5,0);
            if(Math.abs(StudioSpatial.center(bench.preview().cues().getFirst(),5000).x-target-1)>.002 || undo.size()!=depth)
                throw new AssertionError("Coordinate preview must not save intermediate values");
            if(cancel)bench.keyPressed(256,0,0);
            bench.mouseReleased(left+10,top,0);
            if(Math.abs(StudioSpatial.center(bench.preview().cues().getFirst(),5000).x-target-(cancel?0:1))>.002 ||
                undo.size()!=depth+(cancel?0:1))throw new AssertionError("Cancel or commit gesture");
        }
        System.out.println("RIVET_KEY_INSPECTOR_OK");
        var fog=StudioStarters.cinema(StudioEffect.Type.FOG);
        load.invoke(bench,doc.edit(List.of(new Track("Fog",false,false,List.of(new Clip(fog,null)))),doc.anchors()));
        set(bench,"selected",fog.id());set(bench,"inspected",fog.id());set(bench,"section",4);
        set(bench,"head",fog.start());bench.resize(mc,bench.width,bench.height);
        enter(bench,1,"22");
        set(bench,"head",fog.start()+500);bench.resize(mc,bench.width,bench.height);
        enter(bench,2,"42");
        var atmosphere=bench.preview().cues().getFirst();
        var fx=atmosphere.effect().binding();
        if(fx.keys().stream().noneMatch(k->k.id().equals("density") && k.ms()==0 && k.value()==22) ||
            fx.keys().stream().noneMatch(k->k.id().equals("wind") && k.ms()==500 && k.value()==42))
            throw new AssertionError("Independent material keys "+fx.keys());
        var sound=StudioStarters.chime(bundledChime());
        load.invoke(bench,doc.edit(List.of(new Track("Sound",false,false,List.of(new Clip(sound,null)))),doc.anchors()));
        set(bench,"selected",sound.id());set(bench,"inspected",sound.id());set(bench,"section",3);
        bench.resize(mc,bench.width,bench.height);enter(bench,0,"40");
        set(bench,"head",500);bench.resize(mc,bench.width,bench.height);enter(bench,1,"150");
        var audio=bench.preview().cues().getFirst();
        if(audio.property(StudioMotion.Channel.GAIN,500)!=40 || audio.property(StudioMotion.Channel.SPEED,500)!=150 ||
            audio.property(StudioMotion.Channel.SPEED,0)!=100)throw new AssertionError("Mixer keys");
        var body=StudioCamera.body();
        var camera=StudioPath.start(mc.level.dimension().location().toString(),0,10000,body);
        load.invoke(bench,doc.withCamera(camera));
        set(bench,"cameraInspector",true);set(bench,"head",2500);bench.resize(mc,bench.width,bench.height);
        enter(bench,6,"90");
        var path=bench.preview().camera();
        if(path.shots().size()!=3 || path.shots().get(1).channels()==null ||
            !path.shots().get(1).channels().keySet().equals(Set.of(StudioPath.Axis.FOV)) ||
            path.sample(2500,30000,body).fov()!=90)throw new AssertionError("Independent FOV");
        clickCamera(bench,6000);
        if(bench.preview().camera().shots().size()!=4)throw new AssertionError("Camera click must insert one key");
        enter(bench,6,"80");
        if(bench.preview().camera().sample(bench.position(),30000,body).fov()!=80)
            throw new AssertionError("Camera inspector did not edit inserted point");
        clickCamera(bench,10000);
        if(bench.monitorPose()==null)throw new AssertionError("Last camera key lost preview");
        System.out.println("RIVET_PROPERTY_ROWS_OK");
        // Keep a world example on the first visible track after the layered opening.
        var firstTrack=tracks.getFirst();
        var example=new Cue(UUID.randomUUID(),Kind.EFFECT,15000,12000,"",null,null,null,null,null,null,null,null,world).animate(saved.motion());
        tracks.set(0,firstTrack.items(List.of(firstTrack.clips().getFirst(),new Clip(example,null))));
        tracks.set(3,new Track("Туман",false,false,List.of(new Clip(atmosphere,null).at(15000,atmosphere.duration(),false))));
        tracks.set(4,new Track("Звук",false,false,List.of(new Clip(audio,null).at(12000,audio.duration(),false))));
        doc=doc.edit(tracks,doc.anchors()).withCamera(path.move(path.clips().getFirst(),12000,doc.length()));
        // Reload the source so visual tests and manual review start with a clean history.
        load.invoke(bench,StudioSequence.decode(doc.link(Set.of(id),0,Part.CLIP,0).json()));
        set(bench,"head",5000);set(bench,"selected",id);set(bench,"inspected",id);set(bench,"section",3);
        set(bench,"channel",StudioMotion.Channel.X);
        bench.resize(mc,bench.width,bench.height);
    }
    static void clickCamera(StudioWorkbench bench,int ms){
        int x=bench.pixel(ms),y=bench.height-238+72;
        bench.mouseClicked(x,y,0);bench.mouseReleased(x,y,0);
        if(Minecraft.getInstance().screen!=bench || bench.flightKey()==null || Math.abs(bench.position()-ms)>500)
            throw new AssertionError("Camera inspector at "+ms+" got "+bench.position());
    }
    static void verify(StudioWorkbench editor)throws ReflectiveOperationException{
        var scene=editor.preview();
        if(scene.layers(5000,0,0).size()!=3 || scene.cues().size()!=21)throw new AssertionError("Layer loss");
        if(!StudioTextures.ready(scene.cues().stream().filter(c->c.sound()!=null).findFirst().orElseThrow().sound()))
            throw new AssertionError("Missing demo sound");
        if(scene.camera().sample(14500,30000,StudioCamera.body()).fov()!=90)
            throw new AssertionError("FOV after saving a camera clip");
        var field=StudioBlend.class.getDeclaredField("layer");field.setAccessible(true);
        if(field.get(null)==null)throw new AssertionError("Missing offscreen composition");
    }
}
