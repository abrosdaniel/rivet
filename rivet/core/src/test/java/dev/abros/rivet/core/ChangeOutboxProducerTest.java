package dev.abros.rivet.core;

import com.google.gson.JsonArray;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class ChangeOutboxProducerTest {
    @TempDir Path root;

    @Test void stoppedConsumerDoesNotAccumulateEveryPrivateInvalidation() throws Exception {
        var db = TestDatabase.database(root);
        db.transaction(() -> {
            try (var query = db.connection().createStatement()) {
                query.executeUpdate("INSERT INTO notices(recipient,body) SELECT 'owner-'||n,jsonb_build_object('title','private-'||n) FROM generate_series(1,100) n");
            }
            return null;
        });
        append(db, 10000, "notifications", "private-", true);
        // No consumer read/prepare/acknowledge has run at all.
        assertTrue(scalar(db, "SELECT count(*) FROM community_events WHERE NOT delivered") < 4224);
        assertEquals(100, scalar(db, "SELECT count(*) FROM notices WHERE body->>'title' LIKE 'private-%'"));
        JsonArray signals = db.transaction(() -> {
            var result = new JsonArray();
            try (var query = db.connection().createStatement(); var rows = query.executeQuery(
                    "SELECT id,topic,entity,recipient FROM community_events WHERE recipient=''")) {
                while (rows.next()) {
                    var event = new com.google.gson.JsonObject();
                    event.addProperty("sequence", rows.getLong(1)); event.addProperty("topic", rows.getString(2));
                    event.addProperty("entity", rows.getString(3)); event.addProperty("recipient", rows.getString(4));
                    result.add(event);
                }
            }
            return result;
        });
        assertFalse(signals.isEmpty());
        for (var value : signals) {
            var signal = value.getAsJsonObject();
            assertEquals("notifications", Json.str(signal, "topic"));
            assertEquals("", Json.str(signal, "recipient")); assertEquals("", Json.str(signal, "entity"));
        }
        var hints = MenuChangeBatch.hints(signals, "stranger", "notifications", "unrelated");
        assertEquals(1, hints.size()); assertEquals("", Json.str(hints.getFirst(), "id"));
        assertFalse(hints.toString().contains("private-")); assertFalse(hints.toString().contains("owner-"));
        assertTrue(MenuChangeBatch.hints(signals, "stranger", "groups", "").isEmpty());
        assertFalse(MenuChangeHint.territories(hints.getFirst()));
    }

    @Test void reportBacklogResyncContainsNoIdentityAndStillRequiresStaffPermission() throws Exception {
        var db=TestDatabase.database(root);
        db.transaction(()->{for(int i=0;i<5000;i++)ChangeOutbox.add(db,i%2==0?"reports":"myReports","",i%2==0?"":UUID.randomUUID().toString());return null;});
        assertTrue(scalar(db,"SELECT count(*) FROM community_events WHERE NOT delivered")<4224);
        var hints=new JsonArray();
        for(int batch=0;batch<30;batch++){
            var pending=ChangeOutbox.pending(db);if(pending.isEmpty())break;
            pending.forEach(hints::add);ChangeOutbox.acknowledge(db,pending);
        }
        assertEquals(0,scalar(db,"SELECT count(*) FROM community_events WHERE NOT delivered"));
        assertTrue(MenuChangeBatch.hints(hints,"unrelated","reports","",false).isEmpty());
        assertTrue(MenuChangeBatch.hints(hints,"unrelated","home","",false).isEmpty());
        var staff=MenuChangeBatch.hints(hints,"staff","reports","",true);assertEquals(1,staff.size());assertEquals("",Json.str(staff.getFirst(),"id"));
        var personal=MenuChangeBatch.hints(hints,"unrelated","myReports","",false);assertEquals(1,personal.size());assertEquals("",Json.str(personal.getFirst(),"id"));
        assertFalse(personal.toString().contains("recipient"));
    }

    @Test void oldAcknowledgementDoesNotConsumeProducerResyncOrLaterAppend() throws Exception {
        var db = TestDatabase.database(root);
        append(db, 128, "notifications", "old-", false);
        var old = ChangeOutbox.pending(db);
        append(db, 3968, "notifications", "private-", true);
        assertEquals(1, scalar(db, "SELECT count(*) FROM community_events WHERE NOT delivered"));
        var replacement = ChangeOutbox.pending(db);
        long sequence = replacement.get(0).getAsJsonObject().get("sequence").getAsLong();
        assertTrue(sequence > 4096);
        ChangeOutbox.acknowledge(db, old);
        assertEquals(replacement, ChangeOutbox.pending(db));
        append(db, 1, "notifications", "later-", false);
        ChangeOutbox.acknowledge(db, replacement);
        var later = ChangeOutbox.pending(db);
        assertEquals(1, later.size());
        assertEquals("later-0", Json.str(later.get(0).getAsJsonObject(), "entity"));
    }

    @Test void producerCheckpointRollsBackAndSequenceGapsDoNotDisableNextCheckpoint() throws Exception {
        var db = TestDatabase.database(root);
        append(db, 4095, "notifications", "before-", true);
        assertThrows(IllegalStateException.class, () -> db.transaction(() -> {
            ChangeOutbox.add(db, "notifications", "rollback", "owner");
            assertEquals(1, scalar(db, "SELECT count(*) FROM community_events"));
            throw new IllegalStateException("rollback fixture");
        }));
        assertEquals(4095, scalar(db, "SELECT count(*) FROM community_events"));
        assertEquals(4095, scalar(db, "SELECT count(*) FROM community_events WHERE entity LIKE 'before-%'"));
        append(db, 128, "notifications", "after-gap-", true);
        assertTrue(scalar(db, "SELECT count(*) FROM community_events") < 256);
        assertEquals(0, scalar(db, "SELECT count(*) FROM community_events WHERE entity='rollback'"));
    }

    @Test void unknownHistoricalRowsCannotHideNewProducersOrBecomePublic() throws Exception {
        var db = TestDatabase.database(root);
        db.transaction(() -> {
            try (var query = db.connection().createStatement()) {
                query.executeUpdate("INSERT INTO community_events(topic,entity,recipient,created) SELECT 'unknown-'||n,'private-'||n,'owner-'||n,123 FROM generate_series(1,5000) n");
            }
            return null;
        });
        append(db, 5000, "notifications", "new-", true);
        assertEquals(5000, scalar(db, "SELECT count(*) FROM community_events WHERE topic LIKE 'unknown-%' AND entity='private-'||substring(topic,9) AND recipient='owner-'||substring(topic,9) AND created=123 AND NOT delivered"));
        assertTrue(scalar(db, "SELECT count(*) FROM community_events WHERE topic='notifications'") < 256);
        assertEquals(0, scalar(db, "SELECT count(*) FROM community_events WHERE topic LIKE 'unknown-%' AND recipient=''"));
    }

    @Test void repeatedCheckpointRollbacksPreserveAllRowsUntilOneCheckpointCommits() throws Exception {
        var db = TestDatabase.database(root);
        append(db, 4095, "notifications", "baseline-", true);
        int committed = 4095, rolledBack = 0;
        for (int batch = 0; batch < 64; batch++) {
            String prefix = "adversarial-" + batch + "-";
            try {
                db.transaction(() -> {
                    for (int i = 0; i < 32; i++) ChangeOutbox.add(db, "notifications", prefix + i, "private-owner");
                    // Deliberately roll back every transaction that performed a
                    // checkpoint. The other transactions are still allowed to commit.
                    if (scalar(db, "SELECT count(*) FROM community_events WHERE recipient=''") > 0)
                        throw new IllegalStateException("checkpoint rollback fixture");
                    return null;
                });
                committed += 32;
            } catch (IllegalStateException expected) {
                assertEquals("checkpoint rollback fixture", expected.getMessage());
                rolledBack++;
            }
        }
        assertTrue(rolledBack > 0);
        assertEquals(committed, scalar(db, "SELECT count(*) FROM community_events"));
        assertTrue(committed > 4224, "This adversarial schedule must demonstrate why the bound is not a disk quota");
        assertEquals(0, scalar(db, "SELECT count(*) FROM community_events WHERE recipient=''"));
        append(db, 128, "notifications", "recovered-", true);
        assertTrue(scalar(db, "SELECT count(*) FROM community_events WHERE NOT delivered") < 4224);
        assertTrue(scalar(db, "SELECT count(*) FROM community_events WHERE recipient='' AND entity=''") > 0);
    }

    @Test void earlierUncommittedSequenceSurvivesProducerCheckpointAndAcknowledgement() throws Exception {
        var db = TestDatabase.database(root);
        var inserted = new CountDownLatch(1); var commit = new CountDownLatch(1);
        var early = CompletableFuture.runAsync(() -> {
            try {
                db.transaction(() -> {
                    ChangeOutbox.add(db, "groups", "late-commit", "private-owner"); inserted.countDown();
                    if (!commit.await(12, TimeUnit.SECONDS)) throw new IllegalStateException("fixture timeout");
                    return null;
                });
            } catch (Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
        });
        try {
            assertTrue(inserted.await(3, TimeUnit.SECONDS));
            append(db, 5000, "groups", "later-", false);
            assertTrue(scalar(db, "SELECT count(*) FROM community_events") < 4224);
            var delivered = ChangeOutbox.pending(db);
            ChangeOutbox.acknowledge(db, delivered);
            assertEquals(0, ChangeOutbox.backlog(db, System.currentTimeMillis()).pending());
        } finally { commit.countDown(); early.get(5, TimeUnit.SECONDS); }
        var remaining = ChangeOutbox.pending(db);
        assertEquals(1, remaining.size());
        assertEquals(1, remaining.get(0).getAsJsonObject().get("sequence").getAsLong());
        assertEquals("late-commit", Json.str(remaining.get(0).getAsJsonObject(), "entity"));
    }

    @Test void lockedInFlightAcknowledgementDoesNotBlockProducerCheckpoint() throws Exception {
        var db = TestDatabase.database(root);
        append(db, 1, "notifications", "inflight-", false);
        var old = ChangeOutbox.pending(db);
        var locked = new CountDownLatch(1); var release = new CountDownLatch(1);
        var acknowledgement = CompletableFuture.runAsync(() -> {
            try {
                db.transaction(() -> {
                    try (var query = db.connection().createStatement(); var rows = query.executeQuery(
                            "SELECT id FROM community_events WHERE id=1 FOR UPDATE")) { assertTrue(rows.next()); }
                    locked.countDown();
                    if (!release.await(12, TimeUnit.SECONDS)) throw new IllegalStateException("fixture timeout");
                    ChangeOutbox.acknowledge(db, old);
                    return null;
                });
            } catch (Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
        });
        try {
            assertTrue(locked.await(3, TimeUnit.SECONDS));
            append(db, 4200, "notifications", "new-", true);
            assertTrue(scalar(db, "SELECT count(*) FROM community_events WHERE NOT delivered") < 256);
            assertEquals(1, scalar(db, "SELECT count(*) FROM community_events WHERE id=1 AND NOT delivered"));
        } finally { release.countDown(); acknowledgement.get(5, TimeUnit.SECONDS); }
        assertTrue(scalar(db, "SELECT count(*) FROM community_events WHERE NOT delivered AND recipient='' AND entity=''") >= 1);
    }

    @Test void concurrentProducersRemainBoundedAfterBurstWithoutConsumer() throws Exception {
        var db = TestDatabase.database(root); var start = new CountDownLatch(1);
        var writers = new ArrayList<CompletableFuture<Void>>();
        for (int i = 0; i < 4; i++) {
            String prefix = "writer-" + i + "-";
            writers.add(CompletableFuture.runAsync(() -> {
                try { start.await(); append(db, 2048, "notifications", prefix, true); }
                catch (Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
            }));
        }
        start.countDown();
        for (var writer : writers) writer.get(30, TimeUnit.SECONDS);
        // Advance another complete checkpoint interval after all in-flight writes
        // committed; the bound is eventual, never max(id)-based acknowledgement.
        append(db, 128, "notifications", "settled-", true);
        assertTrue(scalar(db, "SELECT count(*) FROM community_events WHERE NOT delivered") < 4224);
        assertTrue(scalar(db, "SELECT count(*) FROM community_events WHERE recipient='' AND entity=''") > 0);
    }

    private static void append(PgDatabase db, int count, String topic, String prefix, boolean privateAudience) throws Exception {
        // Batches keep the test fast while still exercising concurrent commits.
        for (int first = 0; first < count; first += 64) {
            int offset = first, end = Math.min(count, first + 64);
            db.transaction(() -> {
                for (int i = offset; i < end; i++)
                    ChangeOutbox.add(db, topic, prefix + i, privateAudience
                            ? UUID.nameUUIDFromBytes(("owner:" + prefix + i).getBytes(StandardCharsets.UTF_8)).toString() : "");
                return null;
            });
        }
    }

    private static long scalar(PgDatabase db, String sql) throws Exception {
        return db.transaction(() -> {
            try (var query = db.connection().createStatement(); var rows = query.executeQuery(sql)) { rows.next(); return rows.getLong(1); }
        });
    }
}
