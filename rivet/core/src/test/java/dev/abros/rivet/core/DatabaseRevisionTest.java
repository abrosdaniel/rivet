package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static dev.abros.rivet.core.PgDatabase.ChangeScope.*;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class DatabaseRevisionTest {
    @TempDir Path root;

    @Test void nestedMutationsPublishEachTouchedScopeOnlyAfterOuterCommit() throws Exception {
        var db=TestDatabase.database(root);
        long global=db.communityRevision(),outbox=db.revision(OUTBOX),chat=db.revision(CHAT_DELIVERY),control=db.revision(SERVER_CONTROL);
        db.transaction(()->{
            db.communityChanged(OUTBOX);
            db.communityTransaction(()->{db.communityChanged(OUTBOX);db.communityChanged(CHAT_DELIVERY);return null;});
            assertEquals(global,db.communityRevision());assertEquals(outbox,db.revision(OUTBOX));assertEquals(chat,db.revision(CHAT_DELIVERY));
            return null;
        });
        assertEquals(global+1,db.communityRevision());assertEquals(outbox+1,db.revision(OUTBOX));
        assertEquals(chat+1,db.revision(CHAT_DELIVERY));assertEquals(control,db.revision(SERVER_CONTROL));
        assertThrows(IllegalStateException.class,()->db.transaction(()->{db.communityChanged(SERVER_CONTROL);throw new IllegalStateException("rollback");}));
        assertEquals(global+1,db.communityRevision());assertEquals(control,db.revision(SERVER_CONTROL));
        db.transaction(()->null); // Thread-local changes from rollback must not escape later.
        assertEquals(global+1,db.communityRevision());assertEquals(control,db.revision(SERVER_CONTROL));
    }

    @Test void legacyUnknownMutationConservativelyWakesEveryConsumer() throws Exception {
        var db=TestDatabase.database(root);long[] before=new long[PgDatabase.ChangeScope.values().length];
        for(var scope:PgDatabase.ChangeScope.values())before[scope.ordinal()]=db.revision(scope);
        db.transaction(()->{db.communityChanged();db.communityChanged(OUTBOX);return null;});
        for(var scope:PgDatabase.ChangeScope.values())assertEquals(before[scope.ordinal()]+1,db.revision(scope));
        assertThrows(IllegalStateException.class,()->db.communityChanged(OUTBOX));
        assertThrows(IllegalStateException.class,db::communityChanged);
    }

    @Test void noticeAndHistoryTrafficDoNotWakeServerControlOrExternalChatDelivery() throws Exception {
        var db=TestDatabase.database(root);var store=new CommunityStore(db,CommunityStore.defaults());
        String owner=UUID.randomUUID().toString();
        long outbox=db.revision(OUTBOX),control=db.revision(SERVER_CONTROL),chat=db.revision(CHAT_DELIVERY),global=db.communityRevision();
        for(int i=0;i<12;i++)store.externalNotice(owner,"revision fixture");
        new ChatHistory(db,100,7).append("global",System.currentTimeMillis(),"{}",java.util.List.of(owner));
        assertEquals(outbox+12,db.revision(OUTBOX));assertEquals(global+13,db.communityRevision());
        assertEquals(control,db.revision(SERVER_CONTROL));assertEquals(chat,db.revision(CHAT_DELIVERY));
        store.record("state","maintenance",new JsonObject());assertEquals(control+1,db.revision(SERVER_CONTROL));
        store.deleteRecord("state","maintenance");assertEquals(control+2,db.revision(SERVER_CONTROL));
        store.record("api-chat","queued",new JsonObject());assertEquals(chat+1,db.revision(CHAT_DELIVERY));
        store.deleteRecord("api-chat","queued");assertEquals(chat+2,db.revision(CHAT_DELIVERY));
        assertEquals(outbox+12,db.revision(OUTBOX));
    }

    @Test void uncommittedEarlierWriterCannotHideAConcurrentCommittedWakeup() throws Exception {
        var db=TestDatabase.database(root);long before=db.revision(CHAT_DELIVERY);
        var marked=new CountDownLatch(1);var finish=new CountDownLatch(1);
        try(var worker=Executors.newSingleThreadExecutor()) {
            var old=worker.submit(()->db.transaction(()->{db.communityChanged(CHAT_DELIVERY);marked.countDown();assertTrue(finish.await(5,TimeUnit.SECONDS));return null;}));
            try {
                assertTrue(marked.await(5,TimeUnit.SECONDS));assertEquals(before,db.revision(CHAT_DELIVERY));
                db.transaction(()->{db.communityChanged(CHAT_DELIVERY);return null;});
                assertEquals(before+1,db.revision(CHAT_DELIVERY));
            } finally {finish.countDown();}
            old.get(5,TimeUnit.SECONDS);assertEquals(before+2,db.revision(CHAT_DELIVERY));
        }
    }

    @Test void cancelledExternalChatDeliveryKeepsEnvelopeForTheNextRuntime() throws Exception {
        var db=TestDatabase.database(root);var store=new CommunityStore(db,CommunityStore.defaults());
        var actor=new CommunityStore.Actor(UUID.randomUUID().toString(),"sender",false,false);
        var settings=ServerSettings.parse(ServerSettings.template());
        var chat=new dev.abros.rivet.core.api.ApiChat(db,store,settings,id->java.util.List.of());
        var message=new JsonObject();message.addProperty("channel","global");message.addProperty("text","private fixture body");
        db.transaction(()->{chat.send(actor,"fixture",message);return null;});
        long revision=db.revision(CHAT_DELIVERY);
        assertThrows(java.util.concurrent.CancellationException.class,()->chat.drainEnvelopes(envelope->{throw new java.util.concurrent.CancellationException("stopped before delivery");}));
        assertEquals(revision,db.revision(CHAT_DELIVERY));assertEquals(1,store.records("api-chat").size());
        var delivered=new java.util.ArrayList<String>();chat.drainEnvelopes(envelope->delivered.add(envelope.body()));
        assertEquals(java.util.List.of("private fixture body"),delivered);assertTrue(store.records("api-chat").isEmpty());
        assertEquals(revision+1,db.revision(CHAT_DELIVERY));
    }

    @Test void advisoryLockDiagnosticsNeverContainTheLockKey() throws Exception {
        var db=TestDatabase.database(root);PerformanceMetrics.clear();PerformanceMetrics.detailed(true);
        try {
            db.transaction(()->{db.lock("private-player-or-resource-identifier");return null;});
            var timing=PerformanceMetrics.snapshot().get("database.lock");
            assertNotNull(timing);assertEquals(1,timing.count());assertTrue(timing.totalNanos()>0);
            assertFalse(PerformanceMetrics.snapshot().toString().contains("private-player"));
            PerformanceMetrics.detailed(false);PerformanceMetrics.clear();
            db.transaction(()->{db.lock("private-player-or-resource-identifier");return null;});
            assertFalse(PerformanceMetrics.snapshot().containsKey("database.lock"));
        } finally {PerformanceMetrics.detailed(false);PerformanceMetrics.clear();}
    }
}
