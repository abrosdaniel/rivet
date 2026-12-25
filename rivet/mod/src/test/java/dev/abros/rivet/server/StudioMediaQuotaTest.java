package dev.abros.rivet.server;
import dev.abros.rivet.core.*;
import dev.abros.rivet.core.StudioProject.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
class StudioMediaQuotaTest {
    private String template;
    private static StudioProject project(int n){
        var cues=new ArrayList<Cue>();
        for(int i=0;i<n;i++){
            var image=new StudioAsset("t"+i+".png",Hashes.sha256(new byte[]{(byte)i}),10*1048576,1024,1024);
            cues.add(new Cue(UUID.randomUUID(),Kind.IMAGE,i*1000,1000,"",null,null,null,null,null,image));
        }
        var scene=new Scene(UUID.randomUUID(),"A",9000,false,cues);
        return new StudioProject(UUID.randomUUID(),1,0,UUID.randomUUID(),"test",List.of(scene));
    }
    private void check(int n,String from,String to,String expected){
        var settings=ServerSettings.parse(template.replace(from,to));
        var result=StudioImages.limit(project(n),settings);
        assertEquals(expected,result);
    }
    @Test void serverPolicyAppliesToTheWholeManifest()throws Exception{
        template=ServerSettings.template()+"\nmaxProjectMediaMiB = 50\nmaxProjectFiles = 64\nmaxProjectPixels = 8388608\nmaxFileMiB = 10\n";
        check(5,"","","");
        check(6,"","","largeMedia");
        check(6,"maxProjectMediaMiB = 50","maxProjectMediaMiB = 60","");
        check(2,"maxProjectFiles = 64","maxProjectFiles = 1","tooManyMedia");
        check(2,"maxFileMiB = 10","maxFileMiB = 9","largeFile");
        check(2,"maxProjectPixels = 8388608","maxProjectPixels = 1048576","largePixels");
    }
}
