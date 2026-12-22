package dev.abros.rivet.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Owns the administrative journal; historical exports still read the records namespace. */
final class AuditLog {
    static final int CLEANUP_BATCH = 256;
    private static final String CUTOFF = "SELECT sequence FROM records WHERE namespace='audit' ORDER BY sequence DESC OFFSET ? LIMIT 1";
    private final PgDatabase database;

    AuditLog(PgDatabase database) { this.database = database; }

    void append(String actor, String action, String detail, int retained) throws Exception {
        database.communityTransaction(() -> {
            var body = new JsonObject();
            String id = UUID.randomUUID().toString();
            body.addProperty("id", id);
            body.addProperty("at", System.currentTimeMillis());
            body.addProperty("actor", actor);
            body.addProperty("action", action);
            body.addProperty("detail", detail.substring(0, Math.min(1000, detail.length())));
            try (var query = database.connection().prepareStatement("INSERT INTO records(namespace,id,body) VALUES('audit',?,?::jsonb)")) {
                query.setString(1, id); query.setString(2, body.toString()); query.executeUpdate();
            }
            cleanup(retained);
            return null;
        });
    }

    /**
     * Bounds mutations, not SQL duration: locating the retained cutoff reads an index prefix.
     * Old uncommitted/locked rows and a lowered limit converge on later maintenance passes.
     * No receipt or other namespace is deleted, and cleanup joins the caller's transaction.
     */
    int cleanup(int retained) throws Exception {
        return database.communityTransaction(() -> {
            try (var query = database.connection().prepareStatement(
                    "WITH expired AS (SELECT namespace,id FROM records WHERE namespace='audit' AND sequence < (" + CUTOFF
                    + ") ORDER BY sequence LIMIT 256 FOR UPDATE SKIP LOCKED) DELETE FROM records r USING expired e WHERE r.namespace=e.namespace AND r.id=e.id")) {
                query.setInt(1, retained - 1);
                return query.executeUpdate();
            }
        });
    }

    List<JsonObject> page(String owner, int page, int size, int retained) throws Exception {
        var result = new ArrayList<JsonObject>();
        try (var query = database.connection().prepareStatement(
                "SELECT r.body FROM records r WHERE r.namespace='audit' AND (?='' OR r.body->>'uuid'=?)"
                + " AND r.sequence>=coalesce((" + CUTOFF + "),r.sequence) ORDER BY r.sequence DESC LIMIT ? OFFSET ?")) {
            query.setString(1, owner); query.setString(2, owner); query.setInt(3, retained - 1);
            query.setInt(4, size); query.setInt(5, page * size);
            try (var rows = query.executeQuery()) { while (rows.next()) result.add(Json.parse(rows.getString(1))); }
        }
        return result;
    }

    JsonObject cursor(String owner, String token, int size, int retained) throws Exception {
        String scope = "records:audit:" + owner;
        var cursor = token.isEmpty() ? null : CommunityCursor.decode(token, scope);
        long ceiling = cursor == null ? Long.MAX_VALUE : cursor.ceiling(), last = 0;
        var entries = new JsonArray();
        boolean more = false;
        try (var query = database.connection().prepareStatement(
                "SELECT r.sequence,r.body FROM records r WHERE r.namespace='audit' AND (?='' OR r.body->>'uuid'=?)"
                + " AND r.sequence<=? AND r.sequence<? AND r.sequence>=coalesce((" + CUTOFF + "),r.sequence) ORDER BY r.sequence DESC LIMIT ?")) {
            query.setString(1, owner); query.setString(2, owner); query.setLong(3, ceiling);
            query.setLong(4, cursor == null ? Long.MAX_VALUE : cursor.sequence());
            query.setInt(5, retained - 1); query.setInt(6, size + 1);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (entries.size() == size) { more = true; break; }
                    last = rows.getLong(1);
                    if (entries.isEmpty() && cursor == null) ceiling = last;
                    entries.add(Json.parse(rows.getString(2)));
                }
            }
        }
        var result = new JsonObject();
        result.add("entries", entries);
        result.addProperty("nextCursor", more ? new CommunityCursor(last, 0, ceiling, scope).encode() : "");
        return result;
    }
}
