package dev.abros.rivet.core;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioDeliveryTest {
    @Test void coldCrowd(){
        var delivery=new StudioDelivery();
        int[] counts=new int[500];
        int blocks=50*1024/16;
        for(int i=0;i<counts.length;i++){
            int user=i;
            delivery.offer(new StudioDelivery.Key(new UUID(0,i),false),()->true,()->true,()->++counts[user]<blocks);
        }
        int tick=0,total=0,peak=0;
        while(delivery.size()>0 && tick<180000){
            int sent=delivery.tick(++tick*50L,4096,1024);
            total+=sent;peak=Math.max(peak,sent);
            assertTrue(sent<=32 && total*(long)StudioDelivery.COST<=tick*50L*4096*1024/1000);
            if(tick==54)for(int count:counts)assertTrue(count>=1 && count<=2);
        }
        assertEquals(0,delivery.size());
        for(int count:counts)assertEquals(blocks,count);
        assertEquals(0,delivery.tick(tick*50L+50,4096,1024));
        System.out.printf("500 viewers, %d blocks, %d ticks, peak %d blocks/tick%n",total,tick,peak);
    }
    @Test void blockedViewerAndSharedViewerLimit(){
        var d=new StudioDelivery();
        var user=new UUID(0,1);
        d.offer(new StudioDelivery.Key(new UUID(0,2),false),()->true,()->false,()->fail("blocked"));
        d.offer(new StudioDelivery.Key(new UUID(0,3),false),()->false,()->true,()->fail("expired"));
        for(boolean browse:new boolean[]{false,true})
            d.offer(new StudioDelivery.Key(user,browse),()->true,()->true,()->true);
        int total=0;
        for(int i=1;i<=20;i++)total+=d.tick(i*50L,4096,1024);
        assertEquals(1024/22,total);
        assertEquals(3,d.size());
        assertEquals(1,d.tick(1050,4096,1024,1));
        d.clear();
        assertEquals(0,d.size());
    }

    @Test void slowTransferCountsOnlyOncePerTick(){
        var delivery=new StudioDelivery();
        boolean[] ready={false,true,true,true,true,true};
        for(int i=0;i<ready.length;i++){
            int user=i;
            delivery.offer(new StudioDelivery.Key(new UUID(0,i),false),()->true,()->ready[user],()->true);
        }
        assertEquals(18,delivery.tick(50,8192,4096));
        assertFalse(delivery.congested());
        ready[1]=false;
        delivery.tick(100,8192,4096);
        assertTrue(delivery.congested());
        ready[0]=ready[1]=true;
        delivery.tick(150,8192,4096);
        assertFalse(delivery.congested());
    }
}
