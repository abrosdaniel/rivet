package dev.abros.rivet.core.pack;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.google.gson.*;
import dev.abros.rivet.core.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** Exact provider files, resolved only on explicit preparation. Credentials never enter a publication. */
public final class PackSources {
 interface Transport {
  JsonObject json(String url,String key)throws IOException;
  void download(String url,String key,Path target,long size)throws IOException;
  default Metadata metadata(String url,String key,String etag)throws IOException{return new Metadata(json(url,key),"",false);}
 }
 record Metadata(JsonObject value,String etag,boolean notModified){}
 record Resolved(String path,Path file,String component,String url){}
 private final Transport transport;
 private final java.util.function.Function<String,String> environment;
 private final java.util.function.LongSupplier now;
 private final java.util.concurrent.locks.ReentrantLock metadataLock=new java.util.concurrent.locks.ReentrantLock();
 private final LinkedHashMap<CacheKey,Cached> metadataCache=new LinkedHashMap<>(16,0.75f,true);
 private long metadataBytes;
 private record CacheKey(String source,String credentialHash,String minecraft){}
 private record Cached(Source source,Map<String,Metadata> responses,Problem failure,String endpoint,long expires,long bytes){}

 public PackSources(){this(new Network(),System::getenv);}
 PackSources(Transport transport,java.util.function.Function<String,String> environment){this(transport,environment,transport instanceof Network network?network.policy.time::millis:System::currentTimeMillis);}
 PackSources(Transport transport,java.util.function.Function<String,String> environment,java.util.function.LongSupplier now){this.transport=transport;this.environment=environment;this.now=now;}
 List<Resolved> resolve(List<UnmodifiableConfig> rows,String keyEnv,Path cache,String minecraft)throws IOException{return resolve(rows,keyEnv,cache,minecraft,false);}
 List<Resolved> resolve(List<UnmodifiableConfig> rows,String keyEnv,Path cache,String minecraft,boolean refresh)throws IOException{
  if(rows.size()>512)throw new IOException(dev.abros.rivet.core.Messages.text("rivet.core.the_pack_contains_over_512_mod_d7424572"));
  PackPublisher.safe(cache);Files.createDirectories(cache);
  var ready=new ArrayList<Prepared>();var seen=new HashSet<String>();var errors=new ArrayList<PackSourceException.Failure>();
  long deadline=Long.MAX_VALUE;int entry=0;
  for(var row:rows){
   if(!errors.isEmpty()&&(errors.size()==8||System.nanoTime()>=deadline))throw new PackSourceException(errors,false);
   var context=new Context(++entry,row);
   try{cancelled();Source source=metadata(row,keyEnv,minecraft,seen,context,refresh);ready.add(new Prepared(context,source));}
   catch(IOException|RuntimeException error){
    var failure=context.failure(error);errors.add(failure);
    if(errors.size()==1)deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
    if(!independent(failure.code()))throw new PackSourceException(errors,entry==rows.size());
   }
  }
  if(!errors.isEmpty())throw new PackSourceException(errors,true);
  var out=new ArrayList<Resolved>();
  for(var prepared:ready){
   var context=prepared.context();var source=prepared.source();
   try{
    cancelled();context.stage=PackSourceException.Stage.VERIFY;
    Path target=cache.resolve(source.hash().toLowerCase(Locale.ROOT));PackPublisher.safe(target);
    if(!Files.isRegularFile(target)||Files.size(target)!=source.size()||!digest(target,source.algorithm()).equalsIgnoreCase(source.hash())){
     Path tmp=Files.createTempFile(cache,"download-",".tmp");try{
      context.stage=PackSourceException.Stage.DOWNLOAD;context.endpoint=source.url();transport.download(source.url(),source.key(),tmp,source.size());
      context.stage=PackSourceException.Stage.VERIFY;
      if(Files.size(tmp)!=source.size())throw new Problem(PackSourceException.Code.FILE);
      if(!digest(tmp,source.algorithm()).equalsIgnoreCase(source.hash()))throw new Problem(PackSourceException.Code.HASH);
      Json.move(tmp,target);
     }finally{Files.deleteIfExists(tmp);}
    }
    out.add(new Resolved("mods/"+source.name(),target,context.component,source.url()));
   }catch(IOException|RuntimeException error){throw new PackSourceException(List.of(context.failure(error)),prepared==ready.getLast());}
  }
  return List.copyOf(out);
 }
 private Source metadata(UnmodifiableConfig row,String keyEnv,String minecraft,Set<String> seen,Context context,boolean refresh)throws IOException{
  for(var entry:row.entrySet())if(!Set.of("url","component").contains(entry.getKey()))throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.UNKNOWN_SETTING);
  string(row,"component","");String url=string(row,"url","");URI uri;
  try{uri=Remote.https(url);}catch(IllegalArgumentException invalid){throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.VERSION_LINK);}
  if(uri.getQuery()!=null||uri.getPort()!=-1)throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.VERSION_LINK);
  String key="";
  if(Set.of("curseforge.com","www.curseforge.com").contains(uri.getHost())){
   if(!uri.getPath().matches("/minecraft/mc-mods/[A-Za-z0-9._+\\-]{1,128}/files/[1-9][0-9]{0,9}"))throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.VERSION_LINK);
   if(!keyEnv.matches("[A-Za-z_][A-Za-z0-9_]{0,127}"))throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.KEY_ENV);
   context.setting=keyEnv;key=environment.apply(keyEnv);
   if(key==null||key.isBlank()||key.length()>4096||!key.chars().allMatch(ch->ch>=33&&ch<=126))throw new Problem(PackSourceException.Code.CREDENTIALS);
   context.setting="";
  }
  var cacheKey=new CacheKey(url,Hashes.sha256(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)),minecraft);
  long waitUntil=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
  try{
   while(!metadataLock.tryLock(100,java.util.concurrent.TimeUnit.MILLISECONDS)){cancelled();if(System.nanoTime()>=waitUntil)throw new Problem(PackSourceException.Code.TIMEOUT);}
  }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new Problem(PackSourceException.Code.CANCELLED);}
  try{
   cancelled();Cached cached=metadataCache.get(cacheKey);Source source;
   if(!refresh&&cached!=null&&cached.expires()>now.getAsLong()){
    context.stage=PackSourceException.Stage.METADATA;context.endpoint=cached.endpoint();
    if(cached.failure()!=null)throw cached.failure();source=cached.source().authenticated(key);
   }else{
    if(refresh&&cached!=null)putCached(cacheKey,new Cached(cached.source(),cached.responses(),cached.failure(),cached.endpoint(),0,cached.bytes()));
    var memo=new MetadataMemo(cached==null?Map.of():cached.responses());
    try{
     source=readMetadata(row,key,minecraft,context,memo);
     long bytes=memo.responses.values().stream().mapToLong(value->value.value().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum();
     putCached(cacheKey,new Cached(source.authenticated(""),Map.copyOf(memo.responses),null,context.endpoint,now.getAsLong()+600_000,bytes));
    }catch(Problem failure){
     if(failure.code==PackSourceException.Code.NOT_FOUND)putCached(cacheKey,new Cached(null,Map.of(),failure,context.endpoint,now.getAsLong()+15_000,0));
     else if(Set.of(PackSourceException.Code.METADATA,PackSourceException.Code.UNSUPPORTED,PackSourceException.Code.ACCESS_DENIED,PackSourceException.Code.CONFIGURATION).contains(failure.code))removeCached(cacheKey);
     throw failure;
    }catch(IOException|RuntimeException failure){removeCached(cacheKey);throw failure;}
   }
   if(!seen.add(SafePaths.key("mods/"+source.name())))throw new Problem(PackSourceException.Code.METADATA,PackSourceException.Reason.DUPLICATE_FILE);
   return source;
  }finally{metadataLock.unlock();}
 }
 private void removeCached(CacheKey key){var old=metadataCache.remove(key);if(old!=null)metadataBytes-=old.bytes();}
 private void putCached(CacheKey key,Cached value){
  removeCached(key);
  metadataCache.put(key,value);metadataBytes+=value.bytes();
  while(metadataCache.size()>512||metadataBytes>16L*1024*1024){var entry=metadataCache.entrySet().iterator();metadataBytes-=entry.next().getValue().bytes();entry.remove();}
 }
 private final class MetadataMemo {
  final Map<String,Metadata> previous,responses=new LinkedHashMap<>();
  MetadataMemo(Map<String,Metadata> previous){this.previous=previous;}
  JsonObject json(String url,String key)throws IOException{
   var old=previous.get(url);var fetched=transport.metadata(url,key,old==null?"":old.etag());
   Metadata value=fetched.notModified()?old:fetched;
   if(value==null||value.value()==null)throw new Problem(PackSourceException.Code.METADATA);
   value=new Metadata(value.value().deepCopy(),value.etag(),false);responses.put(url,value);return value.value();
  }
 }
 private Source readMetadata(UnmodifiableConfig row,String key,String minecraft,Context context,MetadataMemo memo)throws IOException{
   for(var e:row.entrySet())if(!Set.of("url","component").contains(e.getKey()))throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.UNKNOWN_SETTING);
   string(row,"component","");String url=string(row,"url","");URI uri;
   try{uri=Remote.https(url);}catch(IllegalArgumentException e){throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.VERSION_LINK);}
   if(uri.getQuery()!=null||uri.getPort()!=-1)throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.VERSION_LINK);
   var parts=uri.getPath().split("/");Source source;
   if(uri.getHost().equals("modrinth.com")&&parts.length==5&&parts[1].equals("mod")&&parts[3].equals("version")){
    token(parts[2]);token(parts[4]);
    context.stage=PackSourceException.Stage.METADATA;context.endpoint="https://api.modrinth.com/v2/project/"+parts[2]+"/version/"+parts[4];var version=memo.json(context.endpoint,"");
    if(!contains(version,"game_versions",minecraft)||!contains(version,"loaders","neoforge"))throw new Problem(PackSourceException.Code.UNSUPPORTED);
    var files=version.getAsJsonArray("files");var primary=new ArrayList<JsonObject>();for(var f:files)if(f.getAsJsonObject().get("primary").getAsBoolean())primary.add(f.getAsJsonObject());
    if(primary.size()!=1)throw new Problem(PackSourceException.Code.METADATA,PackSourceException.Reason.PRIMARY_FILE);
    var file=primary.getFirst();source=new Source(Json.str(file,"filename"),Json.str(file,"url"),file.get("size").getAsLong(),"SHA-512",Json.str(file.getAsJsonObject("hashes"),"sha512"),"");
   }else if(Set.of("www.curseforge.com","curseforge.com").contains(uri.getHost())&&parts.length==6&&parts[1].equals("minecraft")&&parts[2].equals("mc-mods")&&parts[4].equals("files")){
    token(parts[3]);if(!parts[5].matches("[1-9][0-9]{0,9}"))throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.VERSION_LINK);
    context.stage=PackSourceException.Stage.METADATA;context.endpoint="https://api.curseforge.com/v1/mods/search?gameId=432&classId=6&slug="+parts[3];var search=memo.json(context.endpoint,key).getAsJsonArray("data");
    var matches=new ArrayList<JsonObject>();for(var item:search)if(Json.str(item.getAsJsonObject(),"slug").equals(parts[3]))matches.add(item.getAsJsonObject());
    if(matches.size()!=1)throw new Problem(PackSourceException.Code.METADATA,PackSourceException.Reason.PROJECT);
    var mod=matches.getFirst();if(mod.has("allowModDistribution")&&!mod.get("allowModDistribution").isJsonNull()&&!mod.get("allowModDistribution").getAsBoolean())throw new Problem(PackSourceException.Code.ACCESS_DENIED);
    long project=mod.get("id").getAsLong();context.endpoint="https://api.curseforge.com/v1/mods/"+project+"/files/"+parts[5];var file=memo.json(context.endpoint,key).getAsJsonObject("data");
    if(file.get("id").getAsLong()!=Long.parseLong(parts[5])||file.get("modId").getAsLong()!=project||!file.get("isAvailable").getAsBoolean()||!contains(file,"gameVersions",minecraft)||!contains(file,"gameVersions","NeoForge"))throw new Problem(PackSourceException.Code.UNSUPPORTED);
    String hash="";for(var h:file.getAsJsonArray("hashes"))if(h.getAsJsonObject().get("algo").getAsInt()==1)hash=Json.str(h.getAsJsonObject(),"value");
    String download=file.has("downloadUrl")&&!file.get("downloadUrl").isJsonNull()?Json.str(file,"downloadUrl"):"";
    if(download.isEmpty())throw new Problem(PackSourceException.Code.ACCESS_DENIED);
    source=new Source(Json.str(file,"fileName"),download,file.get("fileLength").getAsLong(),"SHA-1",hash,key);
   }else throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.VERSION_LINK);
   String path="mods/"+source.name();SafePaths.validate(path);if(source.name().contains("/")||source.name().contains("\\")||!source.name().endsWith(".jar"))throw new Problem(PackSourceException.Code.METADATA,PackSourceException.Reason.MOD_FILE);
   if(source.size()<1||source.size()>512L*1024*1024)throw new Problem(PackSourceException.Code.METADATA,PackSourceException.Reason.SIZE);
   int digits=source.algorithm().equals("SHA-512")?128:40;if(!source.hash().matches("[0-9a-fA-F]{"+digits+"}"))throw new Problem(PackSourceException.Code.METADATA,PackSourceException.Reason.HASH);
   try{Network.endpoint(source.url(),!source.key().isEmpty(),false);}catch(IOException invalid){throw new Problem(PackSourceException.Code.METADATA,PackSourceException.Reason.DOWNLOAD_URL);}return source;
 }
 private record Prepared(Context context,Source source){}
 private static void cancelled()throws InterruptedIOException{if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();}
 private static boolean independent(PackSourceException.Code code){return switch(code){case CONFIGURATION,NOT_FOUND,METADATA,UNSUPPORTED->true;default->false;};}
 private static final class Context {
  final int entry;final String component,url;String setting="",endpoint="";PackSourceException.Stage stage=PackSourceException.Stage.CONFIGURATION;
  Context(int entry,UnmodifiableConfig row){this.entry=entry;Object c=row.get("component"),u=row.get("url");component=c instanceof String s?s:"";url=u instanceof String s?s:"";}
  PackSourceException.Failure failure(Exception error){
   var code=stage==PackSourceException.Stage.CONFIGURATION?PackSourceException.Code.CONFIGURATION:stage==PackSourceException.Stage.METADATA?PackSourceException.Code.METADATA:PackSourceException.Code.IO;
   int status=0;long retryAt=0;var reason=PackSourceException.Reason.NONE;
   if(error instanceof Problem p){code=p.code;status=p.status;retryAt=p.retryAt;reason=p.reason;}
   else if(Thread.currentThread().isInterrupted())code=PackSourceException.Code.CANCELLED;
   else{var classified=failureCause(error);if(classified!=null)code=classified;}
   return new PackSourceException.Failure(entry,component,url,stage,code,status,retryAt,setting,reason,endpoint);
  }
 }
 private static PackSourceException.Code failureCause(Throwable error){
  for(int depth=0;error!=null&&depth<8;depth++,error=error.getCause()){
   if(error instanceof java.net.SocketTimeoutException||error instanceof java.net.http.HttpTimeoutException||error instanceof org.apache.hc.core5.http.ConnectionRequestTimeoutException)return PackSourceException.Code.TIMEOUT;
   if(error instanceof java.net.UnknownHostException)return PackSourceException.Code.DNS;
   if(error instanceof javax.net.ssl.SSLException)return PackSourceException.Code.TLS;
   if(error instanceof InterruptedIOException)return PackSourceException.Code.CANCELLED;
   if(error instanceof java.net.SocketException)return PackSourceException.Code.UNAVAILABLE;
  }return null;
 }
 static final class Problem extends IOException {
  final PackSourceException.Code code;final PackSourceException.Reason reason;final int status;final long retryAt;
  Problem(PackSourceException.Code code){this(code,0,0);}
  Problem(PackSourceException.Code code,PackSourceException.Reason reason){this(code,reason,0,0);}
  Problem(PackSourceException.Code code,int status,long retryAt){this(code,PackSourceException.Reason.NONE,status,retryAt);}
  private Problem(PackSourceException.Code code,PackSourceException.Reason reason,int status,long retryAt){super(code.name());this.code=code;this.reason=reason;this.status=status;this.retryAt=retryAt;}
 }
 static String publicDownload(String url)throws IOException{
  URI uri;try{uri=Remote.https(url);}catch(IllegalArgumentException e){throw new IOException(dev.abros.rivet.core.Messages.text("rivet.core.invalid_source_address_00dbd18e"),e);}
  if(url.length()>2048||uri.getQuery()!=null)throw new IOException(dev.abros.rivet.core.Messages.text("rivet.core.invalid_source_address_00dbd18e"));
  Network.endpoint(url,!uri.getHost().equals("cdn.modrinth.com"),false);return url;
 }
 private record Source(String name,String url,long size,String algorithm,String hash,String key){Source authenticated(String credential){return new Source(name,url,size,algorithm,hash,credential);}}
 private static String string(UnmodifiableConfig row,String key,String fallback)throws IOException{Object v=row.get(key);if(v==null)return fallback;if(v instanceof String s)return s;throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.STRING_SETTING);}
 private static void token(String s)throws IOException{if(!s.matches("[A-Za-z0-9._+\\-]{1,128}"))throw new Problem(PackSourceException.Code.CONFIGURATION,PackSourceException.Reason.VERSION_LINK);}
 private static boolean contains(JsonObject o,String key,String value){return o.getAsJsonArray(key).asList().stream().anyMatch(e->e.isJsonPrimitive()&&e.getAsString().equals(value));}
 static String digest(Path file,String algorithm)throws IOException{try{var d=MessageDigest.getInstance(algorithm);try(var in=Files.newInputStream(file)){byte[] b=new byte[65536];for(int n;(n=in.read(b))!=-1;){cancelled();d.update(b,0,n);}}return HexFormat.of().formatHex(d.digest());}catch(NoSuchAlgorithmException e){throw new AssertionError(e);}}
 static final class Network implements Transport {
  @FunctionalInterface interface Sender {java.net.http.HttpResponse<InputStream> send(java.net.http.HttpRequest request)throws IOException;}
  @FunctionalInterface private interface TimedSender {java.net.http.HttpResponse<InputStream> send(java.net.http.HttpRequest request,java.time.Duration budget)throws IOException;}
  private final TimedSender sender;final PackProviderPolicy policy;
  Network(){sender=PublicHttp::send;policy=PackProviderPolicy.SHARED;}
  Network(Sender sender){this(sender,new PackProviderPolicy(PackProviderPolicy.SYSTEM));}
  Network(Sender sender,PackProviderPolicy policy){this.sender=(request,budget)->PublicHttp.boundedBody(sender.send(request),budget);this.policy=policy;}
  static URI endpoint(String url,boolean curseforge,boolean metadata)throws IOException{
   URI u;try{u=Remote.https(url);}catch(IllegalArgumentException e){throw new IOException(dev.abros.rivet.core.Messages.text("rivet.core.invalid_source_address_00dbd18e"));}
   Set<String> hosts=metadata?Set.of(curseforge?"api.curseforge.com":"api.modrinth.com"):curseforge?Set.of("edge.forgecdn.net","mediafilez.forgecdn.net"):Set.of("cdn.modrinth.com");
   if(u.getPort()!=-1||!hosts.contains(u.getHost())||(!metadata&&u.getQuery()!=null))throw new IOException(dev.abros.rivet.core.Messages.text("rivet.core.source_returned_an_unsupported_download_url_606d9ab2"));
   return u;
  }
  private record Reply(java.net.http.HttpResponse<InputStream> delegate,InputStream body) implements java.net.http.HttpResponse<InputStream>{
   public java.net.http.HttpRequest request(){return delegate.request();}public int statusCode(){return delegate.statusCode();}public java.net.http.HttpHeaders headers(){return delegate.headers();}
   public Optional<java.net.http.HttpResponse<InputStream>> previousResponse(){return Optional.empty();}public Optional<javax.net.ssl.SSLSession> sslSession(){return delegate.sslSession();}public URI uri(){return delegate.uri();}public java.net.http.HttpClient.Version version(){return delegate.version();}
  }
  private java.net.http.HttpResponse<InputStream> open(String url,String key,boolean metadata,String etag,long deadline)throws IOException{
   URI u=endpoint(url,!key.isEmpty(),metadata);var permit=policy.acquire(u,deadline);boolean owned=false;
   try{
    var request=java.net.http.HttpRequest.newBuilder(u).header("User-Agent","Rivet server pack");
    // API credentials belong only to the authenticated API, never its public file CDN.
    if(metadata&&!key.isEmpty())request.header("x-api-key",key);
    if(metadata&&!etag.isEmpty())request.header("If-None-Match",etag);
    policy.check(deadline);
    var response=sender.send(request.GET().build(),java.time.Duration.ofNanos(Math.max(1,deadline-policy.time.nanos())));
    if(response.statusCode()!=200&&!(metadata&&response.statusCode()==304&&!etag.isEmpty())){
     int status=response.statusCode();long retry=retryAt(response.headers(),policy.time.millis());
     try{response.body().close();}catch(IOException ignored){}
     var code=status==404?PackSourceException.Code.NOT_FOUND:status==429||status==403&&retry>0?PackSourceException.Code.RATE_LIMITED:status==401||status==403?PackSourceException.Code.ACCESS_DENIED:PackSourceException.Code.UNAVAILABLE;
     throw new Problem(code,status,retry);
    }
    InputStream body=new FilterInputStream(response.body()){@Override public void close()throws IOException{try{super.close();}finally{permit.close();}}};
    owned=true;return new Reply(response,body);
   }finally{if(!owned)permit.close();}
  }
  static long retryAt(java.net.http.HttpHeaders headers){return retryAt(headers,System.currentTimeMillis());}
  static long retryAt(java.net.http.HttpHeaders headers,long now){
   String retry=headers.firstValue("Retry-After").orElse("");long until=0;
   try{until=Math.addExact(now,Math.multiplyExact(Long.parseLong(retry),1000));}catch(Exception numeric){try{until=java.time.ZonedDateTime.parse(retry,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();}catch(Exception ignored){}}
   if(headers.firstValue("X-RateLimit-Remaining").orElse("").equals("0"))try{until=Math.max(until,Math.multiplyExact(Long.parseLong(headers.firstValue("X-RateLimit-Reset").orElse("0")),1000));}catch(Exception ignored){}
   return until>now?until:0;
  }
  private static Problem connectionFailure(IOException error){
   if(error instanceof Problem problem)return problem;
   var code=Thread.currentThread().isInterrupted()?PackSourceException.Code.CANCELLED:failureCause(error);
   return new Problem(code==null?PackSourceException.Code.IO:code);
  }
  private void succeeded(java.net.http.HttpResponse<?> response){
   long until=retryAt(response.headers(),policy.time.millis());
   if(until>0&&response.headers().firstValue("X-RateLimit-Remaining").orElse("").equals("0"))policy.failed(response.uri(),new Problem(PackSourceException.Code.RATE_LIMITED,429,until));
   else policy.success(response.uri());
  }
  public JsonObject json(String url,String key)throws IOException{return metadata(url,key,"").value();}
  public Metadata metadata(String url,String key,String etag)throws IOException{
   URI endpoint=endpoint(url,!key.isEmpty(),true);long deadline=policy.time.nanos()+java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
   for(int attempt=0;;attempt++)try{
    var response=open(url,key,true,etag,deadline);byte[] body;
    try(var in=response.body()){
     if(response.statusCode()==304){policy.check(deadline);succeeded(response);return new Metadata(null,etag,true);}
     body=in.readNBytes(2*1024*1024+1);policy.check(deadline);
    }
    if(body.length>2*1024*1024)throw new Problem(PackSourceException.Code.METADATA);
    JsonObject value;try{value=Json.parse(new String(body,java.nio.charset.StandardCharsets.UTF_8));}
    catch(IOException|RuntimeException invalid){throw new Problem(PackSourceException.Code.METADATA,PackSourceException.Reason.INVALID_JSON);}
    String validator=response.headers().firstValue("ETag").orElse("");
    if(validator.length()>512||!validator.chars().allMatch(ch->ch>=32&&ch<=126))validator="";
    succeeded(response);return new Metadata(value,validator,false);
   }catch(IOException error){var problem=policy.failed(endpoint,connectionFailure(error));if(!policy.retry(endpoint,problem,attempt,deadline))throw problem;}
  }
  public void download(String url,String key,Path target,long size)throws IOException{
   URI endpoint=endpoint(url,!key.isEmpty(),false);long deadline=policy.time.nanos()+java.util.concurrent.TimeUnit.MINUTES.toNanos(5);
   for(int attempt=0;;attempt++)try{
    var response=open(url,key,false,"",deadline);
    try(var in=response.body();var out=Files.newOutputStream(target)){
     byte[] bytes=new byte[65536];long total=0;
     for(int n;(n=in.read(bytes))!=-1;){policy.check(deadline);total+=n;if(total>size)throw new Problem(PackSourceException.Code.FILE);out.write(bytes,0,n);}
     policy.check(deadline);if(total!=size)throw new Problem(PackSourceException.Code.FILE);
    }
    succeeded(response);return;
   }catch(IOException error){var problem=policy.failed(endpoint,connectionFailure(error));if(!policy.retry(endpoint,problem,attempt,deadline))throw problem;}
  }
 }
}
