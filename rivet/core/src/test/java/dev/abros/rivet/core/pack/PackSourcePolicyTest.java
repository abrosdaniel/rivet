package dev.abros.rivet.core.pack;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import dev.abros.rivet.core.Json;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import javax.net.ssl.SSLSession;
import static org.junit.jupiter.api.Assertions.*;

class PackSourcePolicyTest {
    @TempDir Path root;
    private record Reply(HttpRequest request, int statusCode, HttpHeaders headers, InputStream body) implements HttpResponse<InputStream> {
        public Optional<HttpResponse<InputStream>> previousResponse() { return Optional.empty(); }
        public Optional<SSLSession> sslSession() { return Optional.empty(); }
        public URI uri() { return request.uri(); }
        public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }
    private static Reply reply(HttpRequest request, int status, Map<String,List<String>> headers, byte[] bytes) {
        return new Reply(request,status,HttpHeaders.of(headers,(a,b)->true),new ByteArrayInputStream(bytes));
    }
    static class Clock implements PackProviderPolicy.Time {
        long current=1_000_000;
        public long millis(){return current;}
        public long nanos(){return java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(current);}
        public void pause(long millis){current+=millis;}
    }
    static class Fixture implements PackSources.Network.Sender {
        int metadataRequests,downloads;boolean notModified;
        public HttpResponse<InputStream> send(HttpRequest request) throws IOException {
            String[] parts=request.uri().getPath().split("/");boolean metadata=request.uri().getHost().startsWith("api.");
            String id=parts[metadata?3:2];byte[] file=("fixture-content-"+id).getBytes(StandardCharsets.UTF_8);
            if(!metadata){downloads++;return reply(request,200,Map.of(),file);}
            metadataRequests++;if(notModified&&request.headers().firstValue("If-None-Match").isPresent())return reply(request,304,Map.of(),new byte[0]);String hash;
            try{hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(file));}catch(Exception impossible){throw new AssertionError(impossible);}
            var body=Map.of("game_versions",List.of("1.21.1"),"loaders",List.of("neoforge"),"files",List.of(Map.of("primary",true,"filename",id+".jar","size",file.length,
                "url","https://cdn.modrinth.com/data/"+id+"/versions/v1/"+id+".jar","hashes",Map.of("sha512",hash))));
            return reply(request,200,Map.of("ETag",List.of("\""+id+"\"")),Json.GSON.toJson(body).getBytes(StandardCharsets.UTF_8));
        }
    }
    private static List<UnmodifiableConfig> rows(int count){
        var toml=new StringBuilder();for(int n=0;n<count;n++)toml.append("[[mods]]\nurl='https://modrinth.com/mod/mod").append(n).append("/version/v1'\n");
        return new TomlParser().parse(toml.toString()).get("mods");
    }
    @Test void hundredAndFiveHundredSourcesColdAndWarm() throws Exception {
        for(int count:List.of(100,500)){
            var fixture=new Fixture();var sources=new PackSources(new PackSources.Network(fixture,new PackProviderPolicy(new Clock())),key->null);
            var cache=root.toRealPath().resolve("cache"+count);var rows=rows(count);
            sources.resolve(rows,"CF_KEY",cache,"1.21.1");assertEquals(count,fixture.metadataRequests);assertEquals(count,fixture.downloads);
            sources.resolve(rows,"CF_KEY",cache,"1.21.1");
            System.out.println("Builder source requests: sources="+count+" coldMetadata="+count+" warmMetadata="+(fixture.metadataRequests-count)+" coldDownloads="+count+" warmDownloads="+(fixture.downloads-count));
            assertEquals(count,fixture.metadataRequests);assertEquals(count,fixture.downloads);
        }
    }

    @Test void warmCheckStillDetectsTamperedObjectsAndRevalidatesWithEtag()throws Exception{
        var clock=new Clock();var fixture=new Fixture();fixture.notModified=true;
        var sources=new PackSources(new PackSources.Network(fixture,new PackProviderPolicy(clock)),key->null);
        var cache=root.toRealPath().resolve("cache");var input=rows(1);
        sources.resolve(input,"CF_KEY",cache,"1.21.1");Path object;try(var paths=Files.list(cache)){object=paths.findFirst().orElseThrow();}
        Files.writeString(object,"corrupted object");sources.resolve(input,"CF_KEY",cache,"1.21.1");
        assertEquals(1,fixture.metadataRequests);assertEquals(2,fixture.downloads);assertEquals("fixture-content-mod0",Files.readString(object));
        clock.current+=600_001;sources.resolve(input,"CF_KEY",cache,"1.21.1");assertEquals(2,fixture.metadataRequests);assertEquals(2,fixture.downloads);
        sources.resolve(input,"CF_KEY",cache,"1.21.1",true);assertEquals(3,fixture.metadataRequests);assertEquals(2,fixture.downloads);
    }
    @Test void notFoundHasShortTtlAndForceRefreshDoesNotHideRecovery()throws Exception{
        var clock=new Clock();var fixture=new Fixture();int[] attempts={0};boolean[] missing={true};
        var sources=new PackSources(new PackSources.Network(request->{if(request.uri().getHost().startsWith("api.")){attempts[0]++;if(missing[0])return reply(request,404,Map.of(),new byte[0]);}return fixture.send(request);},new PackProviderPolicy(clock)),key->null);
        var cache=root.toRealPath().resolve("cache");var input=rows(1);
        for(int n=0;n<3;n++)assertEquals(PackSourceException.Code.NOT_FOUND,assertThrows(PackSourceException.class,()->sources.resolve(input,"CF_KEY",cache,"1.21.1")).failures().getFirst().code());
        assertEquals(1,attempts[0]);assertThrows(PackSourceException.class,()->sources.resolve(input,"CF_KEY",cache,"1.21.1",true));assertEquals(2,attempts[0]);
        missing[0]=false;clock.current+=15_001;assertEquals(1,sources.resolve(input,"CF_KEY",cache,"1.21.1").size());assertEquals(3,attempts[0]);
    }
    @Test void invalidJsonOrSchemaNeverBecomeSuccessfulCacheEntries()throws Exception{
        for(String bad:List.of("{broken", "{}")){
            var clock=new Clock();var fixture=new Fixture();boolean[] broken={true};int[] requests={0};
            var sources=new PackSources(new PackSources.Network(request->{if(request.uri().getHost().startsWith("api.")){requests[0]++;if(broken[0])return reply(request,200,Map.of(),bad.getBytes(StandardCharsets.UTF_8));}return fixture.send(request);},new PackProviderPolicy(clock)),key->null);
            var cache=root.toRealPath().resolve("cache"+bad.length());var input=rows(1);
            assertThrows(PackSourceException.class,()->sources.resolve(input,"CF_KEY",cache,"1.21.1"));assertThrows(PackSourceException.class,()->sources.resolve(input,"CF_KEY",cache,"1.21.1"));assertEquals(2,requests[0]);
            broken[0]=false;assertEquals(1,sources.resolve(input,"CF_KEY",cache,"1.21.1").size());assertEquals(3,requests[0]);
        }
    }
    @Test void sharedProviderCooldownAppliesToOtherVersionsAndForceRefresh()throws Exception{
        var clock=new Clock();var policy=new PackProviderPolicy(clock);int[] requests={0};var fixture=new Fixture();boolean[] limited={true};
        PackSources.Network.Sender send=request->{requests[0]++;return limited[0]?reply(request,429,Map.of("Retry-After",List.of("60")),new byte[0]):fixture.send(request);};
        var first=new PackSources(new PackSources.Network(send,policy),key->null);var second=new PackSources(new PackSources.Network(send,policy),key->null);
        var cache=root.toRealPath().resolve("cache");
        var failure=assertThrows(PackSourceException.class,()->first.resolve(rows(1),"CF_KEY",cache,"1.21.1"));assertEquals(429,failure.failures().getFirst().status());
        for(int n=0;n<5;n++)assertThrows(PackSourceException.class,()->second.resolve(rows(2),"CF_KEY",cache,"1.21.1",true));assertEquals(1,requests[0]);
        limited[0]=false;clock.current+=60_001;assertEquals(1,second.resolve(rows(1),"CF_KEY",cache,"1.21.1").size());assertEquals(3,requests[0]);
    }
    @Test void transientRetryIsBoundedAndLong503CooldownDoesNotRetryEarly()throws Exception{
        var clock=new Clock();var policy=new PackProviderPolicy(clock);var fixture=new Fixture();int[] requests={0};
        var sources=new PackSources(new PackSources.Network(request->{if(request.uri().getHost().startsWith("api.")&&++requests[0]==1)return reply(request,503,Map.of(),new byte[0]);return fixture.send(request);},policy),key->null);
        assertEquals(1,sources.resolve(rows(1),"CF_KEY",root.toRealPath().resolve("cache"),"1.21.1").size());assertEquals(2,requests[0]);
        int[] limited={0};var other=new PackSources(new PackSources.Network(request->{limited[0]++;return reply(request,503,Map.of("Retry-After",List.of("3600")),new byte[0]);},new PackProviderPolicy(clock)),key->null);
        var failure=assertThrows(PackSourceException.class,()->other.resolve(rows(1),"CF_KEY",root.toRealPath().resolve("other"),"1.21.1"));
        assertEquals(PackSourceException.Code.UNAVAILABLE,failure.failures().getFirst().code());assertEquals(1,limited[0]);assertTrue(failure.failures().getFirst().retryAt()>=clock.current+3_600_000);
    }
    @Test void curseforgeCredentialsNeverReachTheFileCdn()throws Exception{
        var clock=new Clock();String key="private-api-key";int[] requests={0};
        var network=new PackSources.Network(request->{requests[0]++;assertEquals(key,request.headers().firstValue("x-api-key").orElse(""));return reply(request,200,Map.of(),"{}".getBytes());},new PackProviderPolicy(clock));
        network.json("https://api.curseforge.com/v1/mods/1/files/2",key);assertEquals(1,requests[0]);
        var cdn=new PackSources.Network(request->{assertTrue(request.headers().firstValue("x-api-key").isEmpty());return reply(request,200,Map.of(),new byte[]{1});},new PackProviderPolicy(clock));
        cdn.download("https://edge.forgecdn.net/files/1/2/mod.jar",key,root.resolve("mod.jar"),1);
    }

    @Test void totalRetriesAreSharedAcrossRepeatedChecksWithinOneMinute()throws Exception{
        var clock=new Clock();int[] requests={0};var network=new PackSources.Network(request->{int n=++requests[0];return reply(request,n%2==1?503:200,Map.of(),"{}".getBytes());},new PackProviderPolicy(clock));
        for(int n=0;n<20;n++){
            try{network.json("https://api.modrinth.com/v2/project/mod0/version/v1","");}catch(PackSources.Problem failure){assertEquals(503,failure.status);}
            clock.current+=1000;
        }
        assertEquals(24,requests[0]); // Twenty operations can spend only four shared retry permits.
    }
    @Test void failedRefreshInvalidatesFreshnessAndNeverReportsOutageAsNoMatch()throws Exception{
        var clock=new Clock();var fixture=new Fixture();boolean[] unavailable={false};int[] metadata={0};
        var sources=new PackSources(new PackSources.Network(request->{if(request.uri().getHost().startsWith("api.")){metadata[0]++;if(unavailable[0])return reply(request,503,Map.of("Retry-After",List.of("60")),new byte[0]);}return fixture.send(request);},new PackProviderPolicy(clock)),key->null);
        var cache=root.toRealPath().resolve("cache");sources.resolve(rows(1),"CF_KEY",cache,"1.21.1");unavailable[0]=true;
        var refreshed=assertThrows(PackSourceException.class,()->sources.resolve(rows(1),"CF_KEY",cache,"1.21.1",true));assertEquals(PackSourceException.Code.UNAVAILABLE,refreshed.failures().getFirst().code());
        var again=assertThrows(PackSourceException.class,()->sources.resolve(rows(1),"CF_KEY",cache,"1.21.1"));assertEquals(PackSourceException.Code.UNAVAILABLE,again.failures().getFirst().code());assertEquals(2,metadata[0]);
    }
    @Test void metadataCacheEvictsOldEntriesInsteadOfGrowingWithPackEdits()throws Exception{
        var clock=new Clock();var fixture=new Fixture();var sources=new PackSources(new PackSources.Network(fixture,new PackProviderPolicy(clock)),key->null);
        var cache=root.toRealPath().resolve("cache");sources.resolve(rows(512),"CF_KEY",cache,"1.21.1");
        var extra=rows(513).subList(512,513);sources.resolve(extra,"CF_KEY",cache,"1.21.1");sources.resolve(rows(1),"CF_KEY",cache,"1.21.1");
        assertEquals(514,fixture.metadataRequests);assertEquals(513,fixture.downloads);
    }
    @Test void metadataByteBudgetEvictsOversizedEntriesWithoutCachingMalformedResponses()throws Exception{
        var clock=new Clock();var fixture=new Fixture();String padding="x".repeat(1024*1024);
        var sources=new PackSources(new PackSources.Network(request->{var response=fixture.send(request);if(!request.uri().getHost().startsWith("api."))return response;
            byte[] body;try(var in=response.body()){body=in.readAllBytes();}var value=Json.parse(new String(body,StandardCharsets.UTF_8));value.addProperty("description",padding);return reply(request,200,Map.of(),Json.GSON.toJson(value).getBytes(StandardCharsets.UTF_8));
        },new PackProviderPolicy(clock)),key->null);
        var cache=root.toRealPath().resolve("cache");sources.resolve(rows(20),"CF_KEY",cache,"1.21.1");sources.resolve(rows(1),"CF_KEY",cache,"1.21.1");
        assertEquals(21,fixture.metadataRequests);assertEquals(20,fixture.downloads);
    }
    @Test void concurrentChecksOfSameSourceShareValidatedMetadataWork()throws Exception{
        var fixture=new Fixture();var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        var sources=new PackSources(new PackSources.Network(request->{if(request.uri().getHost().startsWith("api.")){entered.countDown();try{if(!release.await(2,java.util.concurrent.TimeUnit.SECONDS))throw new IOException("Fixture timed out");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new InterruptedIOException();}}return fixture.send(request);}),key->null);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);var cache=root.toRealPath().resolve("cache");
        try{
            var first=pool.submit(()->sources.resolve(rows(1),"CF_KEY",cache,"1.21.1"));assertTrue(entered.await(1,java.util.concurrent.TimeUnit.SECONDS));
            var second=pool.submit(()->sources.resolve(rows(1),"CF_KEY",cache,"1.21.1"));release.countDown();
            assertEquals(1,first.get(3,java.util.concurrent.TimeUnit.SECONDS).size());assertEquals(1,second.get(3,java.util.concurrent.TimeUnit.SECONDS).size());assertEquals(1,fixture.metadataRequests);
        }finally{release.countDown();pool.shutdownNow();}
    }
}
