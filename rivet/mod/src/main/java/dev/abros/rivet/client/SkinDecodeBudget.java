package dev.abros.rivet.client;

/** Admission happens before native image allocation, including images waiting for their GPU upload. */
final class SkinDecodeBudget {
    private final long limit;
    private long used;

    SkinDecodeBudget(long limit) { if(limit<=0)throw new IllegalArgumentException("Invalid decoded skin budget");this.limit=limit; }
    synchronized Lease reserve(long bytes) {
        if(bytes<=0||bytes>limit-used)return null;
        used+=bytes;return new Lease(bytes);
    }
    synchronized long used(){return used;}
    synchronized Lease await(long bytes,java.util.function.BooleanSupplier current)throws InterruptedException {
        if(bytes<=0||bytes>limit)throw new IllegalArgumentException("Invalid decoded skin allocation");
        while(current.getAsBoolean()){
            var lease=reserve(bytes);if(lease!=null)return lease;
            wait(100); // Cancellation is checked even when no upload releases a buffer.
        }
        return null;
    }
    synchronized void wake(){notifyAll();}
    final class Lease implements AutoCloseable {
        private long bytes;
        Lease(long bytes){this.bytes=bytes;}
        @Override public void close(){synchronized(SkinDecodeBudget.this){used-=bytes;bytes=0;SkinDecodeBudget.this.notifyAll();}}
    }
}
