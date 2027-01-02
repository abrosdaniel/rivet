package dev.abros.rivet.core;

import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static dev.abros.rivet.core.StudioSequence.*;
import static dev.abros.rivet.core.StudioProject.*;

class StudioSequenceTest {
    private static final UUID member=UUID.randomUUID();
    static StudioSequence sample(){
        return new StudioSequence(2,UUID.randomUUID(),UUID.randomUUID(),0,"Montage",5000,true,List.of(
            new Anchor(500,"Pass",Stop.PASS),new Anchor(1000,"Intro",Stop.DEFAULT),new Anchor(3000,"End",Stop.WAIT)),
            List.of(new Track("A",false,false,List.of(new Clip(new Cue(UUID.randomUUID(),Kind.TITLE,0,500,"a"),null),
                new Clip(new Cue(UUID.randomUUID(),Kind.FADE,500,500,""),"Blue"))),
                new Track("B",false,false,List.of())),null,new Organization(Map.of("Blue",Set.of(member)),Map.of()));
    }
    @Test void trackOrderIsStableAndOverlappingTitlesSurvive(){
        var seq=sample();
        var upper=seq.tracks().getFirst();
        var lower=new Track("B",false,false,List.of(new Clip(new Cue(UUID.randomUUID(),Kind.TITLE,0,500,"b"),null)));
        var both=seq.edit(List.of(upper,lower),seq.anchors());
        var scene=both.playback().scenes().getFirst();
        assertEquals(List.of("b","a"),scene.layers(250,0,0).stream().map(Frame::title).toList());
        var moved=StudioSequence.decode(both.moveTrack(0,1).json());
        assertEquals("b",moved.playback().scenes().getFirst().frame(250).title());
        assertEquals(List.of(upper),moved.removeTrack(0).tracks());
        assertTrue(moved.removeTrack(0).removeTrack(0).tracks().getFirst().clips().isEmpty());
        var locked=seq.edit(List.of(new Track("lock",true,false,List.of()),lower),seq.anchors());
        assertThrows(IllegalArgumentException.class,()->locked.moveTrack(0,1));
        assertThrows(IllegalArgumentException.class,()->locked.removeTrack(0));
    }
    @Test void independentViewNeverGrantsOperator(){
        var author=UUID.randomUUID();
        var cast=new StudioCast(author,Map.of(member,Set.of(StudioCast.Role.PARTICIPANT)),
            Map.of(member,Set.of(StudioCast.Option.FREE,StudioCast.Option.CLEAR_SCREEN)));
        var fade=sample().tracks().getFirst().clips().getLast().cue();
        assertFalse(cast.includes(member,fade));
        assertTrue(cast.includes(author,fade));
        assertTrue(cast.controlsBody(member));
        assertFalse(cast.controlsBody(author));
        assertFalse(cast.assignments().get(member).contains(StudioCast.Role.OPERATOR));
        assertThrows(IllegalArgumentException.class,()->new StudioCast(author,Map.of(),cast.options()));
    }
    @Test void cinemaMaterialsAndTrimmedHandlesSurviveReload(){
        int count=0;
        for(var type:StudioEffect.Type.values())if(type.screenOnly()){
            count++;
            var original=StudioStarters.cinema(type);
            assertEquals(100,original.effect().size());
            assertThrows(IllegalArgumentException.class,()->new StudioEffect(type,100,new StudioPoint("minecraft:overworld",0,70,0)));
            var left=new Clip(original,null).resize(300,original.duration()-300,true);
            var shortCue=left.resize(300,100,false).cue();
            assertEquals(300,shortCue.sourceOffset());
            assertEquals(100,shortCue.transitions().in().ms()+shortCue.transitions().out().ms());
            var edge=new StudioMotion.Edge(StudioMotion.Style.GROW,60,StudioMotion.Curve.of(StudioMotion.Ease.LINEAR));
            var changed=shortCue.withTransition(true,edge).withTransition(false,edge);
            var data=sample().edit(List.of(new Track("A",false,false,List.of(new Clip(changed,null)))),List.of());
            var saved=StudioSequence.decode(data.json()).tracks().getFirst().clips().getFirst().cue();
            assertEquals(60,saved.transitions().in().ms());
            assertEquals(40,saved.transitions().out().ms());
            assertEquals(0,saved.opacity(300));
            assertEquals(1,saved.opacity(360));
            assertEquals(.5,saved.poseAt(380).scale(),1e-5);
            assertEquals(380,saved.sourceTime(380));
            var frame=new Scene(UUID.randomUUID(),"Preview",1000,false,List.of(saved)).frame(350);
            assertEquals(.5f,frame.effect().progress());
            assertEquals(350,frame.effect().elapsed());
        }
        assertEquals(45,count);
    }
    @Test void animatedSpeedDoesNotRestartAtTheZeroKey(){
        var speed=StudioOptics.spec(StudioEffect.Type.SNOW).definition().parameters().stream()
            .filter(p->p.id().equals("speed")).findFirst().orElseThrow();
        var linear=StudioMotion.Curve.of(StudioMotion.Ease.LINEAR);
        var binding=new StudioBinding(null,Map.of(),List.of(
            new StudioBinding.Key("speed",1000,0,linear),new StudioBinding.Key("speed",0,2,linear)));
        var stepped=new StudioBinding(null,Map.of(),List.of(
            new StudioBinding.Key("speed",1000,1,linear),
            new StudioBinding.Key("intensity",500,75,linear),
            new StudioBinding.Key("speed",200,2,StudioMotion.Curve.of(StudioMotion.Ease.STEP))));
        assertEquals(2000,stepped.traveled(speed,1000),1e-6);
        assertEquals(2100,stepped.traveled(speed,1100),1e-6);
        assertEquals(750,binding.traveled(speed,500),1e-6);
        assertEquals(1000,binding.traveled(speed,2000),1e-6);
    }
    @Test void presetLayersAndAllScreenControlsRoundTrip(){
        var ids=new HashSet<Integer>();
        for(var type:StudioEffect.Type.values())if(type.screenOnly()){
            var spec=StudioOptics.spec(type);
            assertTrue(ids.add(spec.code()));
            var keys=new ArrayList<StudioBinding.Key>();
            for(var p:spec.definition().parameters()){
                keys.add(new StudioBinding.Key(p.id(),0,p.min(),StudioMotion.Curve.of(StudioMotion.Ease.LINEAR)));
                keys.add(new StudioBinding.Key(p.id(),500,p.max(),StudioMotion.Curve.of(StudioMotion.Ease.BOTH)));
            }
            var fx=new StudioEffect(type,100,null).bind(new StudioBinding(null,Map.of(),keys));
            assertEquals(fx,Json.GSON.fromJson(Json.GSON.toJsonTree(fx),StudioEffect.class));
            assertThrows(IllegalArgumentException.class,()->fx.bind(new StudioBinding(null,Map.of("unknown",1d),List.of())));
            assertThrows(IllegalArgumentException.class,()->fx.bind(new StudioBinding(null,Map.of("intensity",101d),List.of())));
        }
        for(var name:StudioStarters.PRESETS){
            var layers=StudioStarters.preset(name);
            var project=new StudioSequence(2,UUID.randomUUID(),member,0,"Demo",10000,false,List.of(),
                layers.stream().map(q->new Track("Layer",false,false,List.of(new Clip(q,null)))).toList(),null,null);
            assertEquals(project,StudioSequence.decode(project.json()));
            assertFalse(project.playback().hasCommands());
            assertNotEquals(layers.getFirst().id(),StudioStarters.preset(name).getFirst().id());
        }
    }
    @Test void fadeControlsAndCustomCurves(){
        for(int in:List.of(0,200,500))for(int out:List.of(0,200,500)){
            var fade=new StudioFade(0x123456,80,in,out);
            var cue=new Cue(UUID.randomUUID(),Kind.FADE,0,1000,"",null,null,null,fade.keys(1000));
            assertEquals(fade,StudioFade.read(cue));
            assertEquals(.8f,cue.opacity(500));
            assertEquals(in==0?.8f:0f,cue.opacity(0));
        }
        var custom=new Cue(UUID.randomUUID(),Kind.FADE,0,1000,"",null,null,null,List.of(new Key(0,60,0,Curve.STEP)));
        assertNull(StudioFade.read(custom));
        assertThrows(IllegalArgumentException.class,()->new StudioFade(0,90,600,500).keys(1000));
    }
    @Test void resizeTransitionOnBothSidesAndReopenOldSlices(){
        var fade=new StudioFade(0xffcc00,80,600,300);
        var q=new Cue(UUID.randomUUID(),Kind.FADE,500,1000,"",null,null,null,fade.keys(1000));
        var seq=sample().edit(List.of(new Track("A",false,false,List.of(new Clip(q,"Blue")))),List.of());
        for(int start:List.of(500,1050)){
            var moved=StudioSequence.decode(seq.move(q.id(),0,start,450,false).json());
            var clip=moved.tracks().getFirst().clips().getFirst();
            assertEquals("Blue",clip.audience());
            assertEquals(q.id(),clip.cue().id());
            assertEquals(new StudioFade(0xffcc00,80,300,150),StudioFade.read(clip.cue()));
            assertEquals(.8f,clip.cue().opacity(start+300));
            assertEquals(clip,new Clip(q,"Blue").resize(start,450,false));
            assertNotNull(StudioFade.read(clip.resize(start,1,false).cue()));
        }
        var cut=StudioSequence.decode(seq.split(0,q.id(),950).json());
        for(var clip:cut.tracks().getFirst().clips()){
            assertNotNull(StudioFade.read(clip.cue()));
            assertEquals(q.opacity(clip.cue().start()),clip.cue().opacity(clip.cue().start()));
        }
        var implicit=sample().tracks().getFirst().clips().getLast();
        assertNotNull(StudioFade.read(implicit.resize(500,100,false).cue()));
    }
    @Test void numericResizePreservesMotionBeyondTrimAndAllowsExtension(){
        var q=new Cue(UUID.randomUUID(),Kind.TITLE,0,1000,"Title");
        var motion=q.animation().position(950,1,1);
        var clip=new Clip(q.animate(motion),null);
        var trimmed=clip.resize(200,300,true);
        assertEquals(200,trimmed.cue().sourceOffset());
        var moved=trimmed.resize(0,200,false);
        assertEquals(200,moved.cue().sourceOffset());
        assertEquals(motion,moved.resize(0,1500,false).cue().animation());
        assertEquals(clip,trimmed.resize(0,1000,true));
    }
    @Test void suggestionsAcceptServerCommands(){
        assertTrue(StudioCommand.allowedPrefix("trigger "));
        assertEquals("give @a minecraft:apple",StudioCommand.parse("/give @a minecraft:apple").line());
        assertFalse(StudioCommand.allowedPrefix("say hello\nstop"));
        assertTrue(StudioCommand.allowedPrefix("give @participants "));
        assertTrue(StudioCommand.allowedPrefix("op "));
        assertTrue(StudioCommand.allowedPrefix("execute run "));
        assertTrue(StudioCommand.allowedPrefix("give @a "));
    }
    @Test void projectFoldersAndGroupsSurviveEdits(){
        var seq=sample();
        var library=new Organization(seq.library().groups(),Map.of("Intro",List.of(),"Intro/Space",List.of("fx.RIFT")));
        var saved=seq.organize(library).relocateAnchor(1,1500).version(9);
        assertEquals(library,StudioSequence.decode(saved.json()).library());
        assertFalse(saved.playback().json().toString().contains(member.toString()));
        assertThrows(IllegalArgumentException.class,()->new Organization(Map.of(),Map.of("Missing/Child",List.of())));
        assertThrows(IllegalArgumentException.class,()->seq.organize(new Organization(Map.of(),Map.of())));
    }
    @Test void dragAcrossAnchors(){
        var initial=sample();
        assertSame(initial,initial.relocateAnchor(1,500));
        assertSame(initial,initial.relocateAnchor(1,0));
        assertSame(initial,initial.relocateAnchor(1,initial.length()));
        var moved=initial.relocateAnchor(2,250);
        assertEquals(new Anchor(250,"End",Stop.WAIT),moved.anchors().getFirst());
        assertEquals(250,moved.next(0,true));
        assertEquals(initial.tracks(),moved.tracks());
        assertEquals(initial,moved.relocateAnchor(0,3000));
    }
    @Test void cutsPreserveMotionAndColorCurves(){
        var seq=sample();
        var cue=new Cue(UUID.randomUUID(),Kind.EFFECT,200,4000,"",null,null,null,List.of(
            new Key(0,0,0xffffff,Curve.SMOOTH),new Key(3500,100,0x0055ff,Curve.LINEAR)));
        var source=seq.edit(List.of(new Track("FX",false,false,List.of(new Clip(cue,"Blue")))),seq.anchors());
        var split=StudioSequence.decode(source.split(0,cue.id(),1510).json());
        var right=split.tracks().getFirst().clips().getLast();
        assertEquals(1310,right.cue().sourceOffset());
        assertEquals("Blue",right.audience());
        var cut=split.split(0,right.cue().id(),3250);
        var before=source.playback().scenes().getFirst();var after=cut.playback().scenes().getFirst();
        for(int ms:new int[]{0,201,550,1509,1510,1511,2240,3249,3250,4100,4200})
            assertEquals(before.frame(ms),after.frame(ms));
        assertEquals(50,source.split(0,cue.id(),250).tracks().getFirst().clips().getFirst().cue().duration());
        assertThrows(IllegalArgumentException.class,()->source.split(0,cue.id(),cue.start()));
        var command=Cue.action(0,1000,StudioCommand.parse("time set day"));
        var actions=seq.edit(List.of(new Track("Action",false,false,List.of(new Clip(command,null)))),List.of());
        assertThrows(IllegalArgumentException.class,()->actions.split(0,command.id(),500));
    }
    @Test void snapBothEdgesAndTrimAudio(){
        var seq=sample();
        var cue=seq.tracks().getFirst().clips().getFirst().cue();
        assertEquals(new Snap(2500,3000),seq.snap(cue,StudioTimeline.Grip.BODY,2493,1350,10));
        assertEquals(new Snap(2493,-1),seq.snap(cue,StudioTimeline.Grip.BODY,2493,1350,0));
        assertEquals(new Snap(200,200),seq.snap(cue,StudioTimeline.Grip.START,195,200,10));
        var sound=new StudioAsset("Tone.wav","0".repeat(64),32044,0,0,16000);
        var audio=new Cue(UUID.randomUUID(),Kind.SOUND,0,1000,"",null,null,null,null,null,sound);
        var source=seq.edit(List.of(new Track("Audio",false,false,List.of(new Clip(audio,null)))),List.of());
        var part=source.move(audio.id(),0,300,700,false);
        var shifted=part.move(audio.id(),0,1000,700,false);
        var result=shifted.tracks().getFirst().clips().getFirst().cue();
        assertEquals(350,result.sourceTime(1050));
        assertEquals(audio.opacity(350),result.opacity(1050));
        var split=shifted.split(0,result.id(),1200);
        assertEquals(500,split.tracks().getFirst().clips().getLast().cue().sourceTime(1200));
    }
    @Test void sharedClockAndOverrides(){
        var seq=sample().version(1);
        assertEquals(seq,StudioSequence.decode(seq.json()));
        var run=new StudioRun(seq,0,100);
        var s=run.snapshot(2500);
        assertEquals(1000,s.position());
        assertEquals(StudioRun.Phase.PAUSED,s.phase());
        run.control(s.run(),0,"previous",2600);
        assertEquals(500,run.snapshot(3000).position());
        run.control(s.run(),0,"next",3100);
        run.control(s.run(),0,"resume",3200);
        assertEquals(3000,run.snapshot(6000).position());
        var json=seq.json();json.addProperty("anchored",false);
        assertEquals(3000,StudioSequence.decode(json).next(0,true));
    }
    @Test void editingAndAudience(){
        var seq=sample().version(1);
        var cue=seq.tracks().getFirst().clips().getLast().cue();
        assertFalse(seq.visible(cue.id(),UUID.randomUUID()));
        assertTrue(seq.visible(cue.id(),member));
        assertThrows(IllegalArgumentException.class,()->seq.move(cue.id(),0,1,500,false));
        var moved=seq.move(cue.id(),1,300,500,false).version(2);
        assertEquals(1,moved.tracks().getFirst().clips().size());
        var run=new StudioRun(seq,0,0);
        assertThrows(IllegalStateException.class,()->run.update(moved,30));
        run.advance(1000);run.update(moved,1100);
        assertEquals(1000,run.snapshot(1500).position());
        assertEquals(2,run.snapshot(1600).revision());
        assertThrows(IllegalStateException.class,()->run.update(seq,1700));
    }
    @Test void noReplayWhenSeeking(){
        var seq=sample();
        var action=Cue.action(500,100,StudioCommand.parse("/time set night"));
        var run=new StudioRun(seq.edit(List.of(new Track("Actions",false,false,List.of(new Clip(action,null)))),seq.anchors()).version(1),0,0);
        run.arm();
        var first=run.snapshot(1600);
        assertEquals(action.id(),run.pollAction().clip());
        run.control(first.run(),0,"previous",1700);
        run.control(first.run(),0,"previous",1800);
        run.control(first.run(),0,"resume",1900);
        run.advance(3000);
        assertNull(run.pollAction());
        for(String raw:List.of("mymod:scene run @a","give @s minecraft:stone","give @a[tag=x] minecraft:stone","trigger test","/execute as @a run say hi")){
            var console=StudioCommand.parse(raw);
            assertEquals(raw.replaceFirst("^/",""),console.line());
        }
        assertEquals("weather rain",StudioCommand.parse("/weather rain").line());
        for(String invalid:List.of("","/","//bad","time set night\nstop","mod\rtest","mod\u2028next"))
            assertThrows(IllegalArgumentException.class,()->StudioCommand.parse(invalid));
    }
    @Test void dataOnly(@TempDir Path root)throws Exception{
        assertTrue(StudioMaterial.files(root).isEmpty());
        var dir=root.resolve("rivet/studio/materials");
        Files.writeString(dir.resolve("One.json"),"""
            {"name":"One","layers":[{"kind":"TITLE","duration":500,"text":"Hello"}]}
            """);
        assertEquals("Hello",StudioMaterial.read(root,"One.json").layers().getFirst().text());
        var source=StudioMaterial.source(dir.resolve("One.json"));
        StudioMaterial.install(root,"Copy.json",source,false);
        assertThrows(FileAlreadyExistsException.class,()->StudioMaterial.install(root,"Copy.json",source,false));
        assertEquals(source,StudioMaterial.source(dir.resolve("Copy.json")));
        var command=Json.parse("""
            {"name":"Time","layers":[{"kind":"COMMAND","duration":100,"command":{"line":"time set day"}}]}
            """);
        assertThrows(SecurityException.class,()->StudioMaterial.install(root,"Time.json",command,false));
        assertFalse(Files.exists(dir.resolve("Time.json")));
        assertThrows(java.io.IOException.class,()->StudioMaterial.read(root,"../One.json"));
        Files.writeString(dir.resolve("Two.json"),"""
            {"name":"Two","layers":[{"kind":"TITLE","duration":500,"text":"Hi","script":"x"}]}
            """);
        assertThrows(java.io.IOException.class,()->StudioMaterial.read(root,"Two.json"));
        assertThrows(IllegalArgumentException.class,()->new StudioEffect.Point(Double.NaN,0));
    }

    @Test void cameraPathUsesTimedKeys(){
        var pose=new StudioPath.Pose(1,2,3,179,4,0,70);
        var path=StudioPath.start("minecraft:overworld",100,5000,pose);
        assertEquals(pose,path.shots().getLast().pose());
        var mid=new StudioPath.Shot(UUID.randomUUID(),2100,new StudioPath.Pose(5,2,3,-179,4,0,70));
        var keyed=path.update(mid);
        assertEquals(3,keyed.shots().size());
        assertEquals(180,keyed.sample(1100,5000,pose).yaw(),.001);
        assertEquals(3,keyed.sample(1100,5000,pose).x(),.001);
        assertThrows(IllegalArgumentException.class,()->keyed.update(new StudioPath.Shot(mid.id(),100,pose)));
        assertEquals(2500,keyed.update(new StudioPath.Shot(mid.id(),2500,pose)).shots().get(1).ms());
    }
    @Test void cameraOnWireAndDisk(@TempDir Path home)throws Exception{
        var seq=sample();
        var pose=new StudioPath.Pose(1.25,69.1,-13,137.1337f,-8.12345f,0,70);
        var path=new StudioPath("minecraft:overworld",List.of(new StudioPath.Shot(UUID.randomUUID(),0,pose),
            new StudioPath.Shot(UUID.randomUUID(),4500,pose)),500);
        var doc=new StudioSequence(2,seq.id(),seq.owner(),0,seq.name(),5000,true,seq.anchors(),seq.tracks(),path,seq.organization());
        assertEquals(doc,StudioSequence.decode(Json.parse(doc.storage().toString())));
        assertEquals(doc.playback(),StudioProject.decode(Json.parse(doc.playback().json().toString())));
        var drafts=new StudioDrafts(home,"alpha",doc.owner());
        drafts.remember(doc.id(),Set.of(member));
        assertEquals(Set.of(member),drafts.audience(doc.id()));
        assertTrue(new StudioDrafts(home,"beta",doc.owner()).audience(doc.id()).isEmpty());
        drafts.write(doc);
        assertEquals(List.of(doc),drafts.list());
        assertTrue(new StudioDrafts(home,"beta",doc.owner()).list().isEmpty());
        assertTrue(new StudioDrafts(home,"alpha",UUID.randomUUID()).list().isEmpty());
        drafts.write(doc.version(1));
        assertEquals(List.of(doc.version(1)),drafts.list());
        drafts.remove(doc.id());
        assertTrue(drafts.list().isEmpty());
        var imported=StudioTemplate.readSequence(StudioTemplate.export(home,doc),doc.owner());
        assertEquals(path,imported.camera());
        assertTrue(imported.library().groups().get("Blue").isEmpty());
        var invalid=Json.parse(doc.json().toString());
        invalid.addProperty("unknown",1);
        assertThrows(IllegalArgumentException.class,()->StudioSequence.decode(invalid));
    }

    @Test void linkedAnchorMovesAtomicallyAfterReload(){
        var seq=sample();
        var c=seq.tracks().getFirst().clips().getFirst();
        var ids=Set.of(c.cue().id());
        var linked=StudioSequence.decode(seq.link(ids,2,Part.CLIP,0).json());
        assertSame(linked,linked.relocateAnchor(2,3100),"occupied lane");
        var free=linked.move(c.cue().id(),1,2000,500,false);
        var moved=free.relocateAnchor(2,3411);
        assertEquals(2411,moved.tracks().get(1).clips().getFirst().cue().start());
        assertEquals(free,moved.relocateAnchor(2,3000));
        assertTrue(moved.removeTrack(1).anchors().getLast().attached().isEmpty());
        for(var part:List.of(Part.START,Part.END)){
            var edge=free.link(ids,2,part,0).relocateAnchor(2,3100).tracks().get(1).clips().getFirst().cue();
            assertEquals(part==Part.START?2100:2000,edge.start());
            assertEquals(part==Part.START?400:600,edge.duration());
        }
    }
    @Test void snapUsesSourceOffsetsAndAnchorPriority(){
        var seq=sample();
        var q=new Cue(UUID.randomUUID(),Kind.TITLE,1200,1700,"Test");
        q=q.animate(q.animation().position(650,3,7).position(1000,1,2));
        var track=new Track("Title",false,false,List.of(new Clip(q,null)));
        var cut=seq.edit(List.of(track),seq.anchors()).split(0,q.id(),1700);
        var right=cut.tracks().getFirst().clips().getLast().cue();
        var stops=new StudioSnap(cut,Set.of(),2996,-1,50);
        assertEquals(new Snap(1850,1850),stops.resolve(1846,8,0));
        assertEquals(new Snap(3000,3000),stops.resolve(2996,8,0));
        assertEquals(new Snap(2996,-1),stops.resolve(2996,-1,0));
        var linked=cut.link(Set.of(right.id()),2,Part.KEY,650);
        var moved=linked.relocateAnchor(2,3100);
        assertEquals(750,moved.tracks().getFirst().clips().getLast().cue().motion().keys().getFirst().ms());
        assertEquals(linked,moved.relocateAnchor(2,3000));
    }
    @Test void insertAndOverwritePreserveSource(){
        var seq=sample();
        var item=new Clip(new Cue(UUID.randomUUID(),Kind.TITLE,120,100,"Title"),null);
        for(var mode:List.of(EditMode.INSERT,EditMode.OVERWRITE)){
            var updated=StudioSequence.decode(seq.place(0,item,mode,false).json());
            var clips=updated.tracks().getFirst().clips();
            assertEquals(4,clips.size());
            assertEquals(120,clips.getFirst().cue().duration());
            assertEquals(220,clips.get(2).cue().start());
            assertEquals(mode==EditMode.INSERT?120:220,clips.get(2).cue().sourceOffset());
            assertEquals(mode==EditMode.INSERT?600:500,clips.getLast().cue().start());
        }
        assertThrows(IllegalArgumentException.class,()->seq.place(0,item,EditMode.NORMAL,false));
    }
    @Test void twentyLayersKeepIndependentClocksAndBlend(){
        var tracks=new ArrayList<Track>();
        for(int i=0;i<20;i++){
            var q=new Cue(UUID.randomUUID(),Kind.EFFECT,i*10,3200,"");
            var mode=StudioMotion.Blend.values()[i%5];
            q=q.animate(q.animation().blend(mode).position(0,i,i));
            tracks.add(new Track("FX "+i,false,false,List.of(new Clip(q,null))));
        }
        var original=sample().edit(tracks,List.of());
        var doc=StudioSequence.decode(original.json());
        var scene=doc.playback().scenes().getFirst();
        assertEquals(20,scene.frame(1000).effects().size());
        var layers=scene.layers(1000,0,0);
        assertEquals(20,layers.size());
        for(int i=0;i<20;i++){
            var layer=layers.get(19-i);
            assertEquals(1000-10*i,layer.effect().elapsed());
            assertEquals(i,layer.pose().x());
            assertEquals(tracks.get(i).clips().getFirst().cue().motion().blend(),layer.blend());
        }
        assertEquals(21,doc.duplicateTrack(0,"Copy").playback().scenes().getFirst().layers(1000,0,0).size());
        assertEquals(19,doc.moveTrack(19,0).playback().scenes().getFirst().layers(1000,0,0).getLast().pose().x());
    }

    @Test void crossfadeAndTrackMetadataSurviveEdits(){
        var a=new Cue(UUID.randomUUID(),Kind.EFFECT,200,1000,"");
        var b=new Cue(UUID.randomUUID(),Kind.EFFECT,800,1300,"");
        var doc=sample().edit(List.of(new Track("A",false,false,List.of(new Clip(a,null)),0xffaa44bb,"FX"),
            new Track("B",false,false,List.of(new Clip(b,null)))),List.of());
        var ids=Set.of(a.id(),b.id());
        var group=UUID.randomUUID();
        var updated=StudioSequence.decode(doc.group(ids,group).transition(ids).json());
        var layers=updated.playback().scenes().getFirst().layers(1000,0,0);
        assertEquals(2,layers.size());
        for(var layer:layers)assertEquals(.5,layer.effect().strength(),.001);
        var moved=updated.batch(ids,400,0,false,false);
        assertEquals("FX",moved.tracks().getFirst().folder());
        assertEquals(0xffaa44bb,moved.tracks().getFirst().color());
        assertTrue(moved.playback().scenes().getFirst().cues().stream().allMatch(q->group.equals(q.group())));
    }
}
