package dev.abros.rivet.core;

import java.util.*;
import java.util.function.*;

/** Server-thread round robin. Each transfer keeps a cursor over shared immutable blocks. */
public final class StudioDelivery {
    // Includes Base64 and the bounded JSON envelope. Charge short final blocks conservatively.
    public static final int COST=22*1024;
    private static final int MAX_PER_TICK=32;
    public record Key(UUID viewer,boolean browse){}
    private record Job(BooleanSupplier valid,BooleanSupplier writable,BooleanSupplier send){}
    private final Map<Key,Job> jobs=new LinkedHashMap<>();
    private static final class Budget {
        long time=-1,credit;
        boolean available(long now,int rate){
            long elapsed=time<0?50:Math.clamp(now-time,0L,100L);
            time=now;
            credit=Math.min((long)MAX_PER_TICK*COST,credit+elapsed*rate*1024/1000);
            return credit>=COST;
        }
    }
    private final Map<UUID,Budget> next=new HashMap<>();
    private long last=-1,credits;
    public boolean busy(Key key){return jobs.containsKey(key);}
    public int size(){return jobs.size();}
    public void cancel(Key key){jobs.remove(key);forget(key.viewer);}
    public void clear(){jobs.clear();next.clear();credits=0;last=-1;}
    private void forget(UUID id){
        if(!jobs.containsKey(new Key(id,false)) && !jobs.containsKey(new Key(id,true)))next.remove(id);
    }
    /** send returns true when there are more parts. */
    public void offer(Key key,BooleanSupplier valid,BooleanSupplier writable,BooleanSupplier send){
        jobs.put(key,new Job(valid,writable,send));
    }
    public int tick(long now,int globalKiB,int viewerKiB){
        return tick(now,globalKiB,viewerKiB,MAX_PER_TICK);
    }
    public int tick(long now,int globalKiB,int viewerKiB,int blocksPerTick){
        if(jobs.isEmpty()){last=now;credits=0;return 0;}
        long delta=last<0?50:Math.clamp(now-last,0L,100L);
        last=now;
        credits=Math.min((long)MAX_PER_TICK*COST,credits+delta*globalKiB*1024/1000);
        int sent=0,visits=128,skipped=0;
        while(visits-->0 && skipped<jobs.size() && credits>=COST && sent<Math.min(blocksPerTick,MAX_PER_TICK)){
            var it=jobs.entrySet().iterator();
            var e=it.next();var key=e.getKey();var job=e.getValue();it.remove();
            boolean retain=false;
            try{
                if(!job.valid.getAsBoolean())continue;
                var budget=next.computeIfAbsent(key.viewer,id->new Budget());
                if(!budget.available(now,viewerKiB) || !job.writable.getAsBoolean()){retain=true;skipped++;continue;}
                credits-=COST;budget.credit-=COST;sent++;skipped=0;
                retain=job.send.getAsBoolean();
            }finally{
                if(retain)jobs.put(key,job);else forget(key.viewer);
            }
        }
        return sent;
    }
}
