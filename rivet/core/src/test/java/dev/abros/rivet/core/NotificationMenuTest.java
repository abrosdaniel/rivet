package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class NotificationMenuTest {
    @TempDir Path root;
    private static CommunityStore.Actor actor(String name) { return new CommunityStore.Actor(UUID.randomUUID().toString(),name,true,false); }
    private static JsonObject input(String section,String op) { var value=new JsonObject();value.addProperty("section",section);value.addProperty("op",op);value.addProperty("request","wire-request");return value; }

    @Test void inboxPaginationOwnershipAndCallerRollbackKeepTheFacadeContract() throws Exception {
        var database=TestDatabase.database(root);var store=new CommunityStore(database,CommunityStore.defaults());
        var owner=actor("Owner");var other=actor("Other");store.seen(owner);store.seen(other);
        store.transaction(()->{for(int i=0;i<12;i++)store.note(owner.id(),"notifications","","Notice "+i);store.note(other.id(),"notifications","","Private other");});
        var request=input("notifications","list");var first=store.request(owner,request);
        assertEquals("wire-request",Json.str(first,"request"));assertEquals("notifications",Json.str(first,"section"));
        for(String key:List.of("config","trashDays","unread","preferences","groups","canCreate","page","nextCursor","entries","notificationCategories"))assertTrue(first.has(key),key);
        assertEquals(10,first.getAsJsonArray("entries").size());assertEquals(12,first.get("unread").getAsInt());
        request.add("cursor",first.get("nextCursor"));var second=store.request(owner,request);assertEquals(2,second.getAsJsonArray("entries").size());
        var ids=new java.util.HashSet<String>();for(var page:List.of(first,second))for(var row:page.getAsJsonArray("entries"))assertTrue(ids.add(Json.str(row.getAsJsonObject(),"id")));
        var open=input("notifications","noticeOpen");open.add("id",first.getAsJsonArray("entries").get(0).getAsJsonObject().get("id"));
        assertThrows(CommunityFailure.class,()->store.request(other,open));
        assertThrows(IllegalStateException.class,()->store.transaction(()->{assertTrue(store.request(owner,open).getAsJsonObject("notice").get("read").getAsBoolean());throw new IllegalStateException("rollback");}));
        assertEquals(12,store.unread(owner.id()));var read=store.request(owner,open);assertEquals(11,read.get("unread").getAsInt());assertEquals(1,store.unread(other.id()));
        assertFalse(read.toString().contains("Private other"));assertEquals(10,read.getAsJsonArray("entries").size());
    }

    @Test void legacyHomePreferencesAndReplayedReceiptsDoNotReapplyOldSettings() throws Exception {
        var database=TestDatabase.database(root);var store=new CommunityStore(database,CommunityStore.defaults());var owner=actor("Owner");store.seen(owner);
        var old=input("home","preferences");old.addProperty("action","community");old.add("preferencePatch",Json.parse("{\"category\":\"help\",\"muted\":true}"));old=MenuCommands.prepare(old,System.currentTimeMillis());
        var first=store.request(owner,old);assertEquals("home",Json.str(first,"section"));assertTrue(first.getAsJsonObject("preferences").getAsJsonArray("muted").contains(new com.google.gson.JsonPrimitive("help")));
        var newer=input("notifications","preferences");newer.addProperty("action","community");newer.add("preferencePatch",Json.parse("{\"category\":\"help\",\"muted\":false}"));newer=MenuCommands.prepare(newer,System.currentTimeMillis());store.request(owner,newer);
        var replay=store.request(owner,old);assertTrue(replay.get("replayed").getAsBoolean());assertTrue(replay.getAsJsonObject("preferences").getAsJsonArray("muted").isEmpty());
        var invalid=input("notifications","preferences");invalid.add("preferencePatch",Json.parse("{\"category\":\"unknown:type!\",\"muted\":true}"));assertThrows(IllegalArgumentException.class,()->store.request(owner,invalid));assertTrue(store.preferences(owner.id()).getAsJsonArray("muted").isEmpty());
    }

    @Test void groupContextProjectsOnlyOwnedOpenIdsAndTitlesEvenWithLargeRelationSets() throws Exception {
        var database=TestDatabase.database(root);var store=new CommunityStore(database,CommunityStore.defaults());var owner=actor("Owner");var other=actor("Other");store.seen(owner);store.seen(other);
        var ids=new ArrayList<String>();
        for(int i=0;i<3;i++){var create=input("groups","create");create.addProperty("title","Group "+i);create.addProperty("description","Private detail "+"x".repeat(1000));create.addProperty("type","Команда");ids.add(Json.str(store.request(owner,create).getAsJsonObject("detail"),"id"));}
        database.communityTransaction(()->{
            try(var q=database.connection().prepareStatement("INSERT INTO community_relations(document,kind,actor,value) VALUES(?,'members',?,'\"member\"')")){
                for(String id:ids)for(int i=0;i<1000;i++){q.setString(1,id);q.setString(2,UUID.randomUUID().toString());q.addBatch();}q.executeBatch();
            }
            try(var q=database.connection().prepareStatement("UPDATE documents SET body=jsonb_set(body,'{status}','\"closed\"') WHERE id=?")){q.setString(1,ids.get(1));q.executeUpdate();}return null;
        });
        var rows=store.inTransaction(()->store.memberGroups(owner.id()));assertEquals(List.of(ids.get(2),ids.get(0)),rows.stream().map(row->Json.str(row,"id")).toList());
        for(var row:rows)assertEquals(Set.of("id","title"),row.keySet());assertTrue(rows.toString().length()<300);
        assertTrue(store.inTransaction(()->store.memberGroups(other.id())).isEmpty());
        var inbox=store.request(owner,input("notifications","list"));assertEquals(2,inbox.getAsJsonArray("groups").size());assertFalse(inbox.toString().contains("Private detail"));
        var hud=store.request(owner,input("home","hud"));assertEquals(2,hud.getAsJsonArray("groups").size());assertFalse(hud.toString().contains("Private detail"));
        long stored=database.communityTransaction(()->{try(var q=database.connection().createStatement();var count=q.executeQuery("SELECT count(*) FROM community_relations WHERE kind='members'")){count.next();return count.getLong(1);}});assertEquals(3003,stored);
    }
}
