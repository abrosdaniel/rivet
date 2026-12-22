package dev.abros.rivet.core.skins;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Shared compressed-byte admission for downloads and their downstream decode/cache work. */
public final class SkinTransfers {
    private record Pending(String owner, byte[] bytes, int offset) {}
    private record Usage(long bytes,int assets) {}
    private final long byteLimit,ownerByteLimit;
    private final int assetLimit, assetBytes,ownerAssetLimit;
    private final Map<String, Pending> pending = new HashMap<>();
    private final Set<String> leased = new HashSet<>();
    private final Map<String,Usage> owners = new HashMap<>();
    private long reserved;

    public SkinTransfers(long byteLimit, int assetLimit, int assetBytes) {
        this(byteLimit,assetLimit,assetBytes,byteLimit,assetLimit);
    }
    public SkinTransfers(long byteLimit,int assetLimit,int assetBytes,long ownerByteLimit,int ownerAssetLimit) {
        if (byteLimit < 33 || assetLimit < 1 || assetBytes < 33 || assetBytes > byteLimit
                ||ownerByteLimit<assetBytes||ownerByteLimit>byteLimit||ownerAssetLimit<1||ownerAssetLimit>assetLimit) {
            throw new IllegalArgumentException("Invalid skin transfer budget");
        }
        this.byteLimit = byteLimit;
        this.assetLimit = assetLimit;
        this.assetBytes = assetBytes;
        this.ownerByteLimit=ownerByteLimit;this.ownerAssetLimit=ownerAssetLimit;
    }

    public enum Problem { INVALID_CHUNK, BUSY }
    public static final class TransferException extends IOException {
        private final Problem problem;
        private TransferException(Problem problem) { super("Skin transfer: " + problem); this.problem = problem; }
        public Problem problem() { return problem; }
    }

    /** Null means incomplete. A completed lease retains its budget until the consumer closes it. */
    public synchronized Completed accept(String key, int size, int offset, byte[] chunk) throws TransferException {
        return accept("",key,size,offset,chunk);
    }
    public synchronized Completed accept(String owner,String key,int size,int offset,byte[] chunk)throws TransferException {
        if (owner==null||owner.length()>128||key == null || key.isEmpty() || key.length() > 128) throw new TransferException(Problem.INVALID_CHUNK);
        if (size < 33 || size > assetBytes || offset < 0 || chunk == null || chunk.length == 0
                || chunk.length > 4096 || offset > size || chunk.length > size - offset) {
            abort(key);
            throw new TransferException(Problem.INVALID_CHUNK);
        }
        Pending transfer = pending.get(key);
        if (transfer == null) {
            if (offset != 0) throw new TransferException(Problem.INVALID_CHUNK);
            if (leased.contains(key) || !canReserve(owner,size)) {
                throw new TransferException(Problem.BUSY);
            }
            transfer = new Pending(owner,new byte[size], 0);
            reserveOwner(owner,size);
        } else if (!transfer.owner.equals(owner)||transfer.bytes.length != size || transfer.offset != offset) {
            abort(key);
            throw new TransferException(Problem.INVALID_CHUNK);
        }
        System.arraycopy(chunk, 0, transfer.bytes, offset, chunk.length);
        int next = offset + chunk.length;
        if (next == size) {
            pending.remove(key);
            leased.add(key);
            return new Completed(owner,key, transfer.bytes);
        }
        pending.put(key, new Pending(owner,transfer.bytes, next));
        return null;
    }

    /** Disk cache reads use the same budget before allocating their PNG buffer. */
    public synchronized Completed reserve(String key, int size) throws TransferException {
        return reserve("",key,size);
    }
    public synchronized Completed reserve(String owner,String key,int size)throws TransferException {
        if (owner==null||owner.length()>128||key == null || key.isEmpty() || key.length() > 128 || size < 33 || size > assetBytes) {
            throw new TransferException(Problem.INVALID_CHUNK);
        }
        if (pending.containsKey(key) || leased.contains(key) || !canReserve(owner,size)) throw new TransferException(Problem.BUSY);
        byte[] bytes = new byte[size];
        leased.add(key);
        reserveOwner(owner,size);
        return new Completed(owner,key, bytes);
    }

    public synchronized void abort(String key) {
        Pending removed = pending.remove(key);
        if (removed != null) releaseOwner(removed.owner,removed.bytes.length);
    }

    /** Cancels incomplete transfers. In-use bytes remain charged across connection changes. */
    public synchronized void clear() {
        for (Pending value : pending.values()) releaseOwner(value.owner,value.bytes.length);
        pending.clear();
    }

    public synchronized long reservedBytes() { return reserved; }
    public synchronized int activeCount() { return pending.size() + leased.size(); }
    private boolean canReserve(String owner,int bytes){
        var usage=owners.get(owner);
        return pending.size()+leased.size()<assetLimit&&bytes<=byteLimit-reserved&&bytes<=ownerByteLimit
                &&(usage==null||usage.assets<ownerAssetLimit&&bytes<=ownerByteLimit-usage.bytes);
    }
    private void reserveOwner(String owner,int bytes){reserved+=bytes;var usage=owners.get(owner);owners.put(owner,usage==null?new Usage(bytes,1):new Usage(usage.bytes+bytes,usage.assets+1));}
    private void releaseOwner(String owner,int bytes){reserved-=bytes;var usage=owners.get(owner);if(usage.assets==1)owners.remove(owner);else owners.put(owner,new Usage(usage.bytes-bytes,usage.assets-1));}

    public final class Completed implements AutoCloseable {
        private final String owner,key;
        private byte[] bytes;
        private Completed(String owner,String key, byte[] bytes) { this.owner=owner;this.key = key; this.bytes = bytes; }
        public String owner(){return owner;}
        /** The array belongs to this lease; do not retain it after close or mutate during decode. */
        public byte[] bytes() {
            synchronized (SkinTransfers.this) {
                if (bytes == null) throw new IllegalStateException("Skin bytes already released");
                return bytes;
            }
        }
        @Override public void close() {
            synchronized (SkinTransfers.this) {
                if (bytes == null) return;
                releaseOwner(owner,bytes.length);
                leased.remove(key);
                bytes = null;
            }
        }
    }
}
