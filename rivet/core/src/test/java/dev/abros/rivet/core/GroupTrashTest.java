package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class GroupTrashTest {
    @TempDir Path root;
    private final CommunityStore.Actor owner = new CommunityStore.Actor(UUID.randomUUID().toString(), "Owner", true, false);
    private static final long DAY = 86400000L;

    @Test void deletingLiveNoticesInvalidatesOnlyAffectedRecipientsAndRollsBackTogether() throws Exception {
        var db=TestDatabase.database(root);var store=new CommunityStore(db,CommunityStore.defaults());String id=create(store);
        String recipient=UUID.randomUUID().toString(),other=UUID.randomUUID().toString();
        db.communityTransaction(()->{
            store.note(recipient,"groups",id,"One");store.note(recipient,"groups",id,"Two");store.note(other,"groups",id,"Other");
            try(var q=db.connection().prepareStatement("INSERT INTO notices(recipient,body) VALUES(?,jsonb_build_object('section','groups','target',?::text,'routeSection','tasks'))")){q.setString(1,other);q.setString(2,id);q.executeUpdate();}
            try(var q=db.connection().createStatement()){q.executeUpdate("DELETE FROM community_events");}return null;
        });
        assertThrows(IllegalStateException.class,()->store.transaction(()->{store.request(owner,request("delete",id));throw new IllegalStateException("rollback notice removal");}));
        assertEquals(4,count(db,"notices"));assertEquals(0,count(db,"community_events"));assertEquals("open",Json.str(body(db,id),"status"));
        store.request(owner,request("delete",id));assertEquals(1,count(db,"notices"));
        db.communityTransaction(()->{try(var q=db.connection().createStatement();var rows=q.executeQuery("SELECT recipient,entity FROM community_events WHERE topic='notifications' ORDER BY recipient")) {
            var found=new java.util.HashSet<String>();while(rows.next()){assertTrue(found.add(rows.getString(1)));assertEquals("",rows.getString(2));}
            assertEquals(java.util.Set.of(recipient,other),found);
        }return null;});
        assertEquals(0,store.retentionPreview(System.currentTimeMillis()+31*DAY).get("trash").getAsInt());
    }

    @Test void explicitDeleteSurvivesRestartAndRestoreClearsTheServerOwnedMarker() throws Exception {
        var db=TestDatabase.database(root);var store=new CommunityStore(db,CommunityStore.defaults());
        String id=create(store);assertFalse(body(db,id).has(GroupTrash.MARKER));
        var place=request("plusItemSave",id);place.addProperty("kind","place");place.addProperty("title","Current marker");place.addProperty("description","");
        place.add("location",new CommunityLocation("Current","minecraft:overworld",1,64,2,true).json());store.request(owner,place);
        var deleted=store.request(owner,request("delete",id));
        assertEquals(1,body(db,id).get(GroupTrash.MARKER).getAsInt());assertFalse(deleted.getAsJsonObject("detail").has(GroupTrash.MARKER));
        assertEquals(0,store.retentionPreview(System.currentTimeMillis()).get("trash").getAsInt());
        store.request(owner,request("restore",id));assertFalse(body(db,id).has(GroupTrash.MARKER));
        var malicious=request("edit",id);malicious.addProperty(GroupTrash.MARKER,1);malicious.addProperty("status","deleted");malicious.addProperty("deletedAt",1);
        malicious.addProperty("title","Still live");malicious.addProperty("description","Owner edit");malicious.addProperty("type","Команда");store.request(owner,malicious);
        assertEquals("open",Json.str(body(db,id),"status"));assertFalse(body(db,id).has(GroupTrash.MARKER));assertFalse(body(db,id).has("deletedAt"));
        store.request(owner,request("delete",id));
        long future=System.currentTimeMillis()+31*DAY;
        try(var restarted=new PgDatabase(TestDatabase.settings())) {
            var afterRestart=new CommunityStore(restarted,CommunityStore.defaults());
            assertEquals(1,afterRestart.retentionPreview(future).get("trash").getAsInt());
            afterRestart.purgeDeleted(future);assertNull(body(restarted,id));
            assertEquals(0,count(restarted,"community_relations"));assertEquals(0,count(restarted,"community_group_items"));assertEquals(0,afterRestart.retentionPreview(future).get("trash").getAsInt());
        }
    }

    @Test void concurrentRestoreCommitsBeforeRetentionAndPreventsPhysicalDeletion() throws Exception {
        var db=TestDatabase.database(root);var store=new CommunityStore(db,CommunityStore.defaults());String id=create(store);store.request(owner,request("delete",id));
        var restored=new java.util.concurrent.CountDownLatch(1);var commit=new java.util.concurrent.CountDownLatch(1);var purgeStarted=new java.util.concurrent.CountDownLatch(1);
        try(var executor=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var restore=executor.submit(()->{store.transaction(()->{store.request(owner,request("restore",id));restored.countDown();assertTrue(commit.await(5,java.util.concurrent.TimeUnit.SECONDS));});return null;});
            assertTrue(restored.await(5,java.util.concurrent.TimeUnit.SECONDS));
            var purge=executor.submit(()->{purgeStarted.countDown();store.purgeDeleted(System.currentTimeMillis()+31*DAY);return null;});
            try {assertTrue(purgeStarted.await(5,java.util.concurrent.TimeUnit.SECONDS));assertThrows(java.util.concurrent.TimeoutException.class,()->purge.get(100,java.util.concurrent.TimeUnit.MILLISECONDS));}
            finally {commit.countDown();}
            restore.get(5,java.util.concurrent.TimeUnit.SECONDS);purge.get(5,java.util.concurrent.TimeUnit.SECONDS);
        }finally {commit.countDown();}
        var group=body(db,id);assertEquals("open",Json.str(group,"status"));assertFalse(group.has(GroupTrash.MARKER));
    }

    @Test void linkedHistoricalRecordsAndNoticesSurviveDeleteRestartAndRetention() throws Exception {
        var db=TestDatabase.database(root);var store=new CommunityStore(db,CommunityStore.defaults());var ids=new ArrayList<String>();
        for(String kind:List.of("task","document","relation","event-preference","record","notice","place-code","place-stock")) {
            String id=create(store);ids.add(id);
            db.communityTransaction(()->{seedReference(db,id,kind);return null;});
            var attempt=request("edit",id);attempt.addProperty("title","Safe");attempt.addProperty("description","Keep archive");attempt.addProperty("type","Команда");
            attempt.addProperty(GroupTrash.MARKER,0);attempt.add("votes",new JsonObject());attempt.add("members",new JsonObject());store.request(owner,attempt);
            var delete=request("delete",id);delete.addProperty(GroupTrash.MARKER,0);store.request(owner,delete);
            assertEquals(1,body(db,id).get(GroupTrash.MARKER).getAsInt());
        }
        var tables=List.of("documents","community_group_items","community_task_codes","community_task_stocks","community_relations","community_event_preferences","records","notices");
        var counts=new ArrayList<Long>();for(String table:tables)counts.add(count(db,table));
        assertEquals(1,count(db,"notices")); // The archive notice survived the immediate delete path.
        try(var restarted=new PgDatabase(TestDatabase.settings())) {
            var restored=new CommunityStore(restarted,CommunityStore.defaults());long future=System.currentTimeMillis()+31*DAY;
            assertEquals(0,restored.retentionPreview(future).get("trash").getAsInt());restored.purgeDeleted(future);
            for(String id:ids)assertNotNull(body(restarted,id));
            for(int i=0;i<tables.size();i++)assertEquals(counts.get(i),count(restarted,tables.get(i)),tables.get(i));
        }
    }

    @Test void previewMatchesBoundedDeletionRollbackAndDisabledGroupsRemainUntouched() throws Exception {
        var db=TestDatabase.database(root);var store=new CommunityStore(db,CommunityStore.defaults());long now=System.currentTimeMillis();
        db.communityTransaction(()->{
            try(var q=db.connection().prepareStatement("INSERT INTO documents(id,section,body) VALUES(?,'groups',?::jsonb)")) {
                for(int i=0;i<268;i++) {
                    var body=new JsonObject();body.addProperty("section","groups");body.addProperty("status","deleted");body.addProperty("deletedAt",i==267?now:1);
                    if(i<259||i==267)GroupTrash.mark(body);q.setString(1,"trash-"+i);q.setString(2,body.toString());q.addBatch();
                }q.executeBatch();
            }return null;
        });
        var disabled=new CommunityStore(db,CommunityStore.defaults(),ServerSettings.parse(FeatureModulesTest.disabled("groups")).modules());
        assertEquals(0,disabled.retentionPreview(now).get("trash").getAsInt());disabled.purgeDeleted(now);assertEquals(268,count(db,"documents"));
        assertEquals(259,store.retentionPreview(now).get("trash").getAsInt());
        assertThrows(IllegalStateException.class,()->store.transaction(()->{store.purgeDeleted(now);throw new IllegalStateException("rollback retention");}));
        assertEquals(268,count(db,"documents"));assertEquals(0,count(db,"community_events"));
        store.purgeDeleted(now);assertEquals(140,count(db,"documents"));assertEquals(131,store.retentionPreview(now).get("trash").getAsInt());
        store.purgeDeleted(now);assertEquals(12,count(db,"documents"));store.purgeDeleted(now);assertEquals(9,count(db,"documents"));
        assertEquals(0,store.retentionPreview(now).get("trash").getAsInt());assertEquals(259,count(db,"community_events"));
        assertNotNull(body(db,"trash-267"));for(int i=259;i<267;i++)assertNotNull(body(db,"trash-"+i));
    }

    private String create(CommunityStore store) throws Exception {
        var request=request("create","");request.addProperty("title","Trash lifecycle");request.addProperty("description","Archive protection");request.addProperty("type","Команда");
        request.addProperty(GroupTrash.MARKER,1); // Untrusted create cannot grant purge eligibility.
        return Json.str(store.request(owner,request).getAsJsonObject("detail"),"id");
    }
    private static JsonObject request(String op,String id) {
        var input=new JsonObject();input.addProperty("section","groups");input.addProperty("op",op);input.addProperty("id",id);return input;
    }
    private void seedReference(PgDatabase db,String id,String kind) throws Exception {
        switch(kind) {
            case "task","place-code","place-stock" -> {
                try(var q=db.connection().prepareStatement("INSERT INTO community_group_items(id,group_id,kind,body) VALUES(?,?,?,?::jsonb)")) {
                    String itemKind=kind.equals("task")?"task":"place";var item=new JsonObject();item.addProperty("kind",itemKind);item.addProperty("title","Saved");item.addProperty("description","");
                    if(itemKind.equals("place"))item.add("location",new CommunityLocation("Saved","minecraft:overworld",0,64,0,true).json());
                    q.setString(1,"item-"+id);q.setString(2,id);q.setString(3,itemKind);q.setString(4,item.toString());q.executeUpdate();
                }
                if(!kind.equals("place-stock"))try(var q=db.connection().prepareStatement("INSERT INTO community_task_codes VALUES(?,?)")) {q.setString(1,"item-"+id);q.setString(2,"code-"+id);q.executeUpdate();}
                if(!kind.equals("place-code"))try(var q=db.connection().prepareStatement("INSERT INTO community_task_stocks VALUES(?,?,?::jsonb)")) {q.setString(1,"world:"+id);q.setString(2,"item-"+id);q.setString(3,"{\"items\":{\"stone\":7}}");q.executeUpdate();}
            }
            case "document" -> {try(var q=db.connection().prepareStatement("INSERT INTO documents(id,section,body) VALUES(?,'events',jsonb_build_object('group',?::text))")) {q.setString(1,"event-"+id);q.setString(2,id);q.executeUpdate();}}
            case "relation" -> {try(var q=db.connection().prepareStatement("INSERT INTO community_relations VALUES(?,'votes',?,'true')")) {q.setString(1,id);q.setString(2,owner.id());q.executeUpdate();}}
            case "event-preference" -> {try(var q=db.connection().prepareStatement("INSERT INTO community_event_preferences VALUES(?,?,5)")) {q.setString(1,id);q.setString(2,owner.id());q.executeUpdate();}}
            case "record" -> {try(var q=db.connection().prepareStatement("INSERT INTO records(namespace,id,body) VALUES('tasks',?,jsonb_build_object('group',?::text))")) {q.setString(1,"legacy-"+id);q.setString(2,id);q.executeUpdate();}}
            case "notice" -> {try(var q=db.connection().prepareStatement("INSERT INTO notices(recipient,body) VALUES(?,jsonb_build_object('section','groups','target',?::text,'routeSection','tasks','routeId','legacy-task'))")) {q.setString(1,owner.id());q.setString(2,id);q.executeUpdate();}}
            default -> throw new IllegalArgumentException(kind);
        }
    }
    private static JsonObject body(PgDatabase db,String id) throws Exception {
        return db.communityTransaction(()->{try(var q=db.connection().prepareStatement("SELECT body FROM documents WHERE id=?")) {q.setString(1,id);try(var rows=q.executeQuery()){return rows.next()?Json.parse(rows.getString(1)):null;}}});
    }
    private static long count(PgDatabase db,String table) throws Exception {
        return db.communityTransaction(()->{try(var q=db.connection().createStatement();var rows=q.executeQuery("SELECT count(*) FROM "+table)){rows.next();return rows.getLong(1);}});
    }
}
