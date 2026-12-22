package dev.abros.rivet.core.pack;

import java.net.URI;
import java.util.*;
import java.util.concurrent.*;

/** Shared provider budgets. Keys are fixed public hosts, never account IDs, URLs or credentials. */
final class PackProviderPolicy {
    interface Time {
        long millis();
        long nanos();
        void pause(long millis) throws InterruptedException;
    }
    static final Time SYSTEM = new Time() {
        public long millis(){return System.currentTimeMillis();}
        public long nanos(){return System.nanoTime();}
        public void pause(long millis)throws InterruptedException{Thread.sleep(millis);}
    };
    static final PackProviderPolicy SHARED = new PackProviderPolicy(SYSTEM);
    private static final Set<String> HOSTS = Set.of("api.modrinth.com","api.curseforge.com","cdn.modrinth.com","edge.forgecdn.net","mediafilez.forgecdn.net");
    private static final class Host {
        final Semaphore permits = new Semaphore(2,true);
        long nextStart,until,retryWindow;
        int failures,retries,status;
        PackSourceException.Code code;
    }
    final Time time;
    private final Map<String,Host> hosts = new HashMap<>();
    PackProviderPolicy(Time time){this.time=time;}
    private synchronized Host host(URI endpoint){
        if(!HOSTS.contains(endpoint.getHost()))throw new IllegalArgumentException("Unsupported provider host");
        return hosts.computeIfAbsent(endpoint.getHost(),key->new Host());
    }
    void check(long deadline)throws PackSources.Problem{
        if(Thread.currentThread().isInterrupted())throw new PackSources.Problem(PackSourceException.Code.CANCELLED);
        if(time.nanos()>=deadline)throw new PackSources.Problem(PackSourceException.Code.TIMEOUT);
    }
    void pause(long millis,long deadline)throws PackSources.Problem{
        check(deadline);
        try{time.pause(Math.max(1,Math.min(100,millis)));}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new PackSources.Problem(PackSourceException.Code.CANCELLED);}
        check(deadline);
    }
    Permit acquire(URI endpoint,long deadline)throws PackSources.Problem{
        Host host=host(endpoint);boolean acquired=false;
        try{
            while(!acquired){check(deadline);try{acquired=host.permits.tryAcquire(50,TimeUnit.MILLISECONDS);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new PackSources.Problem(PackSourceException.Code.CANCELLED);}}
            while(true){
                check(deadline);long wait;
                synchronized(host){
                    long now=time.millis();
                    if(host.until>now)throw new PackSources.Problem(host.code,host.status,host.until);
                    wait=host.nextStart-now;
                    if(wait<=0){host.nextStart=now+200;return new Permit(host.permits);}
                }
                pause(wait,deadline);
            }
        }catch(PackSources.Problem failure){if(acquired)host.permits.release();throw failure;}
    }
    PackSources.Problem failed(URI endpoint,PackSources.Problem failure){
        if(!Set.of(PackSourceException.Code.RATE_LIMITED,PackSourceException.Code.UNAVAILABLE,PackSourceException.Code.DNS,
            PackSourceException.Code.TLS,PackSourceException.Code.TIMEOUT,PackSourceException.Code.IO).contains(failure.code))return failure;
        Host host=host(endpoint);synchronized(host){
            long now=time.millis();
            if(host.until>now&&host.until==failure.retryAt&&host.status==failure.status)return failure;
            host.failures=Math.min(7,host.failures+1);
            long delay=failure.code==PackSourceException.Code.RATE_LIMITED?60_000:Math.min(60_000,500L<<(host.failures-1));
            delay+=ThreadLocalRandom.current().nextLong(201);
            host.until=Math.max(host.until,failure.retryAt>now?failure.retryAt:now+delay);
            host.code=failure.code;host.status=failure.status;
            return new PackSources.Problem(failure.code,failure.status,host.until);
        }
    }
    boolean retry(URI endpoint,PackSources.Problem failure,int attempt,long deadline)throws PackSources.Problem{
        if(attempt!=0||failure.status<500||failure.status>599)return false;
        Host host=host(endpoint);synchronized(host){
            long now=time.millis();long wait=host.until-now;
            // A long server cooldown is reported immediately. At most four retry requests per host/minute.
            if(wait>2000||wait<0)return false;
            if(now-host.retryWindow>=60_000){host.retryWindow=now;host.retries=0;}
            if(host.retries>=4)return false;
            host.retries++;
        }
        while(true){long wait; synchronized(host){wait=host.until-time.millis();}if(wait<=0)return true;pause(wait,deadline);}
    }
    void success(URI endpoint){Host host=host(endpoint);synchronized(host){if(host.until<=time.millis()){host.failures=0;host.until=0;host.code=null;host.status=0;}}}
    static final class Permit implements AutoCloseable {
        private Semaphore semaphore;
        Permit(Semaphore semaphore){this.semaphore=semaphore;}
        public synchronized void close(){if(semaphore!=null){semaphore.release();semaphore=null;}}
    }
}
