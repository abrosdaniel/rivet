package dev.abros.rivet.core.pack;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.Messages;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import javax.net.ssl.*;
import static org.junit.jupiter.api.Assertions.*;

class PackSourceDiagnosticsTest {
    @TempDir Path root;
    private static final String SOURCE = "https://modrinth.com/mod/sample/version/v1";
    private static final byte[] FILE = "fixture".getBytes(StandardCharsets.UTF_8);
    private static final String SECRET = "never-log-this-secret";
    @BeforeEach void canonical() throws Exception { root = root.toRealPath(); }

    private record Reply(HttpRequest request, int statusCode, HttpHeaders headers, InputStream body) implements HttpResponse<InputStream> {
        public Optional<HttpResponse<InputStream>> previousResponse() { return Optional.empty(); }
        public Optional<SSLSession> sslSession() { return Optional.empty(); }
        public URI uri() { return request.uri(); }
        public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }
    private static Reply reply(HttpRequest request, int status, Map<String,List<String>> headers, byte[] bytes) {
        return new Reply(request, status, HttpHeaders.of(headers, (a,b)->true), new ByteArrayInputStream(bytes));
    }
    private static Reply reply(HttpRequest request, int status, String body) {
        return reply(request,status,Map.of(),body.getBytes(StandardCharsets.UTF_8));
    }
    private static String metadata(String loader) throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(FILE));
        return Json.GSON.toJson(Map.of("game_versions",List.of("1.21.1"),"loaders",List.of(loader),"files",List.of(Map.of(
            "primary",true,"filename","sample.jar","size",FILE.length,"url","https://cdn.modrinth.com/data/p1/versions/v1/sample.jar","hashes",Map.of("sha512",hash)))));
    }
    private static String row(String url, String component) {
        return "[[mods]]\nurl='"+url+"'\n"+(component.isEmpty()?"":"component='"+component+"'\n");
    }
    private static List<UnmodifiableConfig> rows(String toml) { return new TomlParser().parse(toml).get("mods"); }
    private PackSourceException failure(String toml, PackSources.Network.Sender sender) {
        return assertThrows(PackSourceException.class,()->new PackSources(new PackSources.Network(sender),k->null)
            .resolve(rows(toml),"CF_KEY",root.resolve("cache"),"1.21.1"));
    }
    private void assertSecretAbsent(PackSourceException error) {
        assertFalse(error.getMessage().contains(SECRET));assertFalse(error.summary().contains(SECRET));
        var trace = new StringWriter();error.printStackTrace(new PrintWriter(trace));assertFalse(trace.toString().contains(SECRET));
        assertNull(error.getCause());
    }

    @Test void metadata404NamesOriginalSourceComponentAndEntryAndClosesUnreadBody() {
        int[] closed={0};
        var error=failure(row(SOURCE,"visuals"),request->new Reply(request,404,HttpHeaders.of(Map.of(),(a,b)->true),new ByteArrayInputStream(SECRET.getBytes()){
            @Override public int read(byte[] b,int o,int l){fail("Error response body must not be read");return -1;}
            @Override public void close(){closed[0]++;}
        }));
        var first=error.failures().getFirst();assertEquals(PackSourceException.Stage.METADATA,first.stage());
        assertEquals(PackSourceException.Code.NOT_FOUND,first.code());assertEquals(404,first.status());
        assertEquals(SOURCE,first.source());assertEquals("visuals",first.component());assertEquals(1,first.entry());
        assertTrue(error.summary().contains(error.diagnosticId()));assertTrue(error.summary().contains("visuals (mods[1])"));
        assertTrue(error.summary().contains(SOURCE));assertEquals(1,closed[0]);assertSecretAbsent(error);
    }
    @Test void file404IsDistinctFromMetadata404AndIncludesSourceWithoutComponent() throws Exception {
        String meta=metadata("neoforge");int[] calls={0};
        var error=failure(row(SOURCE,""),request->{calls[0]++;return reply(request,request.uri().getHost().startsWith("api.")?200:404,request.uri().getHost().startsWith("api.")?meta:SECRET);});
        assertEquals(2,calls[0]);assertEquals(PackSourceException.Stage.DOWNLOAD,error.failures().getFirst().stage());
        assertEquals(404,error.failures().getFirst().status());assertEquals("https://cdn.modrinth.com/data/p1/versions/v1/sample.jar",error.failures().getFirst().endpoint());assertTrue(error.getMessage().contains(error.failures().getFirst().endpoint()));assertTrue(error.summary().contains("mods[1]"));
        assertEquals(SOURCE,error.failures().getFirst().source());assertSecretAbsent(error);
        try(var files=Files.list(root.resolve("cache"))){assertEquals(0,files.count());}
    }
    @Test void independentMetadataFailuresAggregateBeforeAnyDownloadAndStayBounded() {
        int[] calls={0};String toml="";for(int n=1;n<=12;n++)toml+=row(SOURCE.replace("sample","sample"+n),"");
        var error=failure(toml,request->{calls[0]++;return reply(request,404,SECRET);});
        assertEquals(8,calls[0]);assertEquals(8,error.failures().size());assertFalse(error.complete());
        assertEquals(8,error.failures().getLast().entry());assertSecretAbsent(error);
    }
    @Test void validMetadataDoesNotStartDownloadsWhenAnotherSourceFails() throws Exception {
        String meta=metadata("neoforge");int[] calls={0};
        var error=failure(row(SOURCE.replace("sample","missing"),"")+row(SOURCE,""),request->{calls[0]++;
            assertEquals("api.modrinth.com",request.uri().getHost());
            return reply(request,request.uri().getPath().contains("missing")?404:200,request.uri().getPath().contains("missing")?SECRET:meta);
        });
        assertEquals(2,calls[0]);assertEquals(1,error.failures().size());assertTrue(error.complete());
    }
    @Test void retryHeadersDistinguishRateLimitsFromUnavailableAndDoNotRetryOrScanMore() {
        for(int status:List.of(429,503,403)){
            int[] calls={0};long before=System.currentTimeMillis();
            var error=failure(row(SOURCE,"")+row(SOURCE.replace("sample","other"),""),request->{calls[0]++;return reply(request,status,Map.of("Retry-After",List.of("60")),SECRET.getBytes());});
            var first=error.failures().getFirst();assertEquals(status,first.status());
            assertEquals(status==503?PackSourceException.Code.UNAVAILABLE:PackSourceException.Code.RATE_LIMITED,first.code());
            assertTrue(first.retryAt()>=before+59_000);assertTrue(first.retryAt()<=System.currentTimeMillis()+60_000);
            assertEquals(1,calls[0]);assertFalse(error.complete());assertSecretAbsent(error);
        }
    }
    @Test void retryDateResetAndMalformedValuesAreSafe() {
        long future=System.currentTimeMillis()+120_000;
        var date=DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(future).atZone(ZoneOffset.UTC));
        assertTrue(PackSources.Network.retryAt(HttpHeaders.of(Map.of("Retry-After",List.of(date)),(a,b)->true))>=future-1000);
        assertTrue(PackSources.Network.retryAt(HttpHeaders.of(Map.of("X-RateLimit-Remaining",List.of("0"),"X-RateLimit-Reset",List.of(Long.toString(future/1000))),(a,b)->true))>=future-1000);
        long before=System.currentTimeMillis();
        long distant=PackSources.Network.retryAt(HttpHeaders.of(Map.of("Retry-After",List.of("172800")),(a,b)->true));
        assertTrue(distant>=before+172_800_000);assertTrue(distant<=System.currentTimeMillis()+172_800_000);
        for(String value:List.of(SECRET,"-30","999999999999999999999999999"))
            assertEquals(0,PackSources.Network.retryAt(HttpHeaders.of(Map.of("Retry-After",List.of(value)),(a,b)->true)));
    }
    @Test void transportFailuresClassifyWithoutKeepingMessagesOrCauses() {
        var errors=List.of(new UnknownHostException(SECRET),new SSLHandshakeException(SECRET),new SocketTimeoutException(SECRET),
            new HttpTimeoutException(SECRET),new org.apache.hc.core5.http.ConnectionRequestTimeoutException(SECRET),new InterruptedIOException(SECRET),new ConnectException(SECRET),new IOException(SECRET));
        var codes=List.of(PackSourceException.Code.DNS,PackSourceException.Code.TLS,PackSourceException.Code.TIMEOUT,
            PackSourceException.Code.TIMEOUT,PackSourceException.Code.TIMEOUT,PackSourceException.Code.CANCELLED,PackSourceException.Code.UNAVAILABLE,PackSourceException.Code.IO);
        for(int n=0;n<errors.size();n++){
            IOException cause=errors.get(n);int[] calls={0};
            var error=failure(row(SOURCE,"")+row(SOURCE.replace("sample","second"),""),request->{calls[0]++;throw cause;});
            assertEquals(codes.get(n),error.failures().getFirst().code());assertEquals(1,calls[0]);assertSecretAbsent(error);
        }
        var wrapped=failure(row(SOURCE,""),request->{throw new IOException(SECRET,new SSLException(SECRET));});
        assertEquals(PackSourceException.Code.TLS,wrapped.failures().getFirst().code());assertSecretAbsent(wrapped);
    }
    @Test void cancellationNeverStartsNetworkRequest() {
        Thread.currentThread().interrupt();
        try{
            var error=failure(row(SOURCE,""),request->{fail("Cancelled operation must not start a request");return null;});
            assertEquals(PackSourceException.Code.CANCELLED,error.failures().getFirst().code());assertTrue(Thread.currentThread().isInterrupted());
        }finally{Thread.interrupted();}
    }
    @Test void invalidJsonUnsupportedVersionTruncatedFileAndHashMismatchAreDistinct() throws Exception {
        String valid=metadata("neoforge"),wrongLoader=metadata("fabric");
        var malformed=failure(row(SOURCE,""),request->reply(request,200,"{\"secret\":\""+SECRET));
        assertEquals(PackSourceException.Code.METADATA,malformed.failures().getFirst().code());assertSecretAbsent(malformed);
        var unsupported=failure(row(SOURCE,""),request->reply(request,200,wrongLoader));
        assertEquals(PackSourceException.Code.UNSUPPORTED,unsupported.failures().getFirst().code());
        var shortFile=failure(row(SOURCE,""),request->reply(request,200,request.uri().getHost().startsWith("api.")?valid:"bad"));
        assertEquals(PackSourceException.Code.FILE,shortFile.failures().getFirst().code());assertEquals(PackSourceException.Stage.DOWNLOAD,shortFile.failures().getFirst().stage());
        var badHash=failure(row(SOURCE,""),request->reply(request,200,request.uri().getHost().startsWith("api.")?valid:"changed"));
        assertEquals(PackSourceException.Code.HASH,badHash.failures().getFirst().code());assertEquals(PackSourceException.Stage.VERIFY,badHash.failures().getFirst().stage());
    }
    @Test void configurationAndMetadataReasonsRemainActionable() throws Exception {
        String meta=metadata("neoforge");
        var unknown=failure(row(SOURCE,"")+"unused='value'\n",request->{fail("Invalid fields must fail before network");return null;});
        assertEquals(PackSourceException.Reason.UNKNOWN_SETTING,unknown.failures().getFirst().reason());
        var duplicate=failure(row(SOURCE,"")+row(SOURCE.replace("sample","another"),""),request->reply(request,200,meta));
        assertEquals(PackSourceException.Reason.DUPLICATE_FILE,duplicate.failures().getFirst().reason());
        var badHash=Json.parse(meta);badHash.getAsJsonArray("files").get(0).getAsJsonObject().getAsJsonObject("hashes").addProperty("sha512",SECRET);
        var hash=failure(row(SOURCE,""),request->reply(request,200,Json.GSON.toJson(badHash)));
        assertEquals(PackSourceException.Reason.HASH,hash.failures().getFirst().reason());assertSecretAbsent(hash);
        var hostileUrl=meta.replace("https://cdn.modrinth.com/data/p1/versions/v1/sample.jar","https://private.invalid/"+SECRET);
        var download=failure(row(SOURCE,""),request->reply(request,200,hostileUrl));
        assertEquals(PackSourceException.Reason.DOWNLOAD_URL,download.failures().getFirst().reason());assertSecretAbsent(download);
    }
    @Test void unsafeUrlsAndProviderBodiesCannotLeakToDiagnostics() {
        for(String url:List.of(SOURCE+"?token="+SECRET+"#"+SECRET,"https://user:"+SECRET+"@modrinth.com/mod/sample/version/v1","https://example.org/"+SECRET)){
            var error=failure(row(url,""),request->{fail("Invalid source must not make requests");return null;});
            assertEquals(PackSourceException.Code.CONFIGURATION,error.failures().getFirst().code());assertSecretAbsent(error);
        }
        assertEquals("https://cdn.modrinth.com/data/p1/versions/v1/sample.jar",PackSourceException.safeSource("https://user:"+SECRET+"@cdn.modrinth.com/data/p1/versions/v1/sample.jar?token="+SECRET));
        assertEquals("https://api.curseforge.com/v1/mods/search",PackSourceException.safeSource("https://api.curseforge.com/v1/mods/search?token="+SECRET));
        assertEquals("[invalid URL]",PackSourceException.safeSource("https://modrinth.com/\n"+SECRET));
    }
    @Test void failedCheckOrPublishKeepsActivePublicationAndNoStagedSnapshot() throws Exception {
        String meta=metadata("neoforge");int[] state={0};
        var sources=new PackSources(new PackSources.Network(request->reply(request,state[0]==0?404:200,
            state[0]==0?SECRET:request.uri().getHost().startsWith("api.")?meta:"changed")),k->null);
        var publisher=new PackPublisher(root.resolve("source"),root.resolve("data"),sources);
        Files.writeString(root.resolve("source/pack.toml"),"");var active=publisher.prepare("1.21.1","21.1.250");publisher.activate(active,false);
        byte[] pointer=Files.readAllBytes(root.resolve("data/current.json"));
        Files.writeString(root.resolve("source/pack.toml"),row(SOURCE,"")+row(SOURCE.replace("sample","other"),""));
        var error=assertThrows(PackSourceException.class,()->publisher.activate(publisher.prepare("1.21.1","21.1.250"),false));
        assertEquals(2,error.failures().size());assertEquals(active.hash(),publisher.current().hash());assertArrayEquals(pointer,Files.readAllBytes(root.resolve("data/current.json")));
        state[0]=1;Files.writeString(root.resolve("source/pack.toml"),row(SOURCE,""));
        assertEquals(PackSourceException.Code.HASH,assertThrows(PackSourceException.class,()->publisher.prepare("1.21.1","21.1.250",true)).failures().getFirst().code());
        assertEquals(active.hash(),publisher.current().hash());assertArrayEquals(pointer,Files.readAllBytes(root.resolve("data/current.json")));
    }
    @Test void messagesResolveInBothLocalesAndRemainCapturedAcrossWorkerScope() {
        PackSourceException error=failure(row(SOURCE,""),request->reply(request,404,SECRET));String[] translated={null};Runnable worker;
        try(var locale=Messages.locale("en_us")){worker=Messages.capture(()->translated[0]=error.getMessage());}
        try(var locale=Messages.locale("ru_ru")){worker.run();assertTrue(error.getMessage().contains("Источник не найден"));}
        assertTrue(translated[0].contains("Source not found"));assertFalse(translated[0].contains("rivet.core.pack_source_"));
        for(String language:List.of("ru_ru","en_us"))try(var locale=Messages.locale(language)){
            for(var stage:PackSourceException.Stage.values())for(var code:PackSourceException.Code.values())for(var reason:PackSourceException.Reason.values()){
                var failure=new PackSourceException.Failure(1,"",SOURCE,stage,code,404,0,"",reason,"");
                assertFalse(failure.message().contains("rivet.core.pack_source_"),language+" "+stage+" "+code+" "+reason);
            }
        }
    }
}
