package dev.abros.rivet.core.trade;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;

/** Test-only fault inside the real append/force path; no production failpoint. */
final class TradeWalFaultChannel extends FileChannel {
    private final FileChannel delegate;
    private final int pauseAfter;
    private final Runnable checkpoint;
    private final boolean failAfterForce;
    private boolean pauseAfterForce;
    private int written;

    static void install(TradeWal log, int pauseAfter, Runnable checkpoint, boolean failAfterForce) throws Exception {
        var field = TradeWal.class.getDeclaredField("writer"); field.setAccessible(true);
        field.set(log, new TradeWalFaultChannel((FileChannel) field.get(log), pauseAfter, checkpoint, failAfterForce));
    }
    static void pauseAfterForce(TradeWal log, Runnable checkpoint) throws Exception {
        var field = TradeWal.class.getDeclaredField("writer"); field.setAccessible(true);
        var channel = new TradeWalFaultChannel((FileChannel) field.get(log), -1, checkpoint, false);
        channel.pauseAfterForce = true; field.set(log, channel);
    }
    private TradeWalFaultChannel(FileChannel delegate, int pauseAfter, Runnable checkpoint, boolean failAfterForce) {
        this.delegate = delegate; this.pauseAfter = pauseAfter; this.checkpoint = checkpoint; this.failAfterForce = failAfterForce;
    }
    @Override public int write(ByteBuffer source) throws IOException {
        if (pauseAfter >= 0 && written >= pauseAfter) checkpoint.run();
        int limit = source.limit();
        try {
            if (pauseAfter >= 0) source.limit(Math.min(limit, source.position() + pauseAfter - written));
            int count = delegate.write(source); written += count; return count;
        } finally { source.limit(limit); }
    }
    @Override public void force(boolean metadata) throws IOException {
        delegate.force(metadata);
        if (pauseAfterForce) checkpoint.run();
        if (failAfterForce) throw new IOException("Injected ambiguous error after durable force");
    }
    @Override public int read(ByteBuffer destination) throws IOException { return delegate.read(destination); }
    @Override public long read(ByteBuffer[] destinations, int offset, int length) throws IOException { return delegate.read(destinations, offset, length); }
    @Override public int read(ByteBuffer destination, long position) throws IOException { return delegate.read(destination, position); }
    @Override public long write(ByteBuffer[] sources, int offset, int length) throws IOException { return delegate.write(sources, offset, length); }
    @Override public int write(ByteBuffer source, long position) throws IOException { return delegate.write(source, position); }
    @Override public long position() throws IOException { return delegate.position(); }
    @Override public FileChannel position(long position) throws IOException { delegate.position(position); return this; }
    @Override public long size() throws IOException { return delegate.size(); }
    @Override public FileChannel truncate(long size) throws IOException { delegate.truncate(size); return this; }
    @Override public long transferTo(long position, long count, WritableByteChannel target) throws IOException { return delegate.transferTo(position, count, target); }
    @Override public long transferFrom(ReadableByteChannel source, long position, long count) throws IOException { return delegate.transferFrom(source, position, count); }
    @Override public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException { return delegate.map(mode, position, size); }
    @Override public FileLock lock(long position, long size, boolean shared) throws IOException { return delegate.lock(position, size, shared); }
    @Override public FileLock tryLock(long position, long size, boolean shared) throws IOException { return delegate.tryLock(position, size, shared); }
    @Override protected void implCloseChannel() throws IOException { delegate.close(); }
}
