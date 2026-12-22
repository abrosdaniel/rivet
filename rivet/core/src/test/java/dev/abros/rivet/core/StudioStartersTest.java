package dev.abros.rivet.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class StudioStartersTest {
    @TempDir Path root;

    @Test void noServerContentRequired()throws Exception{
        var sample=StudioAsset.load(root,StudioAsset.CHIME);
        var decoded=StudioPcm.decode(sample.asset(),sample.bytes());
        assertEquals(2000,decoded.duration());
        assertTrue(decoded.peak(100)>100);
        assertFalse(Files.exists(root.resolve("rivet")));
        assertThrows(IOException.class,()->StudioAsset.load(root,"@other.wav"));
        var media=Files.createDirectories(root.resolve("rivet/studio/media"));
        Files.writeString(media.resolve(StudioAsset.CHIME),"user file");
        assertEquals(sample.asset(),StudioAsset.load(root,StudioAsset.CHIME).asset());
        assertEquals("user file",Files.readString(media.resolve(StudioAsset.CHIME)));
        assertTrue(StudioAsset.catalog(root).isEmpty());
    }

    @Test void editableLayersAndRoundTrip()throws Exception{
        var title=StudioStarters.intro("Aurora");
        var flash=StudioStarters.flash();
        var chime=StudioStarters.chime(StudioAsset.load(root,StudioAsset.CHIME).asset());
        assertNotEquals(title.id(),StudioStarters.intro("Aurora").id());
        assertEquals(0,title.opacity(0));
        assertEquals(1,title.opacity(1100));
        assertEquals(new StudioFade(0xffffff,85,180,620),StudioFade.read(flash));
        assertEquals(.85f,flash.opacity(200),.001f);
        assertEquals(0,flash.opacity(900));
        assertFalse(chime.mixer().repeat());
        assertEquals(1,chime.opacity(0));
        var cues=List.of(title,flash,chime);
        var layers=StudioMaterial.parse(root,StudioMaterial.export("Opening",cues)).layers();
        assertEquals(chime.sound(),layers.getLast().sound());
        assertEquals(title.motion(),layers.getFirst().motion());
        var tracks=layers.stream().map(c->new StudioSequence.Track(c.kind().name(),false,false,
            List.of(new StudioSequence.Clip(c,null)))).toList();
        var project=new StudioSequence(2,UUID.randomUUID(),UUID.randomUUID(),1,"Show",6000,false,List.of(),tracks,null);
        var loaded=StudioSequence.decode(project.storage());
        assertEquals(project,loaded);
        assertEquals(List.of(chime.sound()),StudioAsset.manifest(loaded.playback().scenes()));
    }
}
