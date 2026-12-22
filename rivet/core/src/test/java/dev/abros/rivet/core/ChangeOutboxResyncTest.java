package dev.abros.rivet.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class ChangeOutboxResyncTest {
    @TempDir Path root;

    @Test void compactionKeepsRecipientTopicAndOldestAgeAndLeavesNoticesIntact() throws Exception {
        var db=TestDatabase.database(root);
        var notices=new NotificationStore(db);
        db.transaction(()->{
            for(int i=0;i<300;i++) {
                var body=new JsonObject();body.addProperty("title","saved notice "+i);body.addProperty("target","target-"+i);
                notices.append("owner",body);
                ChangeOutbox.add(db,"groups","group","owner");
                ChangeOutbox.add(db,"notifications","other-private","other");
            }
            try(var q=db.connection().createStatement()){q.executeUpdate("UPDATE community_events SET created=123");}
            return null;
        });
        var batch=ChangeOutbox.prepare(db);
        assertEquals(900,batch.scanned());assertEquals(897,batch.coalesced());assertEquals(3,batch.resyncSignals());
        assertEquals(3,batch.events().size());assertFalse(batch.backlog());
        assertEquals(new ChangeOutbox.Backlog(3,1000),ChangeOutbox.backlog(db,1123));
        var owner=MenuChangeBatch.hints(batch.events(),"owner","notifications","any-old-target");
        assertEquals(1,owner.size());assertEquals("",Json.str(owner.getFirst(),"id"));
        assertTrue(MenuChangeBatch.hints(batch.events(),"stranger","notifications","").isEmpty());
        var groups=MenuChangeBatch.hints(batch.events(),"owner","groups","");
        assertEquals("group",Json.str(groups.getFirst(),"id"));
        assertEquals(200,scalar(db,"SELECT count(*) FROM notices"));
        ChangeOutbox.acknowledge(db,batch.events());
        assertEquals(0,ChangeOutbox.backlog(db,1123).pending());
        assertEquals(200,scalar(db,"SELECT count(*) FROM notices"));
    }

    @Test void oldAcknowledgementCannotConsumeBroaderReplacementOrLaterAppend() throws Exception {
        var db=TestDatabase.database(root);
        insert(db,1,"first");var old=ChangeOutbox.pending(db);
        insert(db,299,"second");var resync=ChangeOutbox.prepare(db);
        assertEquals(1,resync.events().size());assertEquals("",Json.str(resync.events().get(0).getAsJsonObject(),"entity"));
        long replacement=resync.events().get(0).getAsJsonObject().get("sequence").getAsLong();
        assertTrue(replacement>300);
        ChangeOutbox.acknowledge(db,old);
        assertEquals(resync.events(),ChangeOutbox.pending(db));
        insert(db,1,"third");ChangeOutbox.acknowledge(db,resync.events());
        var later=ChangeOutbox.pending(db);
        assertEquals(1,later.size());assertEquals("third",Json.str(later.get(0).getAsJsonObject(),"entity"));
    }

    @Test void compactionAndAcknowledgementRollbackTogether() throws Exception {
        var db=TestDatabase.database(root);insert(db,300,"original");
        assertThrows(IllegalStateException.class,()->db.transaction(()->{
            var batch=ChangeOutbox.prepare(db);assertEquals(1,batch.events().size());
            ChangeOutbox.acknowledge(db,batch.events());throw new IllegalStateException("rollback fixture");
        }));
        assertEquals(300,ChangeOutbox.backlog(db,System.currentTimeMillis()).pending());
        assertEquals(300,scalar(db,"SELECT count(*) FROM community_events WHERE entity='original'"));
        assertEquals(299,ChangeOutbox.prepare(db).coalesced());
    }

    @Test void boundedSnapshotDoesNotReadEntireOutageHistory() throws Exception {
        var db=TestDatabase.database(root);insert(db,9000,"same");
        var batch=ChangeOutbox.prepare(db);
        assertEquals(4096,batch.scanned());assertEquals(4095,batch.coalesced());assertTrue(batch.backlog());
        assertEquals(256,batch.events().size());assertEquals(4905,ChangeOutbox.backlog(db,System.currentTimeMillis()).pending());
        int attempts=0;
        do {ChangeOutbox.acknowledge(db,batch.events());batch=ChangeOutbox.prepare(db);attempts++;assertTrue(attempts<10);}
        while(!batch.events().isEmpty());
        assertEquals(0,ChangeOutbox.backlog(db,System.currentTimeMillis()).pending());
    }

    @Test void transactionWithEarlierAllocatedSequenceSurvivesLaterBatchAcknowledgement() throws Exception {
        var db=TestDatabase.database(root);var inserted=new CountDownLatch(1);var commit=new CountDownLatch(1);
        var writer=CompletableFuture.runAsync(()->{
            try {db.transaction(()->{ChangeOutbox.add(db,"groups","late-commit","");inserted.countDown();
                if(!commit.await(5,TimeUnit.SECONDS))throw new IllegalStateException("fixture timeout");return null;});}
            catch(Exception failure){throw new java.util.concurrent.CompletionException(failure);}
        });
        try {
            assertTrue(inserted.await(3,TimeUnit.SECONDS));insert(db,300,"later-sequence");
            var batch=ChangeOutbox.prepare(db);assertEquals(1,batch.events().size());
            ChangeOutbox.acknowledge(db,batch.events());assertEquals(0,ChangeOutbox.backlog(db,System.currentTimeMillis()).pending());
        } finally {commit.countDown();writer.get(5,TimeUnit.SECONDS);}
        var remaining=ChangeOutbox.pending(db);
        assertEquals(1,remaining.size());assertEquals(1,remaining.get(0).getAsJsonObject().get("sequence").getAsLong());
        assertEquals("late-commit",Json.str(remaining.get(0).getAsJsonObject(),"entity"));
    }

    private static void insert(PgDatabase db,int count,String entity)throws Exception {
        db.transaction(()->{try(var q=db.connection().prepareStatement("INSERT INTO community_events(topic,entity,recipient,created) SELECT 'groups',?,'',123 FROM generate_series(1,?)")){
            q.setString(1,entity);q.setInt(2,count);q.executeUpdate();}return null;});
    }
    private static long scalar(PgDatabase db,String sql)throws Exception {
        return db.transaction(()->{try(var q=db.connection().createStatement();var rows=q.executeQuery(sql)){rows.next();return rows.getLong(1);}});
    }
}
