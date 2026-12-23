package dev.abros.rivet.core;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static dev.abros.rivet.core.StudioProject.*;
import static org.junit.jupiter.api.Assertions.*;

class StudioImageTest {
    @TempDir Path root;

    private StudioAsset.Data asset() throws Exception {
        var dir=Files.createDirectories(root.resolve("rivet/studio/media"));
        var image=new BufferedImage(12,9,BufferedImage.TYPE_INT_ARGB);
        image.setRGB(1,1,0x806632ff);
        assertTrue(ImageIO.write(image,"png",dir.resolve("Панорама.png").toFile()));
        return StudioAsset.load(root,"Панорама.png");
    }
    private Cue clip(StudioAsset image){
        return new Cue(UUID.randomUUID(),Kind.IMAGE,200,1000,"",null,null,null,null,null,image);
    }
    @Test void serverImportChecksQuotaNameAndContent()throws Exception{
        var bytes=asset().bytes();
        StudioAsset.install(root,"Copy.png",bytes,1,2);
        assertThrows(java.nio.file.FileAlreadyExistsException.class,()->StudioAsset.install(root,"Copy.png",bytes,1,3));
        assertThrows(IOException.class,()->StudioAsset.install(root,"Third.png",bytes,1,2));
        assertThrows(IOException.class,()->StudioAsset.install(root,"../Escape.png",bytes,1,3));
        assertThrows(IOException.class,()->StudioAsset.install(root,"Large.png",new byte[1025],1,3));
        bytes[40]^=1;
        assertThrows(IOException.class,()->StudioAsset.install(root,"Invalid.png",bytes,1,3));
        assertEquals(2,StudioAsset.catalog(root).size());
        var copy=StudioAsset.load(root,"Copy.png");
        assertEquals(0x806632ff,copy.asset().decode(copy.bytes())[13]);
    }
    @Test void configuredLimitsCanBeRaised()throws Exception{
        var image=new BufferedImage(410,410,BufferedImage.TYPE_INT_RGB);
        var random=new java.util.Random(17);
        for(int x=0;x<410;x++)for(int y=0;y<410;y++)image.setRGB(x,y,random.nextInt());
        var bytes=new java.io.ByteArrayOutputStream();ImageIO.write(image,"png",bytes);
        assertThrows(IOException.class,()->StudioAsset.install(root,"Large.png",bytes.toByteArray(),256,128));
        StudioAsset.install(root,"Large.png",bytes.toByteArray(),1024,256);
        assertEquals(410,StudioAsset.load(root,"Large.png").asset().width());
        for(int i=0;i<128;i++)Files.createFile(root.resolve("rivet/studio/media/image"+i+".png"));
        assertEquals(129,StudioAsset.catalog(root).size());
    }
    @Test void checkedPixels() throws Exception {
        var data=asset();
        assertEquals(List.of("Панорама.png"),StudioAsset.catalog(root));
        assertEquals(0x806632ff,data.asset().decode(data.bytes())[13]);
        data.bytes()[40]^=1;
        assertThrows(IOException.class,()->data.asset().decode(data.bytes()));
    }
    @Test void rejectBadMetadataAndNames() throws Exception {
        var data=asset();
        for(String name:List.of("../test.png","/a.png","old\\test.png","photo.png.exe","test.gif"))
            assertThrows(IOException.class,()->StudioAsset.load(root,name));
        assertThrows(IllegalArgumentException.class,()->new StudioAsset("x.png",data.asset().hash(),100,2048,2048));
        assertThrows(IllegalArgumentException.class,()->new StudioAsset("x.png","123",100,1,1));
        var forged=new StudioAsset("x.png",data.asset().hash(),data.bytes().length,10,9);
        assertThrows(IOException.class,()->forged.decode(data.bytes()));
        var path=root.resolve("rivet/studio/media/bad.png");
        Files.write(path,new byte[StudioAsset.MAX_BYTES+1]);
        assertThrows(IOException.class,()->StudioAsset.load(root,"bad.png"));
    }
    @Test void independentChannelsSurviveDragAndReopen() throws Exception {
        var image=asset().asset();
        var scene=new Scene(UUID.randomUUID(),"A",4000,true,List.of(clip(image),
            new Cue(UUID.randomUUID(),Kind.TITLE,0,2000,"Caption")));
        var moved=StudioTimeline.drag(scene,0,StudioTimeline.Grip.BODY,100,0);
        assertNull(moved.frame(250).image());
        assertEquals(image,moved.frame(800).image());
        assertEquals(1f,moved.frame(800).imageOpacity());
        assertEquals("Caption",moved.frame(800).title());
        var project=new StudioProject(UUID.randomUUID(),1,3,UUID.randomUUID(),"Demo",List.of(moved));
        assertEquals(project,StudioProject.decode(project.json()));
        assertEquals(List.of(image),StudioAsset.manifest(List.of(scene,moved)));
        assertThrows(IllegalArgumentException.class,()->new Cue(UUID.randomUUID(),Kind.IMAGE,0,1000,""));
    }
    @Test void boundManifestMemory(){
        var items=new ArrayList<Cue>();
        for(int i=0;i<17;i++)items.add(clip(new StudioAsset("x"+i+".png",Hashes.sha256(new byte[]{(byte)i}),100,1024,1024)));
        var scene=new Scene(UUID.randomUUID(),"A",2000,false,items);
        assertThrows(IllegalArgumentException.class,()->StudioAsset.manifest(List.of(scene)));
    }
}
