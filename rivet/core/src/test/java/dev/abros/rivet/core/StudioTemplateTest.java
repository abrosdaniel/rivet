package dev.abros.rivet.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class StudioTemplateTest {
    @TempDir Path temp;

    @Test void sequenceWithoutMemberships()throws Exception{
        var doc=StudioSequenceTest.sample();
        var file=StudioTemplate.export(temp,doc);
        var text=Files.readString(file);
        assertFalse(text.contains(doc.owner().toString()));
        assertFalse(text.contains(doc.library().groups().get("Blue").iterator().next().toString()));
        var owner=UUID.randomUUID();
        var restored=StudioTemplate.readSequence(file,owner);
        assertEquals(owner,restored.owner());
        assertNotEquals(doc.id(),restored.id());
        assertEquals(doc.tracks(),restored.tracks());
        assertEquals(doc.anchors(),restored.anchors());
        assertTrue(restored.library().groups().get("Blue").isEmpty());
        assertThrows(IOException.class,()->StudioTemplate.read(file,owner));
        var forged=doc.json();
        for(String key:new String[]{"id","owner","revision"})forged.remove(key);
        Files.writeString(file,forged.toString());
        assertThrows(IOException.class,()->StudioTemplate.readSequence(file,owner));
    }

    @Test void newIdentityEveryTime()throws Exception{
        var data=StudioTest.project().json();
        for(String key:new String[]{"id","owner","revision"})data.remove(key);
        var file=Files.writeString(temp.resolve("show.rivetstudio"),data.toString());
        var owner=UUID.randomUUID();
        var copy=StudioTemplate.read(file,owner);
        assertEquals(owner,copy.owner());
        assertEquals(0,copy.revision());
        assertEquals(2,copy.scenes().size());
        assertNotEquals(copy.id(),StudioTemplate.read(file,owner).id());
    }

    @Test void exportIsPortableAndNeverOverwrites()throws Exception{
        var original=StudioTest.project().version(23);
        var out=StudioTemplate.export(temp,original);
        assertFalse(Files.readString(out).contains(original.owner().toString()));
        assertNotEquals(out,StudioTemplate.export(temp,original));
        var imported=StudioTemplate.read(out,UUID.randomUUID());
        assertEquals(original.scenes(),imported.scenes());
        assertNotEquals(original.owner(),imported.owner());
        assertEquals(0,imported.revision());
        assertThrows(IOException.class,()->StudioTemplate.export(temp,StudioEffectTest.project()));
    }

    @Test void invalidInputs()throws Exception{
        var file=temp.resolve("show.rivetstudio");
        var owner=UUID.randomUUID();
        for(String text:new String[]{"{}","{\"format\":1,\"format\":2}","x".repeat(7401),StudioTest.project().json().toString()}){
            Files.writeString(file,text);
            assertThrows(IOException.class,()->StudioTemplate.read(file,owner));
        }
        var link=temp.resolve("link.rivetstudio");
        try{Files.createSymbolicLink(link,file);}catch(UnsupportedOperationException|IOException inaccessible){return;}
        assertThrows(IOException.class,()->StudioTemplate.read(link,owner));
    }
}
