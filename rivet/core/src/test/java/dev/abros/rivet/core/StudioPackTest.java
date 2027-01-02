package dev.abros.rivet.core;

import java.io.*;
import java.util.*;
import java.util.zip.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;

class StudioPackTest {
    @TempDir Path root;
    final StudioPack.Limits limits=new StudioPack.Limits(10240,10240,49152,64,10000000,2097152,StudioModel.HARD,1L<<35);
    private byte[] pack(Map<String,byte[]> files)throws Exception{
        var output=new ByteArrayOutputStream();
        try(var zip=new ZipOutputStream(output)){
            zip.putNextEntry(new ZipEntry("pack.json"));
            zip.write("{\"format\":1,\"name\":\"Demo\"}".getBytes(UTF_8));
            for(var entry:files.entrySet()){
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
            }
        }
        return output.toByteArray();
    }
    private Map<String,byte[]> example()throws Exception{
        var files=new TreeMap<String,byte[]>();
        for(String file:List.of("material.json","effect.rfx"))
            try(var in=getClass().getResourceAsStream("/rivet/studio/materials/rift/"+file)){
                files.put("materials/rift/"+file,in.readAllBytes());
            }
        try(var in=getClass().getResourceAsStream("/Crystal.glb")){files.put("media/Crystal.glb",in.readAllBytes());}
        files.put("materials/Demo.json","""
            {"name":"Demo","layers":[{"kind":"EFFECT","duration":800,"effect":{"package":"rift"}}]}
            """.getBytes(UTF_8));
        return files;
    }
    @Test void flagsDeadFieldsBeforeUploadingWithoutDestroyingOlderPacks()throws Exception{
        var files=example();
        assertTrue(StudioPack.inspect(pack(files)).warnings().isEmpty());
        files.put("materials/rift/effect.rfx","// speed\nfloat unused=forks; return vec4(1);".getBytes(UTF_8));
        assertEquals(List.of("rift.speed","rift.forks"),StudioPack.inspect(pack(files)).warnings());
    }
    @Test void installsCompleteLibraryAndRejectsConflicts()throws Exception{
        var files=example();
        var bytes=pack(files);
        assertEquals(4,StudioPack.install(root,bytes,limits,false).files());
        assertTrue(StudioAsset.load(root,"Crystal.glb").asset().model());
        assertTrue(StudioMaterial.read(root,"Demo.json").layers().getFirst().resource().program());
        files.put("media/New.glb",files.remove("media/Crystal.glb"));
        assertThrows(FileAlreadyExistsException.class,()->StudioPack.install(root,pack(files),limits,false));
        assertEquals(List.of("Crystal.glb"),StudioAsset.catalog(root));
        assertThrows(IOException.class,()->StudioPack.inspect(Arrays.copyOf(bytes,bytes.length-1)));
    }
    @Test void rejectsTraversalCommandsAndMissingReferences()throws Exception{
        for(String name:List.of("media/../bad.wav","/media/test.png","materials/file.jar","media/a\\b.png","materials/x/../a.json"))
            assertThrows(IOException.class,()->StudioPack.inspect(pack(Map.of(name,new byte[]{1}))));
        var files=example();
        files.put("materials/Command.json","""
            {"name":"Example","layers":[{"kind":"COMMAND","duration":100,"command":{"line":"say hello"}}]}
            """.getBytes(UTF_8));
        assertThrows(SecurityException.class,()->StudioPack.install(root,pack(files),limits,false));
        files.remove("materials/rift/effect.rfx");
        assertThrows(IOException.class,()->StudioPack.install(root,pack(files),limits,true));
        assertTrue(StudioAsset.catalog(root).isEmpty());
        assertTrue(StudioMaterial.files(root).isEmpty());
    }
    @Test void flyThroughCarriesVelocityAndRespectsEachOutgoingMode(){
        var start=new StudioPath.Pose(0,0,0,170,0,0,70);
        var middle=new StudioPath.Pose(10,0,0,-170,0,0,70);
        var end=new StudioPath.Pose(30,0,0,-130,0,0,70);
        for(var mode:StudioPath.Travel.values()){
            var path=new StudioPath("minecraft:overworld",List.of(
                new StudioPath.Shot(UUID.randomUUID(),0,start,mode),
                new StudioPath.Shot(UUID.randomUUID(),1000,middle),
                new StudioPath.Shot(UUID.randomUUID(),3000,end)),0,List.of(new StudioPath.Clip(0,3000,0)));
            assertEquals(path,Json.GSON.fromJson(Json.GSON.toJson(path),StudioPath.class));
            assertEquals(mode,path.move(path.clips().getFirst(),500,4000).shots().getFirst().mode());
            double quarter=path.sample(250,3000,start).x();
            assertEquals(switch(mode){
                case IN -> .625;case OUT -> 4.375;case SMOOTH -> 1.5625;default -> 2.5;
            },quarter,1e-6);
            if(mode==StudioPath.Travel.THROUGH){
                assertEquals(9.99,path.sample(999,3000,start).x(),1e-7);
                assertEquals(10.01,path.sample(1001,3000,start).x(),1e-7);
                assertEquals(180,path.sample(500,3000,start).yaw(),.01);
            }
        }
    }
    @Test void optionalFeaturesDoNotOverflowLegacyEnvelope(){
        var hello=new com.google.gson.JsonObject();
        hello.add("features",ConnectionCompatibility.features());
        assertFalse(ConnectionCompatibility.negotiated(hello).contains("studio-pack"));
        hello.addProperty("studioPack",true);
        assertTrue(ConnectionCompatibility.negotiated(hello).contains("studio-pack"));
    }
    @Test void keepsOriginalBytesAndResumesVerifiedFiles()throws Exception{
        var original=new byte[StudioFileWindow.WINDOW+123];
        new Random(31).nextBytes(original);
        StudioPack.install(root,pack(Map.of("media/Video.mp4",original)),limits,false);
        var data=StudioAsset.load(root,"Video.mp4");
        assertNull(data.bytes());
        var target=root.resolve("cache");
        var hash=Hashes.sha256(original);
        assertEquals(hash,data.asset().hash());
        StudioFileWindow.append(target,0,StudioFileWindow.read(data.path(),0,original.length,StudioFileWindow.WINDOW),original.length,hash);
        long offset=StudioFileWindow.resume(target,original.length);
        assertEquals(StudioFileWindow.WINDOW,offset);
        assertFalse(Files.exists(target));
        StudioFileWindow.append(target,offset,StudioFileWindow.read(data.path(),offset,original.length,1024),original.length,hash);
        assertArrayEquals(original,Files.readAllBytes(target));
        assertThrows(IOException.class,()->StudioFileWindow.append(target,0,new byte[100],100,hash));
        assertFalse(Files.exists(StudioFileWindow.partial(target)));
        assertArrayEquals(original,Files.readAllBytes(target));
    }
    @Test void supportsOffsetsAboveThreeGiB()throws Exception{
        var path=root.resolve("Movie.mkv");
        long high=(3L<<30)+StudioAsset.PART;
        try(var out=new RandomAccessFile(path.toFile(),"rw")){out.seek(high);out.writeInt(123);}
        var asset=new StudioAsset("Movie.mkv",Hashes.sha256(new byte[0]),high+4,0,0);
        assertEquals(asset,Json.GSON.fromJson(Json.GSON.toJson(asset),StudioAsset.class));
        assertArrayEquals(new byte[]{0,0,0,123},StudioFileWindow.read(path,high,asset.size(),StudioAsset.PART));
    }
    @Test void paceUsesDistanceAndPreservesStationaryShots(){
        var pose=new StudioPath.Pose(0,0,0,0,0,0,70);
        var mid=new StudioPath.Shot(UUID.randomUUID(),500,new StudioPath.Pose(1,0,0,0,0,0,70));
        var still=StudioPath.start("minecraft:overworld",0,2000,pose).update(mid);
        var clip=still.clips().getFirst();
        var end=still.shots().getLast();
        var path=still.update(new StudioPath.Shot(end.id(),end.ms(),new StudioPath.Pose(10,0,0,0,0,0,70)));
        var even=path.pace(clip,2000);
        assertEquals(200,even.shots().get(1).ms());
        assertEquals(5,even.sample(1000,2000,pose).x(),1e-6);
        var hold=path.update(new StudioPath.Shot(mid.id(),mid.ms(),pose));
        assertThrows(IllegalArgumentException.class,()->hold.pace(clip,2000));
    }
    @Test void editableCameraMoves(){
        var pose=new StudioPath.Pose(1,70,2,0,0,0,70);
        for(String id:List.of("orbit","push","shake")){
            var keys=StudioPath.preset(id,500,4500,pose);
            var path=new StudioPath("minecraft:overworld",keys,0,List.of(new StudioPath.Clip(500,4500,0)));
            assertEquals(pose,path.shots().getFirst().pose());
            assertNotEquals(pose,path.sample(2500,5000,pose));
        }
    }
}
