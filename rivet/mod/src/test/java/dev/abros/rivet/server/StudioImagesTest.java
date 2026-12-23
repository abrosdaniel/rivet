package dev.abros.rivet.server;

import dev.abros.rivet.core.*;
import java.util.*;
import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioImagesTest {
    @Test void manifestIsAlwaysAnArrayAndOnlyMissingPartsAreSent(){
        var data=new byte[StudioAsset.PART*2+9];
        new Random(9).nextBytes(data);
        var image=new StudioAsset("signal.png",Hashes.sha256(data),data.length,100,100);
        var transfer=new StudioImages(Map.of(image,StudioImages.encode(data)));
        var manifest=Json.GSON.toJsonTree(transfer.manifest());
        assertTrue(manifest.isJsonArray());
        assertEquals(image,Json.GSON.fromJson(manifest.getAsJsonArray().get(0),StudioAsset.class));
        assertFalse(transfer.blocks(Set.of()).hasNext());
        var parts=transfer.blocks(Set.of(image.hash()));
        var out=new ByteArrayOutputStream();
        int expected=0;
        while(parts.hasNext()){
            var block=parts.next();
            assertEquals(expected++,block.index());
            assertEquals(image.hash(),block.hash());
            assertTrue(block.data().length()<30000);
            out.writeBytes(Base64.getDecoder().decode(block.data()));
        }
        assertEquals(3,expected);
        assertArrayEquals(data,out.toByteArray());
    }
}
