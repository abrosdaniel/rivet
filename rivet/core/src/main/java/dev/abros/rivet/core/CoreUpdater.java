package dev.abros.rivet.core;
import com.google.gson.*;
import java.nio.file.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
/** Updates come only from published releases of the official GitHub repository. */
public final class CoreUpdater {
    private static final System.Logger LOG=System.getLogger(CoreUpdater.class.getName());
    private static final java.util.concurrent.atomic.AtomicLong LEGACY_LOG_AFTER=new java.util.concurrent.atomic.AtomicLong();
    public static final String REPOSITORY="https://github.com/abrosdaniel/rivet";
    public static final String RELEASES="https://api.github.com/repos/abrosdaniel/rivet/releases?per_page=100";
    public record Update(String version,Cache.Artifact artifact,boolean preservesProtocols,JsonObject protocols,JsonObject proof){
        public Update(String version,Cache.Artifact artifact,boolean preservesProtocols,JsonObject protocols){this(version,artifact,preservesProtocols,protocols,null);}
        public Update(String version,Cache.Artifact artifact,boolean preservesProtocols){this(version,artifact,preservesProtocols,WireProtocols.current());}
        public Update{protocols=protocols.deepCopy();proof=proof==null?null:proof.deepCopy();}
        @Override public JsonObject protocols(){return protocols.deepCopy();}
        @Override public JsonObject proof(){return proof==null?null:proof.deepCopy();}
    }
    private static final java.util.concurrent.ExecutorService METADATA=new java.util.concurrent.ThreadPoolExecutor(4,4,0,java.util.concurrent.TimeUnit.SECONDS,
        new java.util.concurrent.ArrayBlockingQueue<>(100),r->{var t=new Thread(r,"Rivet release metadata");t.setDaemon(true);return t;},new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    private final java.security.PublicKey signingKey;
    private final Remote remote;
    private final UpdateMetadataCache metadata;
    public CoreUpdater(Remote remote){this(remote,null);}
    public CoreUpdater(Remote remote,Path metadataDirectory){this(remote,metadataDirectory,null);}
    CoreUpdater(Remote remote,Path metadataDirectory,java.security.PublicKey signingKey){this.remote=remote;this.metadata=metadataDirectory==null?null:new UpdateMetadataCache(metadataDirectory);this.signingKey=signingKey;}
    private java.security.PublicKey signingKey()throws Exception{return signingKey==null?SignedUpdates.key():signingKey;}
    private byte[] metadata(String url,int limit,boolean refresh,AtomicBoolean stale)throws Exception{return metadata==null?remote.bytes(url,limit):metadata.read(remote,url,limit,refresh,()->stale.set(true));}
    public Optional<Update> check(String runningVersion,String minecraft,String neoForge)throws Exception{
        return available(runningVersion,minecraft,neoForge,1).stream().findFirst();
    }
    public List<Update> available(String runningVersion,String minecraft,String neoForge,int limit)throws Exception{
        return releases(runningVersion,minecraft,neoForge,limit,false);
    }
    public List<Update> releases(String runningVersion,String minecraft,String neoForge,int limit,boolean includeOlder)throws Exception{
        return releases(runningVersion,minecraft,neoForge,limit,includeOlder,false);
    }
    public List<Update> releases(String runningVersion,String minecraft,String neoForge,int limit,boolean includeOlder,boolean refresh)throws Exception{
        return catalog(runningVersion,minecraft,neoForge,limit,includeOlder,refresh).updates();
    }
    public enum CatalogOrigin { SIGNED, LEGACY_HTTPS, UNKNOWN }
    public record Catalog(List<Update> updates,boolean partial,Throwable failure,CatalogOrigin origin){
        public Catalog(List<Update> updates,boolean partial,Throwable failure){this(updates,partial,failure,CatalogOrigin.UNKNOWN);}
        public Catalog(List<Update> updates,boolean partial){this(updates,partial,null);}
        public Catalog{updates=List.copyOf(updates);Objects.requireNonNull(origin);}
        /** Absence is authoritative only after a complete check. */
        public Optional<Update> matching(java.util.function.Predicate<Update> compatible)throws IOException{
            var match=updates.stream().filter(compatible).findFirst();
            if(match.isEmpty()&&partial)throw new IOException(Messages.text("rivet.core.incomplete_update_catalog"),failure);
            return match;
        }
    }
    public Catalog catalog(String runningVersion,String minecraft,String neoForge,int limit,boolean includeOlder,boolean refresh)throws Exception{
        if(limit<1||limit>100)throw new IllegalArgumentException("Release list limit");
        Exception failure=null;
        for(String source:SignedUpdates.SOURCES)try{
            var stale=new AtomicBoolean();var envelope=Json.parse(new String(metadata(source+"catalog.json",8*1024*1024,refresh,stale),StandardCharsets.UTF_8));
            var payload=SignedUpdates.verify(envelope,signingKey());Json.keys(payload,"schemaVersion","releases");if(payload.get("schemaVersion").getAsInt()!=1||payload.getAsJsonArray("releases").size()>100)throw new IOException("Invalid static catalog");
            var found=new ArrayList<Update>();for(var item:payload.getAsJsonArray("releases"))SignedUpdates.update(item.getAsJsonObject(),minecraft,neoForge,signingKey()).filter(u->!u.version().equals(runningVersion)&&(includeOlder||Versions.compare(u.version(),runningVersion)>0)).ifPresent(found::add);
            var result=new Catalog(found.stream().sorted((a,b)->Versions.compare(b.version(),a.version())).limit(limit).toList(),stale.get(),null,CatalogOrigin.SIGNED);
            if(!result.partial())return result;failure=new IOException("Static catalog is stale");
        }catch(Exception ex){if(ex instanceof InterruptedException)throw ex;failure=ex;}
        logLegacyFallback();
        try{return legacyCatalog(runningVersion,minecraft,neoForge,limit,includeOlder,refresh);}catch(Exception ex){if(failure!=null)ex.addSuppressed(failure);throw ex;}
    }
    private static void logLegacyFallback(){
        long now=System.nanoTime(),after=LEGACY_LOG_AFTER.get();
        if((after==0||now-after>=0)&&LEGACY_LOG_AFTER.compareAndSet(after,now+java.util.concurrent.TimeUnit.MINUTES.toNanos(10)))
            LOG.log(System.Logger.Level.WARNING,"Signed update catalogs unavailable or stale; trying the legacy official GitHub HTTPS release metadata. This fallback has no catalog signature; artifact hashes and compatibility checks remain required.");
    }
    public Optional<Update> signedRelease(String version,String minecraft,String neoForge)throws Exception{
        if(!Versions.isRelease(version))throw new IOException("Invalid release version");Exception failure=null;
        for(String source:SignedUpdates.SOURCES)try{return SignedUpdates.update(Json.parse(new String(metadata(source+"versions/"+version+".json",1024*1024,true,new AtomicBoolean()),StandardCharsets.UTF_8)),minecraft,neoForge).filter(u->u.version().equals(version));}catch(Exception ex){if(ex instanceof InterruptedException)throw ex;failure=ex;}
        throw new IOException("Signed release unavailable",failure);
    }
    private Catalog legacyCatalog(String runningVersion,String minecraft,String neoForge,int limit,boolean includeOlder,boolean refresh)throws Exception{
        if(limit<1||limit>100)throw new IllegalArgumentException("Release list limit");
        var stale=new AtomicBoolean();
        var versions=new java.util.TreeSet<String>((a,b)->Versions.compare(b,a));
        for(int page=1;page<=100;page++){
            String url=RELEASES+(page==1?"":"&page="+page);
            var releases=JsonParser.parseString(new String(metadata(url,4*1024*1024,refresh,stale),StandardCharsets.UTF_8));
            if(!releases.isJsonArray())throw new IllegalArgumentException("Invalid official release list");
            for(var value:releases.getAsJsonArray()){
                var release=value.getAsJsonObject();if(release.get("draft").getAsBoolean()||(release.has("prerelease")&&release.get("prerelease").getAsBoolean()))continue;
                String tag=Json.str(release,"tag_name");if(!tag.matches("v(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)"))continue;
                String version=tag.substring(1);if(!version.equals(runningVersion)&&(includeOlder||Versions.compare(version,runningVersion)>0))versions.add(version);
            }
            if(releases.getAsJsonArray().size()<100)break;
            if(page==100)throw new java.io.IOException("Too many official releases");
        }
        var jobs=new ArrayList<java.util.concurrent.Future<Optional<Update>>>();
        var completed=new java.util.concurrent.ExecutorCompletionService<Optional<Update>>(METADATA);
        var found=new ArrayList<Update>();Exception failure=null;
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        var candidates=versions.stream().limit(100).iterator();
        try{
            while(candidates.hasNext()&&found.size()<limit&&System.nanoTime()<deadline){
                int pending=0;
                while(pending<4&&candidates.hasNext()){String version=candidates.next();jobs.add(completed.submit(()->descriptor(version,minecraft,neoForge,refresh,stale)));pending++;}
                while(pending>0){
                    var job=completed.poll(Math.max(1,deadline-System.nanoTime()),java.util.concurrent.TimeUnit.NANOSECONDS);
                    if(job==null){failure=new java.util.concurrent.TimeoutException();break;}
                    pending--;try{job.get().ifPresent(found::add);}catch(java.util.concurrent.ExecutionException bad){failure=bad;}
                }
            }
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw interrupted;}
        finally{for(var job:jobs)if(!job.isDone())job.cancel(true);}
        if(found.isEmpty()&&failure!=null)throw new java.io.IOException(dev.abros.rivet.core.Messages.text("rivet.core.could_not_load_available_rivet_versions_8ab41b79"),failure);
        return new Catalog(found.stream().sorted((a,b)->Versions.compare(b.version(),a.version())).limit(limit).toList(),stale.get()||failure!=null||candidates.hasNext()&&found.size()<limit,failure,CatalogOrigin.LEGACY_HTTPS);
    }
    private Optional<Update> descriptor(String version,String minecraft,String neoForge,boolean refresh,AtomicBoolean stale)throws Exception{
        String base=REPOSITORY+"/releases/download/v"+version+"/";
        var descriptor=Json.parse(new String(metadata(base+"core.json",1024*1024,refresh,stale),StandardCharsets.UTF_8));Schema.validate("core-release",descriptor);
        if(!version.equals(Json.str(descriptor,"version")))throw new IllegalArgumentException("Official release version mismatch");
        for(var value:descriptor.getAsJsonArray("artifacts")){
            var artifact=value.getAsJsonObject();
            if(!minecraft.equals(Json.str(artifact,"minecraft"))||!compatibleLoader(neoForge,Json.str(artifact,"neoForge")))continue;
            if(artifact.get("java").getAsInt()>Runtime.version().feature())continue;
            String url=Json.str(artifact,"url");
            if(!officialArtifact(url,version,minecraft))throw new IllegalArgumentException("Update must belong to its official release");
            return Optional.of(new Update(version,new Cache.Artifact("mods/rivet-"+version+"-mc"+minecraft+"-neoforge.jar",List.of(url),Json.str(artifact,"sha256"),artifact.get("size").getAsLong()),WireProtocols.compatible(descriptor.getAsJsonObject("protocols")),descriptor.getAsJsonObject("protocols")));
        }
        return Optional.empty();
    }
    private static boolean officialArtifact(String url,String version,String minecraft){
        String asset="/releases/download/v"+version+"/rivet-"+version+"-mc"+minecraft+"-neoforge.jar";
        return url.equals(REPOSITORY+asset);
    }
    private static boolean compatibleLoader(String installed,String minimum){
        String[] actual=installed.split("\\."),required=minimum.split("\\.");
        return actual.length==3&&required.length==3&&actual[0].equals(required[0])&&actual[1].equals(required[1])&&Versions.compare(installed,minimum)>=0;
    }
    public static List<Planner.Change> changes(Path game,Path loadedJar,Update update)throws IOException{
        validateUpdate(update);String destination=update.artifact().path();
        Path root=game.toRealPath(),jar=loadedJar.toRealPath();if(!jar.startsWith(root.resolve("mods"))||!Files.isRegularFile(jar))throw new IOException("Loaded Rivet JAR is outside the mods directory");
        String relative=root.relativize(jar).toString().replace('\\','/');SafePaths.validate(relative);
        if(!relative.equals(destination)&&Files.exists(SafePaths.resolve(root,destination)))throw new IOException("The selected Rivet JAR already exists");
        if(relative.equals(destination))return List.of(new Planner.Change(relative,Hashes.sha256(jar),update.artifact().sha256()));
        return List.of(new Planner.Change(relative,Hashes.sha256(jar),null),new Planner.Change(destination,null,update.artifact().sha256()));
    }
    private static void validateUpdate(Update update)throws IOException{
        if(update.proof()!=null)SignedUpdates.validate(update);
        if(!Versions.isRelease(update.version())||update.artifact().urls().isEmpty()||update.proof()==null&&update.artifact().urls().stream().anyMatch(url->!officialArtifact(url,update.version(),"1.21.1")))throw new IOException("Update is not an official Rivet release");
        String destination=update.artifact().path();if(!destination.equals("mods/rivet-"+update.version()+"-mc1.21.1-neoforge.jar"))throw new IOException("Invalid Rivet update destination");
        if(!update.protocols().has("helper")||!update.protocols().get("helper").equals(WireProtocols.current().get("helper")))throw new IOException("Incompatible update helper protocol");
        try{Hashes.check(update.artifact().sha256());}catch(IllegalArgumentException bad){throw new IOException("Invalid update checksum",bad);}
        if(update.artifact().size()<1)throw new IOException("Invalid update size");
    }
    public static void obtain(Update update,Cache cache,AtomicBoolean cancel,java.util.function.Consumer<InstallProgress> progress)throws IOException,InterruptedException{
        validateUpdate(update);progress.accept(new InstallProgress("downloading",update.artifact().path(),0,update.artifact().size(),0,1));
        cache.obtain(update.artifact(),cancel,index->{},(position,received)->progress.accept(new InstallProgress("downloading",update.artifact().path(),position,update.artifact().size(),0,1)));
    }
    public String stage(Path game,Path loadedJar,Update update,Cache cache,JsonObject currentState)throws Exception{
        return stage(game,loadedJar,update,cache,currentState,event->{});
    }
    public String stage(Path game,Path loadedJar,Update update,Cache cache,JsonObject currentState,java.util.function.Consumer<InstallProgress> progress)throws Exception{
        return stage(game,loadedJar,update,cache,currentState,progress,new AtomicBoolean());
    }
    public String stage(Path game,Path loadedJar,Update update,Cache cache,JsonObject currentState,java.util.function.Consumer<InstallProgress> progress,AtomicBoolean cancel)throws Exception{
        progress.accept(InstallProgress.phase("checking"));var changes=changes(game,loadedJar,update);
        var spacePlan=new Planner.Plan(UUID.randomUUID().toString(),"rivet-core",changes,Map.of(),Set.of(),List.of(),0);
        UpdateSpace.check(game,spacePlan,Map.of(update.artifact().sha256(),update.artifact().size()),cache.contains(update.artifact().sha256())?0:update.artifact().size());
        obtain(update,cache,cancel,progress);
        if(cancel.get())throw new IOException("Cancelled");
        progress.accept(InstallProgress.phase("preparing"));
        var plan=new Planner.Plan(UUID.randomUUID().toString(),"rivet-core",List.copyOf(changes),Map.of(),Set.of(),List.of(),update.artifact().size());
        JsonObject next=currentState.deepCopy();next.addProperty("coreVersion",update.version());new Transactions(game).prepare(plan,new byte[0],next,currentState);return plan.id();
    }
}
