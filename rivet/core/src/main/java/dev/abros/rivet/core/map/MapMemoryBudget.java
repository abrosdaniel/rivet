package dev.abros.rivet.core.map;

/** Shared payload admission. Leases retain the charge while caches and queued consumers share a buffer. */
public final class MapMemoryBudget {
    private final long limit;
    private long used,peak;
    public MapMemoryBudget(long limit){if(limit<1)throw new IllegalArgumentException("Invalid map memory budget");this.limit=limit;}
    public synchronized Lease reserve(long bytes){var result=reserveAll(bytes);return result==null?null:result[0];}
    public synchronized Lease[] reserveAll(long... sizes){
        if(sizes.length==0)throw new IllegalArgumentException("Missing map buffers");long total=0;
        for(long bytes:sizes){if(bytes<1||bytes>limit-total)throw new IllegalArgumentException("Invalid map buffer size");total+=bytes;}
        if(total>limit-used)return null;
        var leases=new Lease[sizes.length];for(int i=0;i<sizes.length;i++)leases[i]=new Lease(new Allocation(sizes[i]));
        used+=total;peak=Math.max(peak,used);return leases;
    }
    public synchronized long used(){return used;}
    public synchronized long peak(){return peak;}
    public long limit(){return limit;}
    private final class Allocation {final long bytes;int references=1;Allocation(long bytes){this.bytes=bytes;}}
    public final class Lease implements AutoCloseable {
        private final Allocation allocation;private boolean closed;
        private Lease(Allocation allocation){this.allocation=allocation;}
        public Lease retain(){synchronized(MapMemoryBudget.this){if(closed)throw new IllegalStateException("Released map buffer");allocation.references++;return new Lease(allocation);}}
        @Override public void close(){synchronized(MapMemoryBudget.this){if(closed)return;closed=true;if(--allocation.references==0)used-=allocation.bytes;}}
    }
}
