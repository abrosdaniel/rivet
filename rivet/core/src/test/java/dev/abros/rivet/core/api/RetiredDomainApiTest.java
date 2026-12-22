package dev.abros.rivet.core.api;

import dev.abros.rivet.api.*;
import dev.abros.rivet.core.*;
import dev.abros.rivet.core.auth.AuthStore;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class RetiredDomainApiTest {
 @TempDir Path root;
 @Test void retiredDomainsRejectReadsWritesAndSubscriptionsWithoutRemovingData()throws Exception{
  var db=TestDatabase.database(root);var store=new CommunityStore(db,CommunityStore.defaults());var settings=ServerSettings.parse(ServerSettings.template());UUID player=UUID.randomUUID();store.seen(new CommunityStore.Actor(player.toString(),"Player",false,false));
  try(var keys=new ApiKeys(db,new ApiKeys.Limits(100,8,1000,30,30,1000),Clock.systemUTC());var sessions=new PlayerSessions(keys,new AuthStore(db),false,Clock.systemUTC(),24,100);var domains=new JavaDomains(db,store,settings)){
   var issued=keys.create(root,"legacyapp",ApiKeys.SCOPES,1,1000);String secret=Files.readString(issued.deliveryFile()).trim();var grant=keys.authorize(secret,"sessions.link");var challenge=sessions.challenge(grant);sessions.confirm(challenge.code(),"legacyapp",player.toString(),"Player");String token=sessions.exchange(grant,challenge.code(),challenge.pollToken()).token();
   var domain=new DomainRest(keys,sessions,store,new CommunityApiResources(db,store,settings)).commands(new CommunityApiCommands(db,store,settings));var rest=new RestApi(RestApiTest.feed(),RestApi.authorization(keys),RestApiTest.settings(Set.of()),domain);var headers=Map.of("Authorization",List.of("Bearer "+secret),"X-Rivet-Session",List.of(token));var watch=new DomainSubscriptions(domain);
   for(String id:List.of("tasks","events","board","polls","ideas")){
    assertFalse(domain.capabilities().contains("rest."+id+".read"));
    var read=rest.handle(new RestApi.Request("GET","/api/v1/"+id,headers));assertEquals(503,read.status(),read.body());assertTrue(read.body().contains("UNAVAILABLE"));
    var write=rest.handle(new RestApi.Request("POST","/api/v1/"+id,headers,"{}"));assertEquals(503,write.status(),write.body());
    assertEquals(ApiException.Code.UNAVAILABLE,assertThrows(ApiException.class,()->watch.snapshot(grant,new DomainSubscriptions.Target(id,Map.of(),token),null)).code());
   }
   var view=domains.connect("legacy_mod",player);
   var failure=assertThrows(CompletionException.class,()->view.tasks(Optional.empty(),"").join());assertInstanceOf(ApiException.class,failure.getCause());assertEquals(ApiException.Code.UNAVAILABLE,((ApiException)failure.getCause()).code());
   for (var retired : DomainData.Community.values()) if (retired != DomainData.Community.GROUPS) {
    unavailable(view.community(retired, ""));
    unavailable(view.document(retired, UUID.randomUUID()));
    unavailable(new DomainWatch.CommunityList(retired).read(view));
   }
   unavailable(view.task(UUID.randomUUID()));
   unavailable(view.taskDetails(UUID.randomUUID(), 0, 0, OptionalLong.empty()));
   unavailable(view.eventSchedule(UUID.randomUUID()));
   int commands = 0;
   for (var type : DomainCommand.class.getPermittedSubclasses()) if (type.isAnnotationPresent(Deprecated.class)) {
    var constructor = type.getConstructors()[0];
    var arguments = Arrays.stream(constructor.getParameterTypes()).map(RetiredDomainApiTest::argument).toArray();
    unavailable(view.execute(UUID.randomUUID(), System.currentTimeMillis(), (DomainCommand) constructor.newInstance(arguments)));
    commands++;
   }
   assertEquals(29, commands, "Retired public constructors must remain callable");
   for (var action : DomainCommand.Action.values()) if (DomainCommand.Action.class.getField(action.name()).isAnnotationPresent(Deprecated.class))
    unavailable(view.execute(UUID.randomUUID(), System.currentTimeMillis(), new DomainCommand.CommunityAction(UUID.randomUUID(), 1, action, "", List.of())));
   assertNotNull(view.community(DomainData.Community.GROUPS,"").join());
   var fixture = root.resolve("legacy-consumer.jar");
   try (var input = getClass().getResourceAsStream("/compatibility/v2_12_3/consumer.jar")) {
    assertNotNull(input);Files.copy(input, fixture);
   }
   try (var input = getClass().getResourceAsStream("/compatibility/v2_12_3/provenance.json")) {
    assertNotNull(input);
    var provenance = com.google.gson.JsonParser.parseString(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
    assertEquals(provenance.get("consumerJarSha256").getAsString(), java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(fixture))));
   }
   // This bytecode was built against the historical API, never recompiled by this test/build.
   try (var loader = new java.net.URLClassLoader(new java.net.URL[]{fixture.toUri().toURL()}, DomainApi.class.getClassLoader())) {
    var consumer = Class.forName("compatibility.v2_12_3.LegacyConsumer", true, loader);
    for (var pending : (List<?>) consumer.getMethod("retired", DomainApi.class).invoke(null, view))
     unavailable((java.util.concurrent.CompletableFuture<?>) pending);
    assertNotNull(((java.util.concurrent.CompletableFuture<?>) consumer.getMethod("active", DomainApi.class).invoke(null, view)).join());
   }
  }
 }
 private static void unavailable(java.util.concurrent.CompletableFuture<?> result) {
  var failure = assertThrows(CompletionException.class, result::join);
  assertEquals(ApiException.Code.UNAVAILABLE, assertInstanceOf(ApiException.class, failure.getCause()).code());
 }
 private static Object argument(Class<?> type) {
  if(type == UUID.class)return UUID.randomUUID();
  if(type == String.class)return "legacy";
  if(type == long.class)return 1L;
  if(type == int.class)return 1;
  if(type == boolean.class)return false;
  if(type == Optional.class)return Optional.empty();
  if(type == List.class)return List.of();
  throw new IllegalArgumentException("Uncovered legacy constructor argument: " + type.getName());
 }
}
