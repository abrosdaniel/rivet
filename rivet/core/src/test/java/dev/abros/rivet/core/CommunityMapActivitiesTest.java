package dev.abros.rivet.core;

import com.google.gson.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres") class CommunityMapActivitiesTest {
 @TempDir Path temp;PgDatabase db;CommunityStore store;
 CommunityStore.Actor owner=new CommunityStore.Actor(UUID.randomUUID().toString(),"Owner",false,false),other=new CommunityStore.Actor(UUID.randomUUID().toString(),"Other",false,false),admin=new CommunityStore.Actor(UUID.randomUUID().toString(),"Admin",true,false);
 @BeforeEach void init()throws Exception{db=TestDatabase.database(temp);store=new CommunityStore(db,CommunityStore.defaults());store.seen(owner);store.seen(other);store.seen(admin);}
 JsonObject input(String source){var q=new JsonObject();q.addProperty("section","home");q.addProperty("op","mapActivities");q.addProperty("source",source);return q;}
 JsonArray points(CommunityStore target,CommunityStore.Actor actor)throws Exception{return target.request(actor,input("groupmarkers")).getAsJsonArray("activities");}
 String group()throws Exception{
  var create=Json.parse("{\"section\":\"groups\",\"op\":\"create\",\"title\":\"Group\",\"description\":\"Shared locations\",\"type\":\"Команда\"}");
  String id=Json.str(store.request(owner,create).getAsJsonObject("detail"),"id");
  var place=Json.parse("{\"section\":\"groups\",\"op\":\"plusItemSave\",\"kind\":\"place\",\"title\":\"Meeting point\",\"description\":\"Members only\"}");place.addProperty("id",id);place.add("location",new CommunityLocation("Meeting point","minecraft:overworld",12,64,-8,true).json());store.request(owner,place);return id;
 }
 void membership(String id,boolean active)throws Exception{db.communityTransaction(()->{var group=store.get(id);if(active)group.getAsJsonObject("members").addProperty(other.id(),"member");else group.getAsJsonObject("members").remove(other.id());store.put(group);return null;});}
 @Test void groupMarkersRecheckCurrentMembershipAndModuleVisibility()throws Exception{
  String id=group();assertEquals(1,points(store,owner).size());assertEquals(1,points(store,admin).size());assertTrue(points(store,other).isEmpty());
  membership(id,true);var visible=points(store,other);assertEquals(1,visible.size());assertEquals(id,Json.str(visible.get(0).getAsJsonObject(),"group"));
  membership(id,false);assertTrue(points(store,other).isEmpty());
  var disabled=new CommunityStore(db,CommunityStore.defaults(),ServerSettings.parse(FeatureModulesTest.disabled("groups")).modules());assertTrue(points(disabled,admin).isEmpty());
  var config=CommunityStore.defaults();config.getAsJsonArray("sections").remove(new JsonPrimitive("groups"));var hidden=new CommunityStore(db,config);assertTrue(points(hidden,admin).isEmpty());
 }
 @Test void retiredLayerRequestsCannotExposeStoredGroupMarkers()throws Exception{
  group();for(String source:RetiredFeatures.IDS)assertEquals(CommunityFailure.Code.UNAVAILABLE,assertThrows(CommunityFailure.class,()->store.request(admin,input(source))).code());
  assertThrows(IllegalArgumentException.class,()->store.request(admin,input("unknown")));assertEquals(1,points(store,owner).size());
 }
}
