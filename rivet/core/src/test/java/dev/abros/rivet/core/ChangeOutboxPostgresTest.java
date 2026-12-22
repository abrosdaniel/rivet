package dev.abros.rivet.core;

import com.google.gson.JsonArray;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class ChangeOutboxPostgresTest {
    @TempDir Path root;

    @Test void cleanupIsBoundedAndNeverExpiresUndeliveredChanges() throws Exception {
        var db = TestDatabase.database(root);
        long now = System.currentTimeMillis();
        db.transaction(() -> {
            try (var q = db.connection().prepareStatement("INSERT INTO community_events(topic,entity,recipient,created,delivered) SELECT 'notifications','',n::text,?,n<=700 FROM generate_series(1,1000) n")) {
                q.setLong(1, now - 7 * 86400000L); q.executeUpdate();
            }
            return null;
        });
        assertEquals(new ChangeOutbox.Backlog(300, 7 * 86400000L), ChangeOutbox.backlog(db, now));
        ChangeOutbox.acknowledge(db, new JsonArray());
        assertEquals(744, count(db));
        assertEquals(300, ChangeOutbox.backlog(db, now).pending());
        for (int i = 0; i < 5; i++) ChangeOutbox.acknowledge(db, new JsonArray());
        assertEquals(300, count(db));
        var pending = ChangeOutbox.pending(db);
        assertEquals(256, pending.size());
        ChangeOutbox.acknowledge(db, pending);
        ChangeOutbox.acknowledge(db, pending); // lost reply: retry is harmless
        assertEquals(44, ChangeOutbox.backlog(db, now).pending());
        ChangeOutbox.acknowledge(db, ChangeOutbox.pending(db));
        assertEquals(new ChangeOutbox.Backlog(0, 0), ChangeOutbox.backlog(db, now));
        assertEquals(0, count(db));
    }

    @Test void outerRollbackKeepsTheInvalidationAndOversizedAckDoesNoWork() throws Exception {
        var db = TestDatabase.database(root);
        db.transaction(() -> { ChangeOutbox.add(db, "notifications", "private entity", "private recipient"); return null; });
        var events = ChangeOutbox.pending(db);
        assertThrows(IllegalStateException.class, () -> db.transaction(() -> {
            ChangeOutbox.acknowledge(db, events); throw new IllegalStateException("after acknowledgement");
        }));
        assertEquals(1, ChangeOutbox.backlog(db, System.currentTimeMillis()).pending());
        var oversized = new JsonArray();
        for (int i = 0; i < 257; i++) oversized.add(events.get(0));
        assertThrows(IllegalArgumentException.class, () -> ChangeOutbox.acknowledge(db, oversized));
        assertEquals(1, ChangeOutbox.backlog(db, System.currentTimeMillis()).pending());
    }

    private static long count(PgDatabase db) throws Exception {
        return db.transaction(() -> { try (var q = db.connection().createStatement(); var rows = q.executeQuery("SELECT count(*) FROM community_events")) { rows.next();return rows.getLong(1); } });
    }
}
