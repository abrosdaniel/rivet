package dev.abros.rivet.core;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class StudioModelTest {
    @Test void serverRoundTripAndClientLimits(@TempDir Path root)throws Exception{
        byte[] data;
        try(var stream=getClass().getResourceAsStream("/Crystal.glb")){data=stream.readAllBytes();}
        StudioAsset.install(root,"Crystal.glb",data,64,3,1024*1024);
        var saved=StudioAsset.load(root,"Crystal.glb");
        assertTrue(saved.asset().model());
        assertArrayEquals(data,saved.bytes());
        var model=StudioModel.decode(saved.bytes(),StudioModel.HARD);
        assertEquals(12,model.triangles);
        assertEquals(1024,model.pixels);
        assertEquals(1,model.skins.size());
        assertEquals(2,model.animations.getFirst().tracks().size());
        assertEquals(8000,model.definition("Crystal").duration());
        var binding=new StudioBinding(saved.asset());
        assertEquals(binding,Json.GSON.fromJson(Json.GSON.toJson(binding),StudioBinding.class));
        var small=new StudioModel.Limits(11,32,1,1,1024,2,1,2,1,36,5,1);
        assertThrows(IOException.class,()->StudioModel.decode(data,small));
        data[4]=1;
        assertThrows(IOException.class,()->StudioModel.decode(data,StudioModel.HARD));
    }
    @Test void expandedLimitsAndOldHandshake()throws Exception{
        var template=ServerSettings.template()+"\nmodelTriangles = 100000\nmodelBones = 256\nmodelDistance = 256\n";
        var config=ServerSettings.parse(template.replace("modelTriangles = 100000","modelTriangles = 2000000")
            .replace("modelDistance = 256","modelDistance = 30000000").replace("modelBones = 256","modelBones = 4096"));
        assertEquals(2000000,config.number("studio.modelTriangles"));
        assertEquals(30000000,config.number("studio.modelDistance"));
        assertThrows(IllegalArgumentException.class,()->ServerSettings.parse(template.replace("modelBones = 256","modelBones = 4097")));
        var hello=new com.google.gson.JsonObject();
        hello.add("features",ConnectionCompatibility.features());
        assertFalse(ConnectionCompatibility.negotiated(hello).contains("studio-models"));
        hello.addProperty("studioModels",true);
        assertTrue(ConnectionCompatibility.negotiated(hello).contains("studio-models"));
    }
    @Test void preparationHasOneStableSlot(){
        var queue=new HudNoticeQueue();
        for(int i=1;i<=100;i++){
            long now=i*1000L;
            queue.pin(new HudNoticeQueue.Notice("","studio","","studioPreparing","Studio",""+i,HudNoticeQueue.Priority.IMPORTANT,"",0),now);
            var items=queue.withPinned(now,1,true);
            assertEquals(1,items.size());assertEquals(""+i,items.getFirst().notice().body());
        }
        assertEquals(1,queue.withPinned(200000,1,true).size());
        queue.pin(new HudNoticeQueue.Notice("","studio","","studioPreparing","Studio","ready",HudNoticeQueue.Priority.IMPORTANT,"",202000),200000);
        assertEquals("ready",queue.withPinned(201999,1,true).getFirst().notice().body());
        assertTrue(queue.withPinned(202000,1,true).isEmpty());
    }
    @Test void adaptsToServerLoadAndRespectsCeiling(){
        var rate=new StudioDelivery.Rate();
        int fast=rate.update(1000,12000000,0,false);
        assertTrue(fast>4096);
        assertEquals(fast/2,rate.update(2000,45000000,0,false));
        assertEquals(fast/4,rate.update(3000,12000000,0,true));
        assertEquals(128,rate.update(3050,12000000,128,false));
        rate.reset();
        assertTrue(rate.update(4000,42000000,0,false)>0);
    }
    @Test void largerBandwidthRequiresExplicitTickBudget(){
        var delivery=new StudioDelivery();
        for(int i=0;i<200;i++)delivery.offer(new StudioDelivery.Key(new UUID(0,i),false),()->true,()->true,()->true);
        assertEquals(32,delivery.tick(0,225280,225280));
        assertEquals(512,delivery.tick(50,225280,225280,512));
        assertEquals(1,delivery.tick(100,225280,225280,1));
    }
    @Test void coldAndHalfCachedThirtyMiBTransfersShareBudget(){
        for(int users:new int[]{10,50,100,200})for(int stride:new int[]{1,2}){
            var delivery=new StudioDelivery();
            int[] progress=new int[users];
            int parts=30*1024*1024/StudioAsset.PART;
            for(int i=0;i<users;i+=stride){
                int index=i;
                delivery.offer(new StudioDelivery.Key(new UUID(0,i),false),()->true,()->true,()->++progress[index]<parts);
            }
            int ticks=0;var rate=new StudioDelivery.Rate();
            while(delivery.size()>0){
                assertTrue(ticks<100000);
                int speed=rate.update(ticks*50L,15000000,0,delivery.congested());
                int burst=Math.min(160,(speed+439)/440);
                assertTrue(delivery.tick(ticks++*50L,speed,8192,burst)<=burst);
                if(ticks==100)for(int j=0;j<users;j+=stride)assertTrue(progress[j]>0);
            }
            for(int j=0;j<users;j++)assertEquals(j%stride==0?parts:0,progress[j]);
            System.out.printf("STUDIO_DELIVERY viewers=%d cached=%d simulatedSeconds=%.2f%n",users,users-users/stride,ticks*.05);
        }
    }
}
