package dev.abros.rivet.core;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class AuditLogTest {
    @TempDir Path root;

    @Test void ordinaryBoundaryKeepsNewestRowsAndTheExistingRecordFormat() throws Exception {
        var db=TestDatabase.database(root);var store=store(db);seed(db,100);
        store.record("business","keep",Json.parse("{\"state\":\"kept\"}"));
        store.audit("Staff","action","x".repeat(1100));
        assertEquals(100,count(db));assertNull(store.record("audit","seed-1"));
        var newest=store.recordPage("audit","",0,10).getFirst();
        assertDoesNotThrow(()->java.util.UUID.fromString(Json.str(newest,"id")));
        assertEquals("Staff",Json.str(newest,"actor"));assertEquals("action",Json.str(newest,"action"));
        assertEquals(1000,Json.str(newest,"detail").length());assertTrue(newest.get("at").getAsLong()>0);
        assertEquals("kept",Json.str(store.record("business","keep"),"state"));
        assertEquals(10,store.recordPage("audit","",9,10).size());assertTrue(store.recordPage("audit","",10,10).isEmpty());
    }

    @Test void loweredLimitHidesOldRowsImmediatelyAndMaintenanceConvergesInBatches() throws Exception {
        var db=TestDatabase.database(root);var store=store(db);seed(db,1000);
        store.audit("Staff","new","bounded");assertEquals(745,count(db)); // INSERT plus at most256 deletions.
        assertEquals(100,visible(store,""));assertEquals(50,visible(store,"even"));
        assertTrue(store.recordPage("audit","",10,10).isEmpty());
        assertEquals(745,store.records("audit").size()); // Export sees physical records until cleanup commits.
        long now=System.currentTimeMillis();store.reminders(now);assertEquals(489,count(db));
        store.reminders(now+1);assertEquals(489,count(db)); // Existing maintenance admission, no new timer.
        store.reminders(now+30001);assertEquals(233,count(db));
        store.reminders(now+60002);assertEquals(100,count(db));
        assertNotNull(store.record("audit","seed-902"));assertNull(store.record("audit","seed-901"));
        assertEquals(100,visible(store,""));
    }

    @Test void rollbackPreservesTheDomainMutationAuditAndCleanupTogether() throws Exception {
        var db=TestDatabase.database(root);var store=store(db);seed(db,400);
        store.record("business","transaction",Json.parse("{\"state\":\"before\"}"));
        assertThrows(IllegalStateException.class,()->store.transaction(()->{
            store.record("business","transaction",Json.parse("{\"state\":\"after\"}"));
            store.audit("Staff","rollback","must disappear");assertEquals(145,count(db));
            throw new IllegalStateException("rollback");
        }));
        assertEquals(400,count(db));assertEquals("before",Json.str(store.record("business","transaction"),"state"));
        assertNotNull(store.record("audit","seed-1"));assertNotNull(store.record("audit","seed-400"));
    }

    @Test void lockedOldRowDoesNotBlockCleanupAndIsRemovedAfterItsOwnerCommits() throws Exception {
        var db=TestDatabase.database(root);var store=store(db);seed(db,400);var log=new AuditLog(db);
        var locked=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var executor=Executors.newFixedThreadPool(2)) {
            var owner=executor.submit(()->{store.transaction(()->{assertNotNull(store.record("audit","seed-1"));locked.countDown();assertTrue(release.await(5,TimeUnit.SECONDS));});return null;});
            try {
                assertTrue(locked.await(5,TimeUnit.SECONDS));
                assertEquals(256,executor.submit(()->log.cleanup(100)).get(5,TimeUnit.SECONDS));
                assertEquals(144,count(db));
            } finally {release.countDown();}
            owner.get(5,TimeUnit.SECONDS);
        } finally {release.countDown();}
        assertEquals(44,log.cleanup(100));assertEquals(100,count(db));assertNull(store.record("audit","seed-1"));
        assertEquals(0,log.cleanup(100));assertNotNull(store.record("audit","seed-301"));
    }

    @Test void longTransactionAndConcurrentAppendsConvergeWithoutLosingRecentAudits() throws Exception {
        var db=TestDatabase.database(root);var store=store(db);seed(db,100);
        var pending=new CountDownLatch(1);var commit=new CountDownLatch(1);
        try(var executor=Executors.newFixedThreadPool(2)) {
            var old=executor.submit(()->{store.transaction(()->{store.audit("Long","old transaction","held");pending.countDown();assertTrue(commit.await(10,TimeUnit.SECONDS));});return null;});
            try {
                assertTrue(pending.await(5,TimeUnit.SECONDS));
                executor.submit(()->{for(int i=0;i<50;i++)store.audit("Concurrent","append",Integer.toString(i));return null;}).get(5,TimeUnit.SECONDS);
            } finally {commit.countDown();}
            old.get(5,TimeUnit.SECONDS);
        } finally {commit.countDown();}
        var log=new AuditLog(db);assertTrue(log.cleanup(100)<=AuditLog.CLEANUP_BATCH);assertEquals(100,count(db));
        var audits=store.records("audit");assertEquals(50,audits.stream().filter(row->Json.str(row,"actor").equals("Concurrent")).count());
        assertEquals(1,audits.stream().filter(row->Json.str(row,"actor").equals("Long")).count());
    }

    private static CommunityStore store(PgDatabase db) throws Exception {
        var store=new CommunityStore(db,CommunityStore.defaults(),ServerSettings.parse(FeatureModulesTest.disabled("groups")).modules());
        store.retention(30,30,100);return store;
    }

    private static void seed(PgDatabase db,int count) throws Exception {
        db.communityTransaction(()->{try(var query=db.connection().prepareStatement(
                "INSERT INTO records(namespace,id,body) SELECT 'audit','seed-'||n,jsonb_build_object('id','seed-'||n,'at',n,'actor','Seed','action','seed','detail','history','uuid',CASE WHEN n%2=0 THEN 'even' ELSE 'odd' END) FROM generate_series(1,?) n")) {
            query.setInt(1,count);query.executeUpdate();
        }return null;});
    }

    private static long count(PgDatabase db) throws Exception {
        return db.communityTransaction(()->{try(var q=db.connection().createStatement();var rows=q.executeQuery("SELECT count(*) FROM records WHERE namespace='audit'")){rows.next();return rows.getLong(1);}});
    }

    private static int visible(CommunityStore store,String owner) throws Exception {
        var ids=new HashSet<String>();String cursor="";
        do {
            var page=store.recordCursor("audit",owner,cursor,10);
            for(var row:page.getAsJsonArray("entries"))assertTrue(ids.add(Json.str(row.getAsJsonObject(),"id")));
            cursor=Json.str(page,"nextCursor");
        } while(!cursor.isEmpty());
        return ids.size();
    }
}
