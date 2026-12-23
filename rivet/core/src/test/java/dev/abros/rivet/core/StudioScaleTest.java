package dev.abros.rivet.core;

import java.util.*;
import java.util.stream.IntStream;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class StudioScaleTest {
    static StudioSequence big(){
        var shots=IntStream.range(0,2048).mapToObj(i->new StudioPath.Shot(UUID.randomUUID(),i*100,
            new StudioPath.Pose(i,90,8,0,0,0,70))).toList();
        var camera=new StudioPath("minecraft:overworld",shots,0);
        var tracks=IntStream.range(0,48).mapToObj(i->new StudioSequence.Track("Layer "+i,false,false,
            IntStream.range(0,10).mapToObj(j->new StudioSequence.Clip(new StudioProject.Cue(
                UUID.randomUUID(),StudioProject.Kind.TITLE,j*50,40,"З".repeat(513)),null)).toList())).toList();
        var anchors=IntStream.range(1,151).mapToObj(i->new StudioSequence.Anchor(i*1000,"A",StudioSequence.Stop.PASS)).toList();
        return new StudioSequence(2,UUID.randomUUID(),UUID.randomUUID(),0,"Big",7200000,false,anchors,tracks,camera);
    }

    @Test void longShowAndColdRestore(@TempDir Path home)throws Exception{
        var seq=big();
        var decoded=StudioSequence.decode(seq.storage());
        assertEquals(seq,decoded);
        var imported=StudioTemplate.readSequence(StudioTemplate.export(home,seq),seq.owner());
        assertEquals(seq.camera(),imported.camera());
        assertEquals(seq.tracks(),imported.tracks());
        assertEquals(1,seq.tracks().getFirst().visible(212,224).size());
        var cam=seq.camera();
        assertEquals(2,cam.visible(cam.at(20,seq.length()),1900,2000).size());
        for(int viewer=0;viewer<200;viewer++)for(int i=0;i<2047;i++)
            assertEquals(i+.5,cam.sample(i*100+50,seq.length(),cam.shots().getFirst().pose()).x(),.001);
    }

    @Test void multipartAndDamage()throws Exception{
        var seq=big();
        String text=seq.storage().toString();
        var blocks=StudioTransfer.split(text);
        assertTrue(blocks.size()>1);
        var stream=new StudioTransfer();
        for(int i=0;i<blocks.size();i++){
            boolean last=i+1==blocks.size();
            var result=stream.accept(i,last,blocks.get(i));
            if(last)assertEquals(seq,StudioSequence.decode(Json.parse(result)));else assertNull(result);
        }
        assertThrows(java.io.IOException.class,()->new StudioTransfer().accept(1,true,blocks.getFirst()));
        assertThrows(java.io.IOException.class,()->new StudioTransfer().accept(0,true,blocks.getFirst()));
        assertThrows(java.io.IOException.class,()->new StudioTransfer().accept(0,true,new byte[StudioTransfer.PART+1]));
    }
}
