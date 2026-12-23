package dev.abros.rivet.core;

import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static dev.abros.rivet.core.StudioProject.*;
import static dev.abros.rivet.core.StudioSequence.*;

class StudioTextTest {
    private static final StudioText.Style RED=new StudioText.Style(0xff0011,true,false,false,false);

    @Test void editsPreserveRangesAndDoNotSplitSurrogatePairs(){
        assertEquals("😀x�",StudioText.cleanInput("😀x\uD83D"));
        var styled=new StudioText("A😀\nСлово",null).paint(1,3,s->RED);
        assertThrows(IllegalArgumentException.class,()->styled.paint(1,2,s->RED));
        var repeated=styled.edited("A😀😀\nСлово",3);
        assertEquals(styled,repeated.edited(styled.text(),1));
        assertTrue(repeated.edited(styled.text(),3).spans().isEmpty());
        assertEquals(List.of(new StudioText.Span(2,4,RED)),styled.edited("AA😀\nСлово",1).spans());
        assertTrue(styled.edited("A\nСлово",1).spans().isEmpty());
        assertThrows(IllegalArgumentException.class,()->new StudioText("ab",List.of(
            new StudioText.Span(0,2,RED),new StudioText.Span(1,2,RED))));
        assertThrows(IllegalArgumentException.class,()->new StudioText("a".repeat(StudioText.LIMIT+1),null));
    }

    @Test void multilineSurvivesReopenDuplicateCutAndExport(@TempDir Path temp)throws Exception{
        var sample=StudioSequenceTest.sample();
        var original=sample.tracks().getFirst().clips().getFirst();
        assertFalse(sample.json().toString().contains("\"styles\""));
        assertEquals(sample,StudioSequence.decode(sample.storage()));
        var words=new StudioText("Сцена\n"+"Я".repeat(200),null).paint(0,5,s->RED)
            .paint(2,3,s->new StudioText.Style(s.color(),s.bold(),true,true,true));
        var base=original.cue().withText(words);
        var cue=base.animate(base.animation().position(0,0,20).position(400,60,-20));
        var changed=new Clip(cue,null);
        var project=sample.edit(List.of(new Track("Text",false,false,List.of(changed))),sample.anchors());
        var decoded=StudioSequence.decode(project.storage());
        assertEquals(project,decoded);
        var frame=decoded.playback().scenes().getFirst().layers(200,0,0).getFirst();
        assertEquals(words.text(),frame.title());
        assertEquals(words.spans(),frame.styles());
        assertEquals(30,frame.pose().x(),.01);
        assertEquals(0,frame.pose().y(),.01);
        assertEquals(words.spans(),changed.at(450,500,true).cue().styles());
        var cut=project.split(0,cue.id(),240);
        assertEquals(project.playback().scenes().getFirst().layers(300,0,0),cut.playback().scenes().getFirst().layers(300,0,0));
        var material=StudioMaterial.parse(temp,StudioMaterial.export("Words",List.of(cue)));
        assertEquals(words.spans(),material.layers().getFirst().styles());
    }

    @Test void updatingPositionPreservesOtherChannelsAndInterpolation(){
        var curve=StudioMotion.Curve.of(StudioMotion.Ease.LINEAR);
        var start=StudioMotion.initial(1000,true)
            .key(null,new StudioMotion.Key(StudioMotion.Channel.X,250,10,curve))
            .key(null,new StudioMotion.Key(StudioMotion.Channel.ANGLE,250,100,curve));
        var next=start.position(250,20,30).position(250,-10,5);
        assertEquals(3,next.keys().size());
        assertEquals(100,next.value(StudioMotion.Channel.ANGLE,250));
        assertEquals(curve,next.keys().getFirst().curve());
        assertEquals(-10,next.value(StudioMotion.Channel.X,250));
        assertEquals(5,next.value(StudioMotion.Channel.Y,250));
        var x=next.keys().stream().filter(k->k.channel()==StudioMotion.Channel.X).findFirst().orElseThrow();
        var moved=next.move(x,550,true);
        assertEquals(2,moved.keys().stream().filter(k->k.ms()==550).count());
        assertEquals(StudioMotion.Channel.ANGLE,moved.keys().getFirst().channel());
        assertEquals(250,moved.keys().getFirst().ms());
        assertEquals(curve,moved.keys().get(1).curve());
        assertEquals(1,next.move(x,550,false).keys().stream().filter(k->k.ms()==550).count());
        var occupied=next.position(550,3,7);
        assertThrows(IllegalArgumentException.class,()->occupied.move(x,550,true));
    }
}
