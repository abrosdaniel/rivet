package dev.abros.rivet.core;

import com.google.gson.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class PlayerListTest {
    @TempDir Path root;
    PgDatabase database;CommunityStore store;
    @BeforeEach void open() throws Exception {
        database=TestDatabase.database(root);store=new CommunityStore(database,CommunityStore.defaults());
    }
    static UUID id(int n){return UUID.fromString(String.format(Locale.ROOT,"00000000-0000-0000-0000-%012d",n));}
    void person(int n) throws Exception {store.seen(new CommunityStore.Actor(id(n).toString(),"Player"+n,false,false));}
    JsonObject one(JsonObject page){return page.getAsJsonArray("entries").get(0).getAsJsonObject();}

    @Test void onlinePagesUseStableUuidOrderAndPreserveExistingCursorScopes() throws Exception {
        var online=new ArrayList<PlayerList.Online>();
        for(int n=25;n>0;n--) {person(n);online.add(new PlayerList.Online(id(n),"Player"+n,null,null));}
        var service=new PlayerList(store,null);
        var first=service.read(id(99),new PlayerList.Query("PLAYER","",true),online,Map.of());
        assertEquals(20,first.getAsJsonArray("entries").size());assertEquals(id(1).toString(),Json.str(one(first),"uuid"));
        String cursor=Json.str(first,"nextCursor");assertEquals(id(20).toString(),PlayerCursor.after(cursor,"online:PLAYER"));
        var next=service.read(id(99),new PlayerList.Query("PLAYER",cursor,true),online,Map.of());
        assertEquals(5,next.getAsJsonArray("entries").size());assertEquals(id(21).toString(),Json.str(one(next),"uuid"));
        assertEquals("",Json.str(next,"nextCursor"));assertTrue(one(next).get("online").getAsBoolean());
        assertThrows(CommunityFailure.class,()->service.read(id(99),new PlayerList.Query("changed",cursor,true),online,Map.of()));
    }

    @Test void offlineProfilesAndStatisticsRespectPrivacyIncludingForAnAdministrator() throws Exception {
        person(1);person(2);
        store.seen(new CommunityStore.Actor(id(2).toString(),"Player2",true,false));
        var stats=new PlayerStatistics(database,PlayerStatistics.Settings.defaults());
        stats.checkpoint(new PlayerStatistics.Checkpoint(id(1),UUID.randomUUID(),1000,2000,1000,2,false));
        database.transaction(()->{
            try(var query=database.connection().prepareStatement("INSERT INTO community_profile(player,about,interests) VALUES(?,?,?)")){
                query.setString(1,id(1).toString());query.setString(2,"Private profile");query.setString(3,"Private interests");query.executeUpdate();
            }return null;
        });
        store.record("profile-privacy",id(1).toString(),Json.parse("{\"mode\":\"private\",\"statistics\":false}"));
        var service=new PlayerList(store,stats);var query=new PlayerList.Query("Player1","",false);
        var other=one(service.read(id(2),query,List.of(),Map.of()));
        assertFalse(other.get("online").getAsBoolean());assertFalse(other.has("about"));assertFalse(other.has("statistics"));
        var self=one(service.read(id(1),query,List.of(),Map.of()));
        assertEquals("Private profile",Json.str(self,"about"));assertTrue(self.has("statistics"));
        store.record("profile-privacy",id(1).toString(),Json.parse("{\"mode\":\"public\",\"statistics\":true}"));
        var visible=one(service.read(id(2),query,List.of(),Map.of()));
        assertEquals("Private interests",Json.str(visible,"interests"));assertEquals(1000,visible.getAsJsonObject("statistics").get("totalMillis").getAsLong());
    }

    @Test void onlyCapturedOnlineMetadataIsAttachedAndStatisticsCapabilityIsOptional() throws Exception {
        person(1);person(2);
        var online=List.of(new PlayerList.Online(id(1),"Player1","[Member]"," +"));
        var page=new PlayerList(store,null).read(id(1),new PlayerList.Query("Player","",false),online,Map.of(id(1),9000L));
        var first=one(page);var second=page.getAsJsonArray("entries").get(1).getAsJsonObject();
        assertEquals("[Member]",Json.str(first,"prefix"));assertTrue(first.get("online").getAsBoolean());assertFalse(first.has("statistics"));
        assertFalse(second.get("online").getAsBoolean());assertFalse(second.has("prefix"));
    }
}
