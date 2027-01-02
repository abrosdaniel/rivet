package dev.abros.rivet.core;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class StudioPackageTest {
    @TempDir Path root;

    @Test void builtinSourcesUseSameCompiler()throws Exception{
        for(String id:List.of("rift","aurora","pulse")){
            var pack=StudioPackage.bundled(id);
            assertEquals(id,pack.definition().id());
            assertTrue(pack.unused().isEmpty(),id+" "+pack.unused());
            assertTrue(pack.program().contains("vec4 effect("));
            assertEquals(pack.program(),StudioPackage.decode(pack.data().asset(),pack.data().bytes()).program());
        }
    }

    @Test void sourceIsNotGlsl(){
        for(String code:List.of("#version 150","return vec4(unknown);","return vec4(gl_FragCoord);",
            "repeat 9 {} return vec4(1);","repeat 1 {repeat 1 {}} return vec4(1);","return p;",
            "return vec4(1); discard;","return tex(p);","time=1;return vec4(time);",
            "return vec4("+"(".repeat(80)+"1"+")".repeat(80)+");",
            "repeat 8 {float a=cloud(p)+cloud(p)+cloud(p)+cloud(p);} return vec4(1);"))
            assertThrows(IllegalArgumentException.class,()->StudioRfx.compile(code,List.of(),false),code);
    }

    private Path create()throws Exception{
        var dir=Files.createDirectories(root.resolve("rivet/studio/materials/orbit"));
        Files.writeString(dir.resolve("material.json"),"""
            {"format":1,"id":"orbit","name":"Orbit","author":"Test","duration":3000,"width":12,"height":10,
            "parameters":[{"id":"speed","type":"number","value":1,"min":0,"max":4,"label":"Speed"}]}
            """);
        Files.writeString(dir.resolve("effect.rfx"),"return vec4(hue,sin(time*speed));");
        return dir;
    }

    @Test void catalogReloadAndComposition()throws Exception{
        var dir=create();
        var entry=StudioPackage.catalog(root).getFirst();
        var file=StudioAsset.load(root,entry.file()).asset();
        var material=StudioMaterial.parse(root,Json.parse("""
            {"name":"Orbit","layers":[{"kind":"EFFECT","duration":3000,"effect":{"package":"orbit","values":{"speed":2}}}]}
            """));
        var cue=material.layers().getFirst();
        assertEquals(file,cue.resource());
        assertEquals(2d,cue.effect().binding().values().get("speed"));
        var seq=StudioSequenceTest.sample();
        seq=seq.edit(List.of(new StudioSequence.Track("Sky",false,false,List.of(new StudioSequence.Clip(cue,null)))),seq.anchors());
        assertEquals(seq,StudioSequence.decode(seq.storage()));
        assertEquals(List.of(file),StudioAsset.manifest(seq.playback().scenes()));
        Files.writeString(dir.resolve("effect.rfx"),"return vec4(hue,1);");
        var update=StudioAsset.load(root,entry.file());
        assertNotEquals(file.hash(),update.asset().hash());
        assertThrows(java.io.IOException.class,()->StudioPackage.decode(file,update.bytes()));
        Files.writeString(dir.resolve("effect.rfx"),"discard;");
        assertTrue(StudioPackage.catalog(root).isEmpty());
        assertThrows(java.io.IOException.class,()->StudioPackage.disk(root,"@fx-../orbit.rfx"));
    }

    @Test void diskCacheValidatesScopeAndBytes()throws Exception{
        var data=StudioPackage.bundled("rift").data();
        var id=UUID.randomUUID();
        var cache=new StudioCache(root,"example.org",id);
        cache.save(data.asset(),data.bytes());
        assertArrayEquals(data.bytes(),new StudioCache(root,"EXAMPLE.ORG",id).read(data.asset()));
        assertNull(new StudioCache(root,"other",id).read(data.asset()));
        assertNull(new StudioCache(root,"example.org",UUID.randomUUID()).read(data.asset()));
        try(var stream=Files.list(root.resolve("rivet/cache/studio-v1"))){
            Files.write(stream.findFirst().orElseThrow(),new byte[data.bytes().length]);
        }
        assertNull(cache.read(data.asset()));
        cache.save(data.asset(),data.bytes());
        assertArrayEquals(data.bytes(),cache.read(data.asset()));
    }

    @Test void diskQuotaAndChangedContent()throws Exception{
        var id=UUID.randomUUID();
        var cache=new StudioCache(root,"example.org",id,1,1);
        byte[] first=new byte[128],second=new byte[128];second[0]=1;
        var a=new StudioAsset("test.png",Hashes.sha256(first),128,1,1);
        var b=new StudioAsset("test.png",Hashes.sha256(second),128,1,1);
        cache.save(a,first);
        assertNull(cache.read(b));
        assertNull(new StudioCache(root,"example.org",id,0,1).read(a));
        try(var stream=Files.list(root.resolve("rivet/cache/studio-v1"))){
            Files.setLastModifiedTime(stream.findFirst().orElseThrow(),java.nio.file.attribute.FileTime.fromMillis(1));
        }
        cache.save(b,second);
        assertNull(cache.read(a));
        assertArrayEquals(second,new StudioCache(root,"example.org",id,1,1).read(b));
    }

    @Test void colorsAreInterpolatedPerChannel(){
        var p=new StudioPackage.Parameter("ink","Ink","color",0,0,0);
        var curve=StudioMotion.Curve.of(StudioMotion.Ease.LINEAR);
        var binding=new StudioBinding(null,Map.of(),List.of(new StudioBinding.Key("ink",100,0xff0000,curve),
            new StudioBinding.Key("ink",300,0x0000ff,curve)));
        assertEquals(0x800080,binding.value(p,200));
        assertEquals(0x0000ff,binding.value(p,400));
    }

    @Test void everyoneIncludesLateJoinersAndKeepsExclusions(){
        var owner=UUID.randomUUID();var excluded=UUID.randomUUID();var late=UUID.randomUUID();
        var open=new StudioCast(owner,Map.of(),Map.of(),Set.of(excluded));
        assertTrue(open.group());assertTrue(open.accepts(late));assertFalse(open.accepts(excluded));
        assertFalse(new StudioCast(owner,Map.of()).accepts(late));
        assertTrue(new StudioCast(owner,Map.of(late,Set.of(StudioCast.Role.PARTICIPANT))).accepts(late));
    }
}
