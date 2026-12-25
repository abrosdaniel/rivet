package dev.abros.rivet.core;

import java.util.*;
import java.util.function.*;

/** Server-thread round robin. Each transfer keeps a cursor over shared immutable blocks. */
public final class StudioDelivery {
    // Includes Base64 and the bounded JSON envelope. Charge short final blocks conservatively.
    public static final int COST=22*1024;
    public static final int MAX_PER_TICK=512;
    /** Increase throughput only while the tick and the recipients have headroom. */
    public static final class Rate {
        private int current=4096;
        private long next;
        public void reset(){current=4096;next=0;}
        public int update(long now,long tickNanos,int ceiling,boolean congested){
            if(now>=next){
                next=now+1000;
                if(tickNanos>=42000000 || congested)current=Math.max(1024,current/2);
                else if(tickNanos<32000000)current=Math.min(65536,current+Math.max(512,current/4));
            }
            if(ceiling>0)current=Math.min(current,ceiling);
            return current;
        }
    }
    // A transfer may be visited repeatedly during a single round-robin tick.
    private final Set<Key> blocked=new HashSet<>();
    public boolean congested(){return !jobs.isEmpty() && blocked.size()*3>=jobs.size();}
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
    public void cancel(Key key){jobs.remove(key);blocked.remove(key);forget(key.viewer);}
    public void clear(){blocked.clear();jobs.clear();next.clear();credits=0;last=-1;}
    private void forget(UUID id){
        if(!jobs.containsKey(new Key(id,false)) && !jobs.containsKey(new Key(id,true)))next.remove(id);
    }
    /** send returns true when there are more parts. */
    public void offer(Key key,BooleanSupplier valid,BooleanSupplier writable,BooleanSupplier send){
        blocked.remove(key);
        jobs.put(key,new Job(valid,writable,send));
    }
    public int tick(long now,int globalKiB,int viewerKiB){
        return tick(now,globalKiB,viewerKiB,32);
    }
    public int tick(long now,int globalKiB,int viewerKiB,int blocksPerTick){
        blocked.clear();
        if(jobs.isEmpty()){last=now;credits=0;return 0;}
        long delta=last<0?50:Math.clamp(now-last,0L,100L);
        last=now;
        credits=Math.min((long)MAX_PER_TICK*COST,credits+delta*globalKiB*1024/1000);
        int burst=Math.clamp(blocksPerTick,1,MAX_PER_TICK);
        credits=Math.min(credits,(long)burst*COST);
        int sent=0,visits=Math.max(128,burst*2),skipped=0;
        while(visits-->0 && skipped<jobs.size() && credits>=COST && sent<burst){
            var it=jobs.entrySet().iterator();
            var e=it.next();var key=e.getKey();var job=e.getValue();it.remove();
            boolean retain=false;
            try{
                if(!job.valid.getAsBoolean())continue;
                var budget=next.computeIfAbsent(key.viewer,id->new Budget());
                if(!budget.available(now,viewerKiB)){retain=true;skipped++;continue;}
                if(blocked.contains(key) || !job.writable.getAsBoolean()){blocked.add(key);retain=true;skipped++;continue;}
                credits-=COST;budget.credit-=COST;sent++;skipped=0;
                retain=job.send.getAsBoolean();
            }finally{
                if(retain)jobs.put(key,job);else {blocked.remove(key);forget(key.viewer);}
            }
        }
        return sent;
    }
}
