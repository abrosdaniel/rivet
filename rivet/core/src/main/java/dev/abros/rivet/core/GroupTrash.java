package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.util.ArrayList;

/** Explicitly deleted live groups only; unmarked historical trash and linked archives are retained. */
final class GroupTrash {
    static final String MARKER = "trashPolicy";
    static final int BATCH = 128;
    private final PgDatabase database;

    GroupTrash(PgDatabase database) { this.database = database; }

    static void mark(JsonObject group) { group.addProperty(MARKER, 1); }
    static void restore(JsonObject group) { group.remove(MARKER); }

    // These predicates deliberately also preserve unusual historical FK rows attached to groups.
    // JSON group references use the existing documents GIN index. Mutation count, not SQL elapsed
    // time, is bounded: the database may inspect more rows when many archives are protected.
    private static final String ELIGIBLE = """
            d.section='groups' AND d.body @> '{"status":"deleted","trashPolicy":1}'::jsonb
            AND (d.body->>'deletedAt')::bigint<=?
            AND NOT EXISTS (SELECT 1 FROM community_group_items i WHERE i.group_id=d.id AND
                (i.kind<>'place' OR EXISTS (SELECT 1 FROM community_task_codes c WHERE c.task_id=i.id)
                 OR EXISTS (SELECT 1 FROM community_task_stocks s WHERE s.task_id=i.id)))
            AND NOT EXISTS (SELECT 1 FROM community_relations r WHERE r.document=d.id
                AND r.kind NOT IN ('members','applications','invitations'))
            AND NOT EXISTS (SELECT 1 FROM community_event_preferences p WHERE p.event=d.id)
            AND NOT EXISTS (SELECT 1 FROM documents linked WHERE linked.id<>d.id
                AND linked.body @> jsonb_build_object('group',d.id))
            AND NOT EXISTS (SELECT 1 FROM records linked WHERE linked.namespace IN
                ('tasks','storage','board','events','polls','ideas')
                AND linked.body @> jsonb_build_object('group',d.id))
            AND NOT EXISTS (SELECT 1 FROM notices n WHERE n.body->>'target'=d.id OR n.body->>'routeId'=d.id)
            """;

    /** Ordinary group notices are transient; archived task routes are not owned by this operation. */
    void removeLiveNotices(String group) throws Exception {
        var recipients = new java.util.HashSet<String>();
        try (var query = database.connection().prepareStatement("DELETE FROM notices WHERE body->>'target'=? "
                + "AND body->>'section'='groups' AND coalesce(body->>'routeSection','groups')='groups' RETURNING recipient")) {
            query.setString(1, group);
            try (var rows = query.executeQuery()) { while (rows.next()) recipients.add(rows.getString(1)); }
        }
        for (String recipient : recipients) ChangeOutbox.add(database, "notifications", "", recipient);
    }

    long count(long cutoff) throws Exception {
        try (var query = database.connection().prepareStatement("SELECT count(*) FROM documents d WHERE " + ELIGIBLE)) {
            query.setLong(1, cutoff);
            try (var rows = query.executeQuery()) { rows.next(); return rows.getLong(1); }
        }
    }

    /** Caller owns the community transaction and groups lock, shared with delete/restore. */
    void purge(long cutoff) throws Exception {
        var ids = new ArrayList<String>();
        try (var query = database.connection().prepareStatement("SELECT d.id FROM documents d WHERE " + ELIGIBLE
                + " ORDER BY d.sequence LIMIT " + BATCH + " FOR UPDATE OF d SKIP LOCKED")) {
            query.setLong(1, cutoff);
            try (var rows = query.executeQuery()) { while (rows.next()) ids.add(rows.getString(1)); }
        }
        if (ids.isEmpty()) return;
        try (var query = database.connection().prepareStatement("DELETE FROM documents WHERE id=ANY(?)")) {
            query.setArray(1, database.connection().createArrayOf("text", ids.toArray())); query.executeUpdate();
        }
        for (String id : ids) ChangeOutbox.add(database, "groups", id, "");
    }
}
