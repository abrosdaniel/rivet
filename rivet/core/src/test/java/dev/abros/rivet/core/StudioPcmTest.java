package dev.abros.rivet.core;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static dev.abros.rivet.core.StudioProject.*;

class StudioPcmTest {
    private static byte[] signal(){
        var b=ByteBuffer.allocate(1644).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x46464952).putInt(1636).putInt(0x45564157).putInt(0x20746d66);
        b.putInt(16).putShort((short)1).putShort((short)1).putInt(8000).putInt(16000);
        b.putShort((short)2).putShort((short)16).putInt(0x61746164).putInt(1600);
        for(short i=0;i<800;i++)b.putShort(i);
        return b.array();
    }
    private static StudioAsset asset(byte[] bytes){
        return new StudioAsset("Речь.wav",Hashes.sha256(bytes),bytes.length,0,0,8000);
    }
    @Test void sampleExactLoopAndSeek()throws Exception{
        var bytes=signal();
        var pcm=StudioPcm.decode(asset(bytes),bytes);
        var data=ByteBuffer.allocate(4800).order(ByteOrder.LITTLE_ENDIAN);
        int start=pcm.position(195);
        assertEquals(1520,start);
        assertEquals(start,pcm.read(data,start));
        data.flip();
        for(int i=0;i<2400;i++)assertEquals((i+760)%800,data.getShort());
        assertEquals(100,pcm.duration());
        assertTrue(pcm.peak(99)>790);
    }
    @Test void refuseMismatchedContentAndUnsupportedWav(){
        var source=signal();
        var asset=asset(source);
        for(int at:new int[]{0,4,8,12,16,20,22,24,28,32,34,36,40}){
            var invalid=source.clone();invalid[at]^=1;
            assertThrows(IOException.class,()->StudioPcm.sampleRate(invalid));
        }
        source[100]^=1;
        assertThrows(IOException.class,()->StudioPcm.decode(asset,source));
        assertThrows(IllegalArgumentException.class,()->new Cue(UUID.randomUUID(),Kind.IMAGE,0,200,"",null,null,null,null,null,asset));
    }
    @Test void volumeAndDragPreserveAudio(){
        var audio=asset(signal());
        var clip=new Cue(UUID.randomUUID(),Kind.SOUND,0,2000,"",null,null,null,
            List.of(new Key(0,0,0,Curve.LINEAR),new Key(2000,100,0,Curve.LINEAR)),null,audio);
        var scene=new Scene(UUID.randomUUID(),"A",4000,true,List.of(clip));
        var shifted=StudioTimeline.drag(scene,0,StudioTimeline.Grip.BODY,300,0);
        assertEquals(.5f,shifted.cues().getFirst().opacity(1300));
        assertEquals(audio,shifted.cues().getFirst().sound());
        assertEquals("",shifted.frame(1300).title());
        var p=new StudioProject(UUID.randomUUID(),1,1,UUID.randomUUID(),"Test",List.of(shifted));
        assertEquals(p,StudioProject.decode(p.json()));
    }
}
