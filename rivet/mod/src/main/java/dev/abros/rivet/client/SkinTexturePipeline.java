package dev.abros.rivet.client;

import com.mojang.blaze3d.platform.NativeImage;
import dev.abros.rivet.core.Hashes;
import dev.abros.rivet.core.skins.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.function.*;
import net.minecraft.resources.ResourceLocation;

/** PNG work stays off the render thread; bounded owned images cross back only at the client tick. */
final class SkinTexturePipeline implements AutoCloseable {
    static final long DECODED_LIMIT=32L*1024*1024;
    private final SkinTransfers transfers;
    private final IntSupplier generation;
    private final Function<Decoded,ResourceLocation> upload;
    private final SkinDecodeBudget decodedBudget=new SkinDecodeBudget(DECODED_LIMIT);
    private final SkinWorkQueue<String,Result> completed=new SkinWorkQueue<>(32,16);
    private final Object completionLock=new Object();
    private final SkinWorkQueue<String,Work> workQueue=new SkinWorkQueue<>(32,16);
    private final Object schedulingLock=new Object();
    private boolean draining;
    private volatile boolean closed;
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(1),r->{var thread=new Thread(r,"Rivet skin decode");thread.setDaemon(true);return thread;},
        new ThreadPoolExecutor.AbortPolicy());

    SkinTexturePipeline(SkinTransfers transfers,IntSupplier generation,Function<Decoded,ResourceLocation> upload){
        this.transfers=transfers;this.generation=generation;this.upload=upload;
    }

    CompletableFuture<ResourceLocation> decode(SkinTransfers.Completed png,String hash,boolean cape,int epoch,Path persist){
        return submit(new Work(png.owner(),png,null,null,hash,cape,epoch,persist));
    }

    CompletableFuture<ResourceLocation> read(Path file,String key,String hash,boolean cape,int epoch){
        return read(file,"",key,hash,cape,epoch);
    }
    CompletableFuture<ResourceLocation> read(Path file,String owner,String key,String hash,boolean cape,int epoch){
        return submit(new Work(owner,null,file,key,hash,cape,epoch,null));
    }

    private CompletableFuture<ResourceLocation> submit(Work work){
        synchronized(schedulingLock){if(closed||!workQueue.offer(work.owner,work))work.cancel();else schedule();}
        return work.future;
    }
    private void schedule(){
        synchronized(schedulingLock){
            if(draining||closed)return;draining=true;
            try{worker.execute(this::drain);}catch(RejectedExecutionException stopped){draining=false;for(var work:workQueue.clearPending())work.cancel();}
        }
    }
    private void drain(){
        try{Work work;while(!closed&&(work=workQueue.poll())!=null)work.run();}
        finally{synchronized(schedulingLock){draining=false;}if(!closed&&workQueue.pending()!=0)schedule();}
    }

    void reset(){
        for(var queued:workQueue.clearPending())queued.cancel();
        synchronized(completionLock){Result ready;while((ready=completed.poll())!=null){completed.release(ready);ready.cancel();}}
        decodedBudget.wake();
        // An in-progress decoder owns its buffers until it observes the new generation and closes them.
    }

    private void publish(Result result){
        synchronized(completionLock){if(!result.work.current()||!completed.offer(result.work.owner,result))result.cancel();}
    }

    @Override public void close(){
        synchronized(schedulingLock){closed=true;}worker.shutdownNow();reset();
    }

    void pump(){
        long start=System.nanoTime(),bytes=0;int uploads=0;
        while(completed.pending()!=0&&uploads<2&&bytes<4L*1024*1024&&System.nanoTime()-start<2_000_000){
            Result next=completed.peek();
            if(next!=null&&next.decoded!=null&&bytes+next.decoded.bytes>4L*1024*1024)break;
            Result result=completed.poll();if(result==null)return;
            completed.release(result);
            if(result.work.epoch!=generation.getAsInt()||result.work.future.isCancelled()){result.cancel();continue;}
            if(result.failure!=null){result.work.future.completeExceptionally(result.failure);result.work.finish();continue;}
            try(var decoded=result.decoded){
                bytes+=decoded.bytes;uploads++;
                result.work.future.complete(upload.apply(decoded));
            }catch(Exception|LinkageError failure){result.work.future.completeExceptionally(failure);}finally{result.work.finish();}
        }
    }

    long decodedBytes(){return decodedBudget.used();}
    int queued(){return workQueue.admitted();}

    final class Decoded implements AutoCloseable {
        final String hash;final boolean cape,wings;final int bytes;
        private NativeImage image;
        private final SkinDecodeBudget.Lease admission;
        Decoded(String hash,boolean cape,boolean wings,NativeImage image,SkinDecodeBudget.Lease admission){
            this.hash=hash;this.cape=cape;this.wings=wings;this.image=image;this.admission=admission;
            bytes=image.getWidth()*image.getHeight()*4;
        }
        NativeImage takeImage(){var owned=image;image=null;return owned;}
        @Override public void close(){try{if(image!=null){image.close();image=null;}}finally{admission.close();}}
    }

    private final class Work implements Runnable {
        private SkinTransfers.Completed source;
        final Path file,persist;final String owner,key,hash;final boolean cape;final int epoch;
        final CompletableFuture<ResourceLocation> future=new CompletableFuture<>();
        Work(String owner,SkinTransfers.Completed source,Path file,String key,String hash,boolean cape,int epoch,Path persist){
            this.owner=owner;this.source=source;this.file=file;this.key=key;this.hash=hash;this.cape=cape;this.epoch=epoch;this.persist=persist;
        }
        boolean current(){return !closed&&epoch==generation.getAsInt()&&!future.isCancelled();}
        void finish(){workQueue.release(this);}
        void cancel(){if(source!=null){source.close();source=null;}future.cancel(false);finish();}
        @Override public void run(){
            Decoded decoded=null;SkinDecodeBudget.Lease admission=null,legacyAdmission=null;NativeImage image=null;
            boolean handedOff=false;
            try{
                if(!current()){cancel();return;}
                if(file!=null){
                    long length=Files.size(file);
                    if(length<33||length>8L*1024*1024)throw new IOException("Invalid cached PNG size");
                    source=transfers.reserve(owner,key,(int)length);
                    try(var input=Files.newInputStream(file)){
                        if(input.readNBytes(source.bytes(),0,(int)length)!=length||input.read()!=-1)throw new IOException("Cached PNG changed while reading");
                    }
                }
                byte[] png=source.bytes();String actual=Hashes.sha256(png);
                if(hash!=null&&!actual.equals(hash))throw new IOException("Skin PNG checksum mismatch");
                if(!current()){cancel();return;}
                int width=ByteBuffer.wrap(png,16,4).getInt(),height=ByteBuffer.wrap(png,20,4).getInt();
                if(!SkinSettings.resolution(width)||(cape?height!=width/2:height!=width&&height!=width/2))throw new IOException("Invalid skin dimensions");
                admission=decodedBudget.await((long)width*(cape?width/2:width)*4,this::current);
                if(admission==null){cancel();return;}
                if(!cape&&height!=width){
                    // Expanding a legacy layout briefly owns both the half-height source and the square.
                    legacyAdmission=decodedBudget.await((long)width*height*4,this::current);
                    if(legacyAdmission==null){cancel();return;}
                }
                long decodeStart=SkinPipelineMetrics.clock();if(SkinPipelineMetrics.ENABLED)SkinPipelineMetrics.memory(transfers.reservedBytes(),decodedBudget.used());
                if(!current()){cancel();return;}
                image=SkinTextureDecoder.decode(png,cape,width,height);
                if(legacyAdmission!=null){legacyAdmission.close();legacyAdmission=null;}
                if(image.getWidth()!=width||image.getHeight()!=(cape?width/2:width))throw new IOException("Unexpected decoded skin dimensions");
                boolean wings=false;
                if(cape){int scale=width/64;for(int y=0;y<22*scale&&!wings;y++)for(int x=22*scale;x<46*scale;x++)if((image.getPixelRGBA(x,y)>>>24)!=0){wings=true;break;}}
                SkinPipelineMetrics.decode(decodeStart,(long)image.getWidth()*image.getHeight()*4);
                if(persist!=null&&current()){
                    try{Files.createDirectories(persist.getParent());Files.write(persist,png);SkinClient.prune(persist.getParent());}catch(IOException ignored){/* Cache is optional. */}
                }
                decoded=new Decoded(actual,cape,wings,image,admission);image=null;admission=null;
                if(!current()){decoded.close();decoded=null;cancel();return;}
                publish(new Result(this,decoded,null));decoded=null;handedOff=true;
            }catch(Exception|LinkageError failure){
                publish(new Result(this,null,failure));handedOff=true;
            }finally{
                if(source!=null){source.close();source=null;}
                try{if(image!=null)image.close();}finally{
                    if(admission!=null)admission.close();
                    if(legacyAdmission!=null)legacyAdmission.close();
                    if(decoded!=null)decoded.close();
                    if(!handedOff){future.cancel(false);finish();}
                }
            }
        }
    }

    private record Result(Work work,Decoded decoded,Throwable failure){
        void cancel(){if(decoded!=null)decoded.close();work.future.cancel(false);work.finish();}
    }
}
