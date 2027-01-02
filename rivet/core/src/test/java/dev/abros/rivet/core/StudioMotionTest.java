package dev.abros.rivet.core;

import static org.junit.jupiter.api.Assertions.*;
import static dev.abros.rivet.core.StudioMotion.*;
import static dev.abros.rivet.core.StudioSequence.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class StudioMotionTest {
    private static final Curve LINEAR=Curve.of(Ease.LINEAR);
    private static StudioMotion animation(){
        return new StudioMotion(new Edge(Style.GROW,200,LINEAR),new Edge(Style.SPIN,200,LINEAR),Pause.LOOP,
            List.of(new Key(Channel.ANGLE,0,0,LINEAR),new Key(Channel.ANGLE,1000,90,LINEAR)));
    }
    private static StudioProject.Cue cue(){
        return new StudioProject.Cue(UUID.randomUUID(),StudioProject.Kind.TITLE,0,1000,"a").animate(animation());
    }
    static StudioSequence fullTimeline(){
        var v=StudioSequenceTest.sample();
        var tracks=new ArrayList<Track>();
        for(int i=0;i<16;i++)tracks.add(new Track("Track "+i,false,false,List.of(new Clip(cue(),null))));
        return v.edit(tracks,List.of());
    }
    @Test void boundedStorageRejectsDamagedAndOversizedData()throws Exception{
        var v=fullTimeline();
        var packed=v.storage();
        assertTrue(packed.has("zlib"));
        assertTrue(packed.toString().length()<=7400);
        assertEquals(v,StudioSequence.decode(packed));
        var small=StudioSequenceTest.sample();
        assertEquals(small.json(),small.storage());
        packed.addProperty("zlib","abcd");
        assertThrows(IllegalArgumentException.class,()->StudioSequence.decode(packed));
        var bytes=new java.io.ByteArrayOutputStream();
        try(var out=new java.util.zip.DeflaterOutputStream(bytes)){
            out.write(small.json().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.write(" ".repeat(StudioSequence.DOCUMENT_BYTES+1).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        packed.addProperty("zlib",Base64.getEncoder().encodeToString(bytes.toByteArray()));
        assertThrows(IllegalArgumentException.class,()->StudioSequence.decode(packed));
    }
    @Test void cutUsesSourceTimeAndCurveSurvivesPersistence(){
        var v=StudioSequenceTest.sample();
        var c=cue();
        var doc=v.edit(List.of(new Track("a",false,false,List.of(new Clip(c,null)))),List.of());
        var split=StudioSequence.decode(doc.split(0,c.id(),100).json());
        var scene=split.playback().scenes().getFirst();
        assertEquals(.5f,scene.frame(100).opacity());
        assertEquals(.5,scene.layers(100,0,0).getFirst().pose().scale());
        assertEquals(45,scene.layers(500,0,0).getFirst().pose().angle());
        assertEquals(171,scene.layers(900,0,0).getFirst().pose().angle());
        assertEquals(0,scene.frame(1000).opacity());
    }
    @Test void curveAndKeyValidation(){
        for(var e:Ease.values()){
            assertEquals(0,Curve.of(e).at(0));
            assertEquals(1,Curve.of(e).at(1));
        }
        assertTrue(Curve.of(Ease.OUT).at(.5)>.5);
        assertTrue(Curve.of(Ease.IN).at(.5)<.5);
        assertThrows(IllegalArgumentException.class,()->new Curve(Ease.CUSTOM,-.1,0,0,0));
        assertThrows(IllegalArgumentException.class,()->animation().key(null,new Key(Channel.ANGLE,0,3,LINEAR)));
        assertThrows(IllegalArgumentException.class,()->animation().validate(900));
        assertThrows(IllegalArgumentException.class,()->new Key(Channel.SCALE,10,Double.NaN,LINEAR));
    }
    @Test void nestedMaterialRoundTrip(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root)throws Exception{
        var data=StudioMaterial.export("Item",List.of(cue()));
        StudioMaterial.install(root,"Item.json",data,false);
        var parent=com.google.gson.JsonParser.parseString(
            "{'name':'Parent','layers':[{'material':'Item.json','start':120},{'material':'Item.json','start':400}]}"
        ).getAsJsonObject();
        var layers=StudioMaterial.parse(root,parent).layers();
        assertEquals(2,layers.size());
        assertEquals(120,layers.getFirst().start());
        assertEquals(400,layers.getLast().start());
        assertNotEquals(layers.getFirst().id(),layers.getLast().id());
        assertEquals(animation(),layers.getFirst().motion());
        java.nio.file.Files.writeString(root.resolve("rivet/studio/materials/Item.json"),parent.toString());
        assertThrows(java.io.IOException.class,()->StudioMaterial.parse(root,parent));
    }
    @Test void multiMovePreservesOffsetsAndRejectsPartialEdits(){
        var v=StudioSequenceTest.sample();
        var clips=v.tracks().getFirst().clips();
        var ids=Set.of(clips.getFirst().cue().id(),clips.getLast().cue().id());
        var moved=v.batch(ids,300,1,false,false);
        assertEquals(300,moved.tracks().getLast().clips().getFirst().cue().start());
        assertEquals(800,moved.tracks().getLast().clips().getLast().cue().start());
        assertThrows(IllegalArgumentException.class,()->v.batch(ids,4500,1,false,false));
        assertEquals(4,v.batch(ids,0,1,true,false).playback().scenes().getFirst().cues().size());
        assertEquals(2,v.tracks().getFirst().clips().size());
    }
    @Test void timerJumpsAndRetargets(){
        var original=StudioSequenceTest.sample();
        var doc=original.edit(original.tracks(),List.of(
            new Anchor(100,"A",Stop.PASS,new Gate(Condition.TIMER,500,null,null,800)),
            new Anchor(800,"B",Stop.PASS))).relocateAnchor(1,900).version(1);
        var run=new StudioRun(doc,0,0);
        assertEquals(100,run.snapshot(100).position());
        assertEquals(499,run.snapshot(599).paused());
        assertEquals(900,run.snapshot(600).position());
        assertEquals(1000,run.snapshot(700).position());
        assertEquals(100,cue().clock(800,0,300));
        assertEquals(1100,cue().clock(1100,0,300));
    }
    @Test void padStartsAtZeroAndAdvancesOnPause(){
        var orig=StudioSequenceTest.sample();
        var pad=new StudioProject.Cue(UUID.randomUUID(),StudioProject.Kind.TITLE,500,700,"a",null,null,null,null,2,null);
        var doc=orig.edit(List.of(new Track("x",false,false,List.of(new Clip(pad,null)))),List.of()).version(1);
        var run=new StudioRun(doc,0,0);
        var token=run.snapshot(100).run();
        run.control(token,0,"pause",100);
        run.trigger(token,0,0,2,500);
        var s=run.snapshot(800);
        assertEquals(100,s.position());
        assertEquals("a",s.scene().frame(s.position(),s.pad(),s.padTime()).title());
        assertEquals("",s.scene().frame(s.position()).title());
    }
    @Test void mixerUsesSourceTimeAndIntegratesSpeedForSeek(){
        var mix=new StudioMix(64,false,true,"",null,new StudioMix.Playback(80,30,40));
        var m=StudioMotion.initial(5000,true)
            .key(null,new StudioMotion.Key(Channel.SPEED,2000,200,Curve.of(Ease.STEP)))
            .key(null,new StudioMotion.Key(Channel.SPEED,0,100,LINEAR))
            .key(null,new StudioMotion.Key(Channel.SPEED,3000,50,LINEAR))
            .key(null,new StudioMotion.Key(Channel.GAIN,500,40,LINEAR))
            .key(null,new StudioMotion.Key(Channel.GAIN,1500,100,LINEAR));
        assertEquals(64,mix.value(Channel.GAIN,null,1000));
        assertEquals(70,mix.value(Channel.GAIN,m,1000));
        assertEquals(30,mix.value(Channel.RADIUS,m,1000));
        assertEquals(40,mix.value(Channel.DUCK,m,1000));
        assertEquals(1250,mix.sampleTime(1000,m));
        assertEquals(3000,mix.sampleTime(2000,m));
        assertEquals(5500,mix.sampleTime(4000,m));
        assertThrows(IllegalArgumentException.class,()->new StudioMotion.Key(Channel.SPEED,0,0,LINEAR));
    }
}
