package dev.abros.rivet.client;

import com.google.gson.*;
import dev.abros.rivet.core.*;
import dev.abros.rivet.network.SkinWire;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.*;
import net.minecraft.client.renderer.texture.DynamicTexture;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.PacketDistributor;
import java.util.*;
import java.io.*;

/** All state belongs to the current connection; no identities leak between servers. */
public final class SkinClient {
 private record Appearance(String hash,boolean slim,String capeHash,boolean hidden,String fallbackHash,boolean fallbackSlim,String officialCapeHash){
  static Appearance read(JsonObject profile){return new Appearance(asset(profile,"hash"),profile.has("slim")&&profile.get("slim").getAsBoolean(),asset(profile,"capeHash"),profile.has("capeHidden")&&profile.get("capeHidden").getAsBoolean(),profile.has("fallbackHash")?asset(profile,"fallbackHash"):Json.opt(profile,"active","").isEmpty()?asset(profile,"hash"):"",profile.has("fallbackSlim")&&profile.get("fallbackSlim").getAsBoolean(),asset(profile,"officialCapeHash"));}
  private static String asset(JsonObject profile,String key){String hash=Json.opt(profile,key,"");if(!hash.isEmpty()&&!hash.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("Invalid appearance hash");return hash;}
 }
 private record ReadyAppearance(Appearance profile,ResourceLocation skin,ResourceLocation cape){}
 private static final Map<UUID,ReadyAppearance> readyAppearances=new LinkedHashMap<>(256,.75f,true);
 private static final Map<UUID,Appearance> profiles=new LinkedHashMap<>(1024,.75f,true);
 private static final dev.abros.rivet.core.skins.SkinProfileLookup identities=new dev.abros.rivet.core.skins.SkinProfileLookup();
 private static final ThreadLocal<Boolean> vanillaLookup=ThreadLocal.withInitial(()->false);
 private record Awaited(UUID owner,PlayerSkin fallback,long deadline,java.util.concurrent.CompletableFuture<PlayerSkin> future){}
 private static final List<Awaited> awaited=new ArrayList<>();
 private static final Map<UUID,Long> awaitingAppearance=new HashMap<>();
 private static final Map<UUID,Long> requested=new LinkedHashMap<>(1024,.75f,true);
 private static final Map<ResourceLocation,Integer> textureSizes=new HashMap<>();private static long textureBytes;
 private static final int MAX_PNG_BYTES=8*1024*1024;
 private static final Map<ResourceLocation,Boolean> capeWings=new HashMap<>();
 private static final Map<String,ResourceLocation> textures=new LinkedHashMap<>(256,.75f,true);
 private static final dev.abros.rivet.core.skins.SkinTransfers incoming=new dev.abros.rivet.core.skins.SkinTransfers(32L*1024*1024,64,MAX_PNG_BYTES,16L*1024*1024,16);
 private static final SkinTexturePipeline pipeline=new SkinTexturePipeline(incoming,()->SkinClient.epoch,SkinClient::register);
 private record Fetch(UUID owner,long touched){}
 private static final Map<String,Fetch> fetching=new HashMap<>();
 private static final Map<String,Long> retryAfter=new LinkedHashMap<>(128,.75f,true);
 private static final Map<String,java.util.concurrent.CompletableFuture<ResourceLocation>> assetJobs=new HashMap<>();
 private static final ArrayDeque<JsonObject> outgoing=new ArrayDeque<>();
 private static final java.util.concurrent.ThreadPoolExecutor DISK=new java.util.concurrent.ThreadPoolExecutor(1,1,0,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.ArrayBlockingQueue<>(1),r->{var t=new Thread(r,"Rivet skin cleanup");t.setDaemon(true);return t;},new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
 private static void resetDisk(){DISK.getQueue().clear();incoming.clear();pipeline.reset();assetJobs.clear();}
 private static void cacheTask(Runnable task){try{DISK.execute(task);}catch(java.util.concurrent.RejectedExecutionException busy){/* Disk cache is optional; downloaded textures remain available. */}}
 private static java.nio.file.Path cache(){return Minecraft.getInstance().gameDirectory.toPath().resolve("rivet/cache/skins");}
 static void prune(java.nio.file.Path directory){try(var files=java.nio.file.Files.list(directory)){var paths=files.filter(p->p.getFileName().toString().matches("[0-9a-f]{64}\\.png")).sorted(java.util.Comparator.comparingLong((java.nio.file.Path p)->{try{return java.nio.file.Files.getLastModifiedTime(p).toMillis();}catch(Exception e){return 0L;}}).reversed()).toList();long total=0,now=System.currentTimeMillis();for(var p:paths){total+=java.nio.file.Files.size(p);if(total>64L*1024*1024||now-java.nio.file.Files.getLastModifiedTime(p).toMillis()>30L*86400000)java.nio.file.Files.deleteIfExists(p);}}catch(Exception ignored){}}

 private static boolean initialized,wasAuthenticated;private static Object connection;private static boolean disabled;private static volatile int epoch;
 static JsonObject library=new JsonObject();static String status="";static boolean busy;
 private static final RequestSession session=new RequestSession();private static byte[] uploadBytes;static boolean retryable;private static String pending="";
 public static void install(){SkinWire.client=SkinClient::receive;NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.RenderNameTagEvent e)->{if(Minecraft.getInstance().screen instanceof SkinsScreen s&&s.isPreview(e.getEntity()))e.setCanRender(net.neoforged.neoforge.common.util.TriState.FALSE);});NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Post e)->tick());NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.GameShuttingDownEvent e)->{epoch++;incoming.clear();pipeline.close();DISK.shutdownNow();});}
 public static boolean available(){var c=Minecraft.getInstance().getConnection();return c!=null&&c.hasChannel(SkinWire.Request.TYPE)&&!disabled;}
 private static void tick(){var c=Minecraft.getInstance().getConnection();if(connection!=c){connection=c;initialized=false;epoch++;resetDisk();identities.clear();for(var item:awaited)item.future.complete(item.fallback);awaited.clear();awaitingAppearance.clear();var directory=cache();cacheTask(()->prune(directory));profiles.clear();readyAppearances.clear();requested.clear();incoming.clear();fetching.clear();retryAfter.clear();outgoing.clear();library=new JsonObject();status="";busy=false;disabled=false;session.cancel();retryable=false;uploadBytes=null;for(var id:textures.values())Minecraft.getInstance().getTextureManager().release(id);textures.clear();capeWings.clear();textureSizes.clear();textureBytes=0;}fetching.entrySet().removeIf(e->{if(System.currentTimeMillis()-e.getValue().touched()>30000){incoming.abort(transferKey(epoch,e.getKey()));return true;}return false;});pipeline.pump();identities.tick(System.currentTimeMillis());completeAwaited();if(!available())return;if(!initialized&&Minecraft.getInstance().player!=null){initialized=true;if(!busy)command("list","",false);}boolean authenticated=AuthClient.available();if(authenticated&&!wasAuthenticated)requested.clear();wasAuthenticated=authenticated;for(int i=0;i<4&&!outgoing.isEmpty();i++)PacketDistributor.sendToServer(new SkinWire.Request(Json.GSON.toJson(outgoing.removeFirst())));if(session.timeout(System.currentTimeMillis())){busy=false;outgoing.removeIf(p->pending.equals(Json.opt(p,"request","")));retryable=uploadBytes==null||dev.abros.rivet.network.Protocol.supportedFeatures.contains("skin-receipts");status=Client.text("ui.no_response_try_the_request_again_f91cd888");changed();}}
 private static void send(JsonObject j){if(available())outgoing.add(j);}
 static void command(String op,String id,boolean slim){command(op,id,slim,"");}
 static void command(String op,String id,boolean slim,String name){if(busy)return;uploadBytes=null;var j=new JsonObject();j.addProperty("op",op);j.addProperty("name",name);j.addProperty("id",id);j.addProperty("slim",slim);dispatch(session.begin(j,!op.equals("list"),System.currentTimeMillis()));}
 static void upload(String name,boolean slim,byte[] bytes){upload(name,slim,bytes,false);}
 static void upload(String name,boolean slim,byte[] bytes,boolean cape){if(busy)return;uploadBytes=bytes.clone();var begin=new JsonObject();begin.addProperty("op","begin");begin.addProperty("asset",cape?"cape":"skin");begin.addProperty("name",name);begin.addProperty("slim",slim);begin.addProperty("size",bytes.length);dispatch(session.begin(begin,true,System.currentTimeMillis()));}
 static void retry(){if(busy||!retryable)return;dispatch(session.retry(System.currentTimeMillis()));changed();}
 private static void dispatch(JsonObject command){pending=Json.str(command,"request");busy=true;retryable=false;status=uploadBytes==null?"":Client.text("server.loading");send(command);if(uploadBytes!=null)for(int offset=0;offset<uploadBytes.length;offset+=4096){var part=new JsonObject();part.addProperty("op","chunk");part.addProperty("request",pending);part.addProperty("offset",offset);part.addProperty("data",Base64.getEncoder().encodeToString(Arrays.copyOfRange(uploadBytes,offset,Math.min(uploadBytes.length,offset+4096))));send(part);}}
 private static void changed(){if(Minecraft.getInstance().screen instanceof SkinsScreen s)s.updated();else if(Minecraft.getInstance().screen instanceof QuickSkinsScreen s)s.updated();}
 private static void profile(JsonObject j){
  UUID owner=UUID.fromString(Json.str(j,"owner"));Appearance profile=Appearance.read(j);awaitingAppearance.remove(owner);profiles.put(owner,profile);
  while(profiles.size()>1024){UUID oldest=profiles.keySet().iterator().next();profiles.remove(oldest);readyAppearances.remove(oldest);}
  if(!profile.hash().isEmpty())texture(profile.hash(),false,owner);
  if(!profile.capeHash().isEmpty())texture(profile.capeHash(),true,owner);
  if(!profile.officialCapeHash().isEmpty())texture(profile.officialCapeHash(),true,owner);
 }
 private static void receive(JsonObject j){try{switch(Json.str(j,"kind")){
  case "disabled"->{disabled=true;epoch++;resetDisk();fetching.clear();retryAfter.clear();identities.clear();for(var item:awaited)item.future.complete(item.fallback);awaited.clear();awaitingAppearance.clear();busy=false;session.cancel();uploadBytes=null;retryable=false;outgoing.clear();profiles.clear();readyAppearances.clear();for(var id:textures.values())Minecraft.getInstance().getTextureManager().release(id);textures.clear();capeWings.clear();textureSizes.clear();textureBytes=0;status=Client.text("ui.skins_are_disabled_on_this_server_16907d57");changed();}
  case "error"->{identities.receive(Json.opt(j,"request",""),Optional.empty(),System.currentTimeMillis());if(session.receive(j)){busy=false;retryable=false;uploadBytes=null;outgoing.removeIf(p->pending.equals(Json.opt(p,"request","")));status=Json.opt(j,"text",Client.text("ui.loading_error_badc6064"));changed();}}
  case "library"->{if(!session.receive(j))return;uploadBytes=null;retryable=false;library=j;profile(j.getAsJsonObject("profile"));busy=false;status="";changed();}
  case "appearance"->profile(j);
  case "identity"->{Optional<dev.abros.rivet.core.skins.SkinProfileLookup.Identity> identity=Optional.empty();if(j.has("owner")&&dev.abros.rivet.core.auth.AuthStore.validName(Json.str(j,"name")))identity=Optional.of(new dev.abros.rivet.core.skins.SkinProfileLookup.Identity(UUID.fromString(Json.str(j,"owner")),Json.str(j,"name")));identities.receive(Json.opt(j,"request",""),identity,System.currentTimeMillis());}
  case "blob"->receiveBlob(j);
 }}catch(Exception invalid){SkinWire.failure(false,invalid);}}
 private static String transferKey(int generation,String asset){return generation+":"+asset;}
 private static UUID localOwner(){var player=Minecraft.getInstance().player;return player==null?net.minecraft.Util.NIL_UUID:player.getUUID();}
 private static String ownerKey(int generation,UUID owner){return generation+":"+owner;}
 private static void defer(String asset,long delay){fetching.remove(asset);retryAfter.put(asset,System.currentTimeMillis()+delay);while(retryAfter.size()>128)retryAfter.remove(retryAfter.keySet().iterator().next());}
 private static boolean busy(Throwable error){while(error instanceof java.util.concurrent.CompletionException&&error.getCause()!=null)error=error.getCause();return error instanceof java.util.concurrent.CancellationException||error instanceof dev.abros.rivet.core.skins.SkinTransfers.TransferException transfer&&transfer.problem()==dev.abros.rivet.core.skins.SkinTransfers.Problem.BUSY;}
 private static void receiveBlob(JsonObject packet){
  boolean cape=Json.opt(packet,"asset","skin").equals("cape");String hash=Json.opt(packet,"hash",""),asset=cape?"cape:"+hash:hash;
  var request=fetching.get(asset);if(request==null)return;
  int generation=epoch;String key=transferKey(generation,asset);
  try{
   byte[] chunk=Base64.getDecoder().decode(Json.str(packet,"data"));
   var completed=incoming.accept(ownerKey(generation,request.owner()),key,packet.get("size").getAsInt(),packet.get("offset").getAsInt(),chunk);
   fetching.put(asset,new Fetch(request.owner(),System.currentTimeMillis()));
   if(completed!=null)trackAsset(asset,hash,cape,generation,pipeline.decode(completed,hash,cape,generation,cache().resolve(hash+".png")),false);
  }catch(Exception invalid){incoming.abort(key);defer(asset,busy(invalid)?500:15000);if(!busy(invalid))SkinWire.failure(false,invalid);}
 }
 private static void trackAsset(String asset,String hash,boolean cape,int generation,java.util.concurrent.CompletableFuture<ResourceLocation> future,boolean disk){
  String key=transferKey(generation,asset);assetJobs.put(key,future);
  future.whenCompleteAsync((id,error)->{
   if(assetJobs.get(key)!=future)return;assetJobs.remove(key);
   if(generation!=epoch)return;
   if(error==null||textures.containsKey(asset)){fetching.remove(asset);retryAfter.remove(asset);return;}
   if(busy(error)){defer(asset,500);return;}
   if(disk){var fetch=fetching.get(asset);if(fetch==null){defer(asset,500);return;}fetching.put(asset,new Fetch(fetch.owner(),System.currentTimeMillis()));var request=new JsonObject();request.addProperty("op",cape?"capeBlob":"blob");request.addProperty("hash",hash);send(request);}
   else{defer(asset,15000);SkinWire.failure(false,error instanceof Exception failure?failure:new IOException("Skin renderer failed",error));}
  },Minecraft.getInstance());
 }
 private static ResourceLocation register(SkinTexturePipeline.Decoded decoded){
  String asset=decoded.cape?"cape:"+decoded.hash:decoded.hash;var existing=textures.get(asset);if(existing!=null)return existing;
  // Evict before the GPU allocation, so an upload does not transiently exceed the resident budget.
  while(!textures.isEmpty()&&(textures.size()>=256||textureBytes+decoded.bytes>32L*1024*1024)){
   String oldest=textures.keySet().iterator().next();var removed=textures.remove(oldest);capeWings.remove(removed);
   textureBytes-=textureSizes.remove(removed);Minecraft.getInstance().getTextureManager().release(removed);
  }
  var id=ResourceLocation.fromNamespaceAndPath("rivet",(decoded.cape?"capes/":"skins/")+decoded.hash);
  var image=decoded.takeImage();DynamicTexture texture=null;
  try{
   long uploadStart=SkinPipelineMetrics.clock();texture=new DynamicTexture(image);Minecraft.getInstance().getTextureManager().register(id,texture);SkinPipelineMetrics.upload(uploadStart);
   textures.put(asset,id);textureSizes.put(id,decoded.bytes);textureBytes+=decoded.bytes;
   if(decoded.cape)capeWings.put(id,decoded.wings);
   return id;
  }catch(RuntimeException|LinkageError failure){if(texture!=null)texture.close();else image.close();throw failure;}
 }
 static java.util.concurrent.CompletableFuture<ResourceLocation> preview(byte[] png){return preview(png,false);}
 static java.util.concurrent.CompletableFuture<ResourceLocation> capePreview(byte[] png){return preview(png,true);}
 private static java.util.concurrent.CompletableFuture<ResourceLocation> preview(byte[] png,boolean cape){
  try{
   var owned=incoming.reserve(ownerKey(epoch,localOwner()),epoch+":preview:"+UUID.randomUUID(),png.length);
   System.arraycopy(png,0,owned.bytes(),0,png.length);if(SkinPipelineMetrics.ENABLED)SkinPipelineMetrics.memory(incoming.reservedBytes(),pipeline.decodedBytes());
   return pipeline.decode(owned,null,cape,epoch,null);
  }catch(Exception failure){return java.util.concurrent.CompletableFuture.failedFuture(failure);}
 }
 static ResourceLocation elytraTexture(ResourceLocation cape,ResourceLocation original){Boolean wings=capeWings.get(cape);return wings==null?original:wings?null:ResourceLocation.withDefaultNamespace("textures/entity/elytra.png");}
 static ResourceLocation capeTexture(String hash){return texture(hash,true);}
 static ResourceLocation texture(String hash){return texture(hash,false);}
 private static ResourceLocation texture(String hash,boolean cape){return texture(hash,cape,localOwner());}
 private static ResourceLocation texture(String hash,boolean cape,UUID owner){
  if(!hash.matches("[0-9a-f]{64}"))return null;
  String asset=cape?"cape:"+hash:hash;var found=textures.get(asset);long now=System.currentTimeMillis();int generation=epoch;
  if(found!=null||!available()||assetJobs.containsKey(transferKey(generation,asset))||fetching.containsKey(asset)||fetching.size()>=64||now<retryAfter.getOrDefault(asset,0L))return found;
  retryAfter.remove(asset);fetching.put(asset,new Fetch(owner,now));String key=transferKey(generation,asset);incoming.abort(key);
  trackAsset(asset,hash,cape,generation,pipeline.read(cache().resolve(hash+".png"),ownerKey(generation,owner),key,hash,cape,generation),true);
  return found;
 }

 public static java.util.concurrent.CompletableFuture<Optional<com.mojang.authlib.GameProfile>> resolveProfile(String name,UUID id,java.util.concurrent.CompletableFuture<Optional<com.mojang.authlib.GameProfile>> original){
  var mc=Minecraft.getInstance();if(!mc.isSameThread()||!available()||!dev.abros.rivet.network.Protocol.supportedFeatures.contains("skin-profile-resolution"))return original;
  return lookupIdentity(name,id).thenCompose(identity->identity.isPresent()?java.util.concurrent.CompletableFuture.completedFuture(Optional.of(new com.mojang.authlib.GameProfile(identity.get().id(),identity.get().name()))):original);
 }
 private static java.util.concurrent.CompletableFuture<Optional<dev.abros.rivet.core.skins.SkinProfileLookup.Identity>> lookupIdentity(String name,UUID id){
  String key=id==null?"name:"+name.toLowerCase(Locale.ROOT):"id:"+id;
  return identities.resolve(key,System.currentTimeMillis(),(ignored,request)->{var packet=new JsonObject();packet.addProperty("op","resolveProfile");packet.addProperty("request",request);if(id==null)packet.addProperty("name",name);else packet.addProperty("owner",id.toString());send(packet);});
 }
 /** Heads may already carry a resolved vanilla/default UUID. Never block rendering or trust that UUID by itself. */
 public static PlayerSkin headSkin(com.mojang.authlib.GameProfile profile){
  var fallback=vanillaSkin(profile);
  // Explicit texture-bearing decorations must not turn into the account's current skin.
  if(profile.getProperties().containsKey("textures")&&!profile.getProperties().containsKey("rivet:head_account")||!Minecraft.getInstance().isSameThread()||!available()||!dev.abros.rivet.network.Protocol.supportedFeatures.contains("skin-profile-resolution"))return fallback;
  Optional<dev.abros.rivet.core.skins.SkinProfileLookup.Identity> identity=Optional.empty();
  if(profile.getId()!=null&&!profile.getId().equals(net.minecraft.Util.NIL_UUID)){
   var byId=lookupIdentity("",profile.getId());
   // An unresolved UUID refresh must not hide an already resolved name (offline/Mojang UUIDs can differ).
   identity=byId.getNow(Optional.empty());
  }
  if(identity.isEmpty()&&dev.abros.rivet.core.auth.AuthStore.validName(profile.getName()))identity=lookupIdentity(profile.getName(),null).getNow(Optional.empty());
  if(identity.isPresent()){
   var owner=identity.get();
   // A corrected owner also determines the ordinary/default skin, not just Rivet's uploaded texture.
   if(!owner.id().equals(profile.getId()))fallback=vanillaSkin(new com.mojang.authlib.GameProfile(owner.id(),owner.name()));
   return skin(owner.id(),fallback);
  }
  return skin(profile.getId(),fallback);
 }

 public static PlayerSkin skin(UUID owner,PlayerSkin original){if(owner==null||vanillaLookup.get()||!Minecraft.getInstance().isSameThread()||!available())return original;long now=System.currentTimeMillis();if(outgoing.size()<128&&(now-requested.getOrDefault(owner,0L)>60000||awaitingAppearance.containsKey(owner)&&now-awaitingAppearance.get(owner)>5000)){requested.put(owner,now);awaitingAppearance.put(owner,now);while(requested.size()>1024){UUID first=requested.keySet().iterator().next();requested.remove(first);awaitingAppearance.remove(first);}var j=new JsonObject();j.addProperty("op","appearance");j.addProperty("owner",owner.toString());send(j);}
  var desired=profiles.get(owner);if(desired==null)return original;
  ResourceLocation skin=desired.hash().isEmpty()?null:texture(desired.hash(),false,owner);
  boolean capes=dev.abros.rivet.network.Protocol.supportedFeatures.contains("skin-capes");
  ResourceLocation cape=!capes||desired.hidden()||desired.capeHash().isEmpty()?null:texture(desired.capeHash(),true,owner);
  var ready=readyAppearances.get(owner);
  if((desired.hash().isEmpty()||skin!=null)&&(!capes||desired.hidden()||desired.capeHash().isEmpty()||cape!=null)){
   if(ready==null||!ready.profile().equals(desired)||!Objects.equals(ready.skin(),skin)||!Objects.equals(ready.cape(),cape)){
    ready=new ReadyAppearance(desired,skin,cape);readyAppearances.put(owner,ready);
   }
  }
  // Publish all requested components together; never combine a new cape/model with the old skin.
  if(ready==null)return original;
  var current=ready.profile();
  if(!current.hash().isEmpty()&&!Objects.equals(textures.get(current.hash()),ready.skin())
      ||capes&&!current.hidden()&&!current.capeHash().isEmpty()&&!Objects.equals(textures.get("cape:"+current.capeHash()),ready.cape())){
   readyAppearances.remove(owner);return original;
  }
  ResourceLocation resolvedSkin=ready.skin()==null?original.texture():ready.skin();
  ResourceLocation resolvedCape=capes?(current.hidden()?null:ready.cape()==null?original.capeTexture():ready.cape()):original.capeTexture();
  ResourceLocation elytra=Objects.equals(resolvedCape,original.capeTexture())?original.elytraTexture():elytraTexture(resolvedCape,original.elytraTexture());
  var model=ready.skin()==null?original.model():current.slim()?PlayerSkin.Model.SLIM:PlayerSkin.Model.WIDE;
  if(resolvedSkin.equals(original.texture())&&Objects.equals(resolvedCape,original.capeTexture())&&Objects.equals(elytra,original.elytraTexture())&&model==original.model())return original;
  return new PlayerSkin(resolvedSkin,ready.skin()==null?original.textureUrl():null,resolvedCape,elytra,model,ready.skin()==null&&original.secure());
 }
 private static boolean appearanceReady(Appearance profile){return (profile.hash().isEmpty()||textures.containsKey(profile.hash()))
     &&(!dev.abros.rivet.network.Protocol.supportedFeatures.contains("skin-capes")||profile.hidden()||profile.capeHash().isEmpty()||textures.containsKey("cape:"+profile.capeHash()));}
 private static void completeAwaited(){
  if(awaited.isEmpty())return;long now=System.currentTimeMillis();var ready=new ArrayList<Awaited>();
  for(var item:awaited){var profile=profiles.get(item.owner);if(now>=item.deadline||profile!=null&&appearanceReady(profile))ready.add(item);}
  awaited.removeAll(ready);for(var item:ready)item.future.complete(skin(item.owner,item.fallback));
 }
 public static java.util.concurrent.CompletableFuture<PlayerSkin> resolveFuture(UUID owner,java.util.concurrent.CompletableFuture<PlayerSkin> original){
  if(vanillaLookup.get())return original;
  int generation=epoch;
  return original.thenComposeAsync(fallback->{
   if(generation!=epoch||owner==null||!available())return java.util.concurrent.CompletableFuture.completedFuture(fallback);
   PlayerSkin resolved=skin(owner,fallback);var profile=profiles.get(owner);
   if(resolved!=fallback||profile!=null&&appearanceReady(profile)||awaited.size()>=128)return java.util.concurrent.CompletableFuture.completedFuture(resolved);
   var result=new java.util.concurrent.CompletableFuture<PlayerSkin>();awaited.add(new Awaited(owner,fallback,System.currentTimeMillis()+5000,result));return result;
  },Minecraft.getInstance());
 }
 public static PlayerSkin vanillaSkin(com.mojang.authlib.GameProfile profile){
  boolean previous=vanillaLookup.get();vanillaLookup.set(true);
  try{return Minecraft.getInstance().getSkinManager().getInsecureSkin(profile);}finally{vanillaLookup.set(previous);}
 }
 static PlayerSkin ordinarySkin(){
  var mc=Minecraft.getInstance();if(mc.player==null)return DefaultPlayerSkin.get(new UUID(0,0));
  var original=vanillaSkin(mc.player.getGameProfile());var p=profiles.get(mc.player.getUUID());if(p==null)return original;
  String hash=p.fallbackHash();
  String official=p.officialCapeHash();if(!official.isEmpty()){var cape=capeTexture(official);if(cape!=null)original=new PlayerSkin(original.texture(),original.textureUrl(),cape,elytraTexture(cape,original.elytraTexture()),original.model(),original.secure());}
  var texture=texture(hash);return texture==null?original:new PlayerSkin(texture,null,original.capeTexture(),original.elytraTexture(),p.fallbackSlim()?PlayerSkin.Model.SLIM:PlayerSkin.Model.WIDE,false);
 }
 static PlayerSkin skin(UUID owner){
  var c=Minecraft.getInstance().getConnection();var info=c==null?null:c.getPlayerInfo(owner);PlayerSkin original;
  boolean previous=vanillaLookup.get();vanillaLookup.set(true);
  try{original=info==null?DefaultPlayerSkin.get(owner):info.getSkin();}finally{vanillaLookup.set(previous);}
  return skin(owner,original);
 }
}
