package dev.abros.rivet.client;

import java.util.*;

/** Round-robin pending work; admission remains held through decode and upload, not only dequeue. */
final class SkinWorkQueue<K,V> {
    private final int limit,ownerLimit;
    private final LinkedHashMap<K,ArrayDeque<V>> lanes=new LinkedHashMap<>();
    private final IdentityHashMap<V,K> admitted=new IdentityHashMap<>();
    private final Map<K,Integer> counts=new HashMap<>();
    SkinWorkQueue(int limit,int ownerLimit){if(limit<1||ownerLimit<1||ownerLimit>limit)throw new IllegalArgumentException("Invalid skin work limits");this.limit=limit;this.ownerLimit=ownerLimit;}
    synchronized boolean offer(K owner,V work){
        Objects.requireNonNull(owner);Objects.requireNonNull(work);
        if(admitted.containsKey(work)||admitted.size()>=limit||counts.getOrDefault(owner,0)>=ownerLimit)return false;
        admitted.put(work,owner);counts.merge(owner,1,Integer::sum);lanes.computeIfAbsent(owner,ignored->new ArrayDeque<>()).add(work);return true;
    }
    synchronized V poll(){
        if(lanes.isEmpty())return null;
        var first=lanes.entrySet().iterator().next();K owner=first.getKey();var lane=first.getValue();lanes.remove(owner);
        V work=lane.removeFirst();if(!lane.isEmpty())lanes.put(owner,lane);return work;
    }
    synchronized V peek(){return lanes.isEmpty()?null:lanes.values().iterator().next().peekFirst();}
    synchronized void release(V work){K owner=admitted.remove(work);if(owner!=null)counts.compute(owner,(key,count)->count==1?null:count-1);}
    synchronized List<V> clearPending(){var removed=new ArrayList<V>();for(var lane:lanes.values())removed.addAll(lane);lanes.clear();return removed;}
    synchronized int pending(){int size=0;for(var lane:lanes.values())size+=lane.size();return size;}
    synchronized int admitted(){return admitted.size();}
}
