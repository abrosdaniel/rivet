package dev.abros.rivet.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** Transactional, payload-free invalidations. Domain records are never compacted here. */
public final class ChangeOutbox {
    private static final int DELIVERY_LIMIT = 256, COMPACTION_LIMIT = 4096;
    private static final int PRODUCER_INTERVAL = 128;
    // These internal topics support permission-filtered full-section rereads.
    // Never broadcast an unknown topic or any recipient/entity from a private row.
    private static final Set<String> RESYNC_TOPICS = Set.of("home", "players", "groups", "notifications", "polls", "reports", "myReports");
    public record Backlog(long pending, long oldestAgeMillis) {}
    /** Counts concern transport rows, not business events or distinct client actions. */
    public record Prepared(JsonArray events, int scanned, int coalesced, int resyncSignals, boolean backlog) {}
    private record Audience(String topic, String recipient) {}
    private record Event(long id, String entity, long created) {}
    private record Compaction(int scanned, int coalesced, int signals) {}

    /** On-demand diagnostics, never a per-tick full count or identity-labelled metric. */
    public static Backlog backlog(PgDatabase db, long now) throws Exception {
        return db.communityTransaction(() -> {
            try (var query = db.connection().createStatement();
                 var rows = query.executeQuery("SELECT count(*),min(created) FROM community_events WHERE NOT delivered")) {
                rows.next();
                long pending = rows.getLong(1), created = rows.getLong(2);
                return new Backlog(pending, pending == 0 ? 0 : Math.max(0, now - created));
            }
        });
    }

    static void add(PgDatabase db, String topic, String entity, String recipient) throws Exception {
        long sequence = insert(db, topic, entity, recipient, System.currentTimeMillis());
        if (sequence % PRODUCER_INTERVAL == 0) producerCheckpoint(db);
        db.communityChanged(PgDatabase.ChangeScope.OUTBOX);
    }

    private static long insert(PgDatabase db, String topic, String entity, String recipient, long created) throws Exception {
        try (var query = db.connection().prepareStatement("INSERT INTO community_events(topic,entity,recipient,created) VALUES(?,?,?,?) RETURNING id")) {
            query.setString(1, topic); query.setString(2, entity); query.setString(3, recipient); query.setLong(4, created);
            try (var rows = query.executeQuery()) { rows.next(); return rows.getLong(1); }
        }
    }

    /**
     * Delivery may be stopped while domain writers keep committing. Amortize a
     * bounded pending-index probe instead of counting the whole table per write.
     * This is a burst/eventual bound, not a hard disk quota: in-flight transactions,
     * unknown historical topics and PostgreSQL dead tuples can exceed it. A
     * checkpoint takes effect only if its owning transaction commits; repeated
     * rollbacks cannot discard invalidations from other successful transactions.
     */
    private static void producerCheckpoint(PgDatabase db) throws Exception {
        try (var query = db.connection().prepareStatement(
                "SELECT id FROM community_events WHERE NOT delivered ORDER BY id DESC OFFSET 4095 LIMIT 1");
             var rows = query.executeQuery()) {
            if (!rows.next()) return;
        }
        compact(db, true);
    }

    public static JsonArray pending(PgDatabase db) throws Exception { return prepare(db).events(); }

    /**
     * Drain a bounded old backlog through the existing full-section reread protocol.
     * Ordinary delivery preserves audiences. An outage checkpoint on the producer
     * uses the same reread protocol with no identities or domain payloads.
     */
    public static Prepared prepare(PgDatabase db) throws Exception {
        return db.communityTransaction(() -> {
            var events = read(db);
            if (events.size() < DELIVERY_LIMIT) return new Prepared(events, 0, 0, 0, false);
            var compacted = compact(db, false);
            if (compacted.signals() > 0) events = read(db);
            return new Prepared(events, compacted.scanned(), compacted.coalesced(), compacted.signals(),
                    compacted.scanned() == COMPACTION_LIMIT || events.size() == DELIVERY_LIMIT);
        });
    }

    private static Compaction compact(PgDatabase db, boolean producer) throws Exception {
        int scanned = 0, coalesced = 0, signals = 0;
        var groups = new LinkedHashMap<Audience, List<Event>>();
        // Lock only committed, visible rows in this bounded snapshot.
        // Never acknowledge through max(id): sequence allocation is not commit order.
        // Newest first on a producer: unknown old topics must not permanently
        // obstruct compaction of current writes. Never filter before LIMIT.
        String order = producer ? "DESC" : "ASC";
        try (var query = db.connection().prepareStatement("SELECT id,topic,entity,recipient,created FROM community_events WHERE NOT delivered ORDER BY id " + order + " LIMIT 4096 FOR UPDATE SKIP LOCKED");
             var rows = query.executeQuery()) {
            while (rows.next()) {
                scanned++;
                String topic = rows.getString(2);
                if (producer && !RESYNC_TOPICS.contains(topic)) continue;
                groups.computeIfAbsent(new Audience(topic, producer ? "" : rows.getString(4)), ignored -> new ArrayList<>())
                        .add(new Event(rows.getLong(1), rows.getString(3), rows.getLong(5)));
            }
        }
        try (var delete = db.connection().prepareStatement("DELETE FROM community_events WHERE id=? AND NOT delivered")) {
            for (var entry : groups.entrySet()) {
                var rows = entry.getValue();
                if (rows.size() < 2) continue;
                String entity = producer ? "" : rows.getFirst().entity();
                long created = rows.getFirst().created();
                for (var row : rows) {
                    if (!entity.equals(row.entity())) entity = "";
                    created = Math.min(created, row.created());
                    delete.setLong(1, row.id()); delete.addBatch();
                }
                // NEW sequence: an in-flight old acknowledgement must not acknowledge
                // the broader replacement invalidation. Replacement and delete commit together.
                insert(db, entry.getKey().topic(), entity, entry.getKey().recipient(), created);
                coalesced += rows.size() - 1;
                signals++;
            }
            if (signals > 0) delete.executeBatch();
        }
        return new Compaction(scanned, coalesced, signals);
    }

    private static JsonArray read(PgDatabase db) throws Exception {
        var result = new JsonArray();
        try (var query = db.connection().prepareStatement("SELECT id,topic,entity,recipient FROM community_events WHERE NOT delivered ORDER BY id LIMIT 256");
             var rows = query.executeQuery()) {
            while (rows.next()) {
                var event = new JsonObject();
                event.addProperty("sequence", rows.getLong(1)); event.addProperty("topic", rows.getString(2));
                event.addProperty("entity", rows.getString(3)); event.addProperty("recipient", rows.getString(4));
                result.add(event);
            }
        }
        return result;
    }

    public static void acknowledge(PgDatabase db, JsonArray events) throws Exception {
        if (events.size() > DELIVERY_LIMIT) throw new IllegalArgumentException("Outbox acknowledgement exceeds one delivery batch");
        db.communityTransaction(() -> { acknowledgeRows(db, events); return null; });
    }

    private static void acknowledgeRows(PgDatabase db, JsonArray events) throws Exception {
        try (var query = db.connection().prepareStatement("UPDATE community_events SET delivered=TRUE WHERE id=?")) {
            for (var event : events) { query.setLong(1, event.getAsJsonObject().get("sequence").getAsLong()); query.addBatch(); }
            query.executeBatch();
        }
        // Undelivered invalidations never expire by age. Cleanup stays bounded.
        try (var query = db.connection().prepareStatement("DELETE FROM community_events e USING (SELECT id FROM community_events WHERE delivered AND created<? ORDER BY created,id LIMIT 256 FOR UPDATE SKIP LOCKED) expired WHERE e.id=expired.id")) {
            query.setLong(1, System.currentTimeMillis() - 86400000L); query.executeUpdate();
        }
    }

    private ChangeOutbox() {}
}
