package dev.abros.rivet.core;

import org.junit.jupiter.api.Test;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.net.ssl.SSLSession;
import static org.junit.jupiter.api.Assertions.*;

class PublicHttpDeadlineTest {
    private record Response(InputStream body) implements HttpResponse<InputStream> {
        public HttpRequest request(){return HttpRequest.newBuilder(URI.create("https://example.org/file")).build();}
        public int statusCode(){return 200;}public HttpHeaders headers(){return HttpHeaders.of(Map.of(),(a,b)->true);}
        public Optional<HttpResponse<InputStream>> previousResponse(){return Optional.empty();}
        public Optional<SSLSession> sslSession(){return Optional.empty();}
        public URI uri(){return request().uri();}public HttpClient.Version version(){return HttpClient.Version.HTTP_1_1;}
    }
    private static final class Blocked extends InputStream {
        final CountDownLatch entered=new CountDownLatch(1);final AtomicInteger closes=new AtomicInteger();
        volatile boolean closed;
        public int read(){entered.countDown();while(!closed)java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));return -1;}
        public void close(){closes.incrementAndGet();closed=true;}
    }
    @org.junit.jupiter.api.BeforeEach
    void initializeHttpStack() throws Exception {
        // Cold TLS/client and request class loading can exceed the body budget on CI.
        // Initialize them on the test thread before starting the timed read.
        try (var in = PublicHttp.boundedBody(new Response(InputStream.nullInputStream()), null).body()) {
            assertEquals(-1, in.read());
        }
    }

    @Test void bodyDeadlineClosesAReadThatMakesNoProgress()throws Exception{
        var raw=new Blocked();var pool=Executors.newSingleThreadExecutor();
        try{
            var result=pool.submit(()->{try(var in=PublicHttp.boundedBody(new Response(raw),Duration.ofMillis(150)).body()){return assertThrows(SocketTimeoutException.class,()->in.read()).getMessage();}});
            assertTrue(raw.entered.await(5,TimeUnit.SECONDS), "worker never entered the blocking read");assertEquals("HTTP body deadline exceeded",result.get(2,TimeUnit.SECONDS));assertTrue(raw.closed);assertEquals(1,raw.closes.get());
        }finally{raw.close();pool.shutdownNow();}
    }
    @Test void ownerInterruptionClosesBodyAfterHeadersWithoutWaitingForSocketTimeout()throws Exception{
        var raw=new Blocked();var failure=new AtomicReference<Throwable>();
        var thread=new Thread(()->{try(var in=PublicHttp.boundedBody(new Response(raw),null).body()){in.read();}catch(Throwable error){failure.set(error);}});
        try{
            thread.start();assertTrue(raw.entered.await(5,TimeUnit.SECONDS), "worker never entered the blocking read");thread.interrupt();thread.join(2000);
            assertFalse(thread.isAlive());assertInstanceOf(InterruptedIOException.class,failure.get());assertTrue(raw.closed);assertEquals(1,raw.closes.get());
        }finally{raw.close();thread.interrupt();thread.join(2000);}
    }
    @Test void ordinaryCloseDoesNotCloseTheDelegateAgainAtDeadline()throws Exception{
        var raw=new Blocked();var in=PublicHttp.boundedBody(new Response(raw),Duration.ofMillis(100)).body();in.close();in.close();
        Thread.sleep(160);assertEquals(1,raw.closes.get());
    }
}
