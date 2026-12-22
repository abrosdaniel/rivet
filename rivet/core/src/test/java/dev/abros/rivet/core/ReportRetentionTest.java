package dev.abros.rivet.core;

import com.google.gson.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class ReportRetentionTest {
    @TempDir Path root;
    PgDatabase database;CommunityStore store;CommunityReports reports;
    final String staff=UUID.randomUUID().toString();
    @BeforeEach void connect()throws Exception{database=TestDatabase.database(root);store=new CommunityStore(database,CommunityStore.defaults());reports=new CommunityReports(store);}
    private String submit(long at)throws Exception{return reports.submit(UUID.randomUUID(),"Reporter",Json.parse("{\"message\":\"Old open issue\",\"resolvedAt\":1}"),at);}
    private JsonObject command(String id,String operation)throws Exception{
        var result=new JsonObject();result.addProperty("operation",operation);result.addProperty("id",id);
        result.addProperty("revision",store.record("reports",id).get("revision").getAsLong());
        result.addProperty("operationId",UUID.randomUUID().toString());result.addProperty("issuedAt",System.currentTimeMillis());return result;
    }
    private void state(String id,String status)throws Exception{var command=command(id,"state");command.addProperty("status",status);command.addProperty("resolvedAt",1);reports.manageRequest(staff,"Staff",command);}
    private void clearEvents()throws Exception{database.communityTransaction(()->{try(var q=database.connection().createStatement()){q.executeUpdate("DELETE FROM community_events");}return null;});}

    @Test void aNewResolutionDoesNotImmediatelyPurgeAnOldOpenReport() throws Exception {
        long now=System.currentTimeMillis();String id=submit(now-40*86400000L);
        assertFalse(store.record("reports",id).has("resolvedAt"));state(id,"resolved");
        assertTrue(store.record("reports",id).get("resolvedAt").getAsLong()>=now);
        reports.prune(System.currentTimeMillis());
        assertNotNull(store.record("reports",id),"A report closed now must retain its full configured recovery period");
        assertEquals(0,store.retentionPreview(System.currentTimeMillis()).get("reports").getAsInt());
        // Restart creates a new owner facade, without rewriting persisted lifecycle timestamps.
        reports=new CommunityReports(new CommunityStore(database,CommunityStore.defaults()));
        assertEquals(1,reports.list(0).size());reports.prune(now+31*86400000L);assertNull(store.record("reports",id));
    }

    @Test void reopenReplyAndBulkUseServerOwnedResolutionTimeAndReplayDoesNotExtendIt()throws Exception{
        long now=System.currentTimeMillis();String id=submit(now-40*86400000L);state(id,"resolved");
        long resolved=store.record("reports",id).get("resolvedAt").getAsLong();state(id,"resolved");
        assertEquals(resolved,store.record("reports",id).get("resolvedAt").getAsLong());
        state(id,"waiting");assertFalse(store.record("reports",id).has("resolvedAt"));reports.prune(now);assertNotNull(store.record("reports",id));
        reports.reply(id,"Staff","New reply",true);assertTrue(store.record("reports",id).get("resolvedAt").getAsLong()>=resolved);
        reports.reply(id,"Staff","Reopened",false);assertFalse(store.record("reports",id).has("resolvedAt"));
        var bulk=command(id,"bulkApply");bulk.addProperty("change","resolved");var refs=new JsonArray();var ref=new JsonObject();ref.addProperty("id",id);ref.add("revision",bulk.get("revision"));refs.add(ref);bulk.add("items",refs);
        clearEvents();reports.manageRequest(staff,"Staff",bulk);var before=store.record("reports",id);assertTrue(before.get("resolvedAt").getAsLong()>=resolved);
        int events=ChangeOutbox.pending(database).size();assertTrue(reports.manageRequest(staff,"Staff",bulk).get("replayed").getAsBoolean());
        assertEquals(before,store.record("reports",id));assertEquals(events,ChangeOutbox.pending(database).size());
    }

    @Test void retentionIsBoundedPreservesOpenLegacyNoticesAndDeduplicatesPrivateHints()throws Exception{
        long now=System.currentTimeMillis(),old=now-40*86400000L;String owner=UUID.randomUUID().toString();
        database.communityTransaction(()->{
            try(var q=database.connection().prepareStatement("INSERT INTO records(namespace,id,body) VALUES('reports',?,?::jsonb)")){
                for(int n=0;n<270;n++){var body=Json.parse("{\"status\":\"resolved\",\"revision\":1}");String id=UUID.randomUUID().toString();body.addProperty("id",id);body.addProperty("uuid",owner);body.addProperty("createdAt",old);if(n%2==0)body.addProperty("resolvedAt",old);else body.addProperty("repliedAt",old);q.setString(1,id);q.setString(2,body.toString());q.addBatch();}q.executeBatch();
            }return null;
        });
        String open=submit(old),recent=submit(old);state(recent,"resolved");
        store.externalNotice(owner,LocalizedText.literal("Historical reply"),"old-report");clearEvents();
        assertEquals(270,store.retentionPreview(now).get("reports").getAsInt());reports.prune(now);
        assertEquals(16,store.records("reports").size());assertEquals(14,store.retentionPreview(now).get("reports").getAsInt());
        assertEquals(1,new NotificationStore(database).summary(List.of(UUID.fromString(owner))).get(UUID.fromString(owner)).unread());
        var events=ChangeOutbox.pending(database);assertEquals(2,events.size());
        for(var value:events){var event=value.getAsJsonObject();assertEquals("",Json.str(event,"entity"));assertEquals(Json.str(event,"topic").equals("myReports")?owner:"",Json.str(event,"recipient"));}
        reports.prune(now);assertEquals(2,store.records("reports").size());assertNotNull(store.record("reports",open));assertNotNull(store.record("reports",recent));
    }

    @Test void domainRetentionAndHintsRollBackTogether()throws Exception{
        long now=System.currentTimeMillis();String id=submit(now-40*86400000L);var row=store.record("reports",id);row.addProperty("status","resolved");row.addProperty("resolvedAt",now-40*86400000L);store.record("reports",id,row);clearEvents();
        long revision=database.revision(PgDatabase.ChangeScope.OTHER);
        assertThrows(IllegalStateException.class,()->store.transaction(()->{reports.prune(now);assertNull(store.record("reports",id));store.record("example","domain",new JsonObject());throw new IllegalStateException("rollback");}));
        assertNotNull(store.record("reports",id));assertNull(store.record("example","domain"));assertEquals(0,ChangeOutbox.pending(database).size());assertEquals(revision,database.revision(PgDatabase.ChangeScope.OTHER));
        var command=command(id,"state");command.addProperty("status","open");
        assertThrows(IllegalStateException.class,()->store.transaction(()->{reports.manageRequest(staff,"Staff",command);throw new IllegalStateException("rollback");}));
        assertEquals("resolved",Json.str(store.record("reports",id),"status"));assertEquals(0,ChangeOutbox.pending(database).size());
        assertFalse(reports.manageRequest(staff,"Staff",command).has("replayed"));assertEquals("open",Json.str(store.record("reports",id),"status"));
    }

    @Test void aConcurrentReopenIsNotDeletedAndLockedOldRowsConverge()throws Exception{
        long now=System.currentTimeMillis();String id=submit(now-40*86400000L);var row=store.record("reports",id);row.addProperty("status","resolved");row.addProperty("resolvedAt",now-40*86400000L);store.record("reports",id,row);clearEvents();
        var held=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var executor=Executors.newSingleThreadExecutor()){
            var reopen=executor.submit(()->{store.transaction(()->{store.record("reports",id);held.countDown();assertTrue(release.await(10,TimeUnit.SECONDS));state(id,"open");});return null;});
            assertTrue(held.await(5,TimeUnit.SECONDS));try{reports.prune(now);assertEquals(1,store.records("reports").size());}finally{release.countDown();}
            reopen.get(5,TimeUnit.SECONDS);reports.prune(now);assertEquals("open",Json.str(store.record("reports",id),"status"));
        }
        var old=store.record("reports",id);old.addProperty("status","resolved");old.addProperty("resolvedAt",now-40*86400000L);store.record("reports",id,old);
        var heldAgain=new CountDownLatch(1);var releaseAgain=new CountDownLatch(1);
        try(var executor=Executors.newSingleThreadExecutor()){
            var lock=executor.submit(()->{store.transaction(()->{store.record("reports",id);heldAgain.countDown();assertTrue(releaseAgain.await(10,TimeUnit.SECONDS));});return null;});
            assertTrue(heldAgain.await(5,TimeUnit.SECONDS));try{reports.prune(now);assertEquals(1,store.records("reports").size());}finally{releaseAgain.countDown();}lock.get(5,TimeUnit.SECONDS);
        }
        reports.prune(now);assertNull(store.record("reports",id));
    }
}
