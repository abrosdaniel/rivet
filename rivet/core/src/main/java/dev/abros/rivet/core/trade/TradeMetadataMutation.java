package dev.abros.rivet.core.trade;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.TradeBook;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Private WAL commands which never create item ownership. Creation starts with empty trays;
 * delivery receipts are recorded only after the caller's idempotent notification write succeeds. */
final class TradeMetadataMutation {
    enum Kind { CREATE, INBOX, BLOCK, DELIVERED }
    record Creation(long beforeOrdinal, long ordinal, TradeBook.Deal deal) {}
    record Control(String owner, String target, boolean before, boolean after) {}
    record Delivery(String key, long before, long sequence) {}
    private final Kind kind;
    private final JsonObject payload;
    private TradeMetadataMutation(Kind kind, JsonObject payload) { this.kind = kind; this.payload = payload.deepCopy(); }
    Kind kind() { return kind; }
    JsonObject payload() { return payload.deepCopy(); }

    static TradeMetadataMutation create(long before, TradeBook.Deal deal) throws IOException {
        var change = new JsonObject(); change.addProperty("beforeOrdinal", before); change.addProperty("ordinal", Math.addExact(before, 1));
        change.add("deal", Json.GSON.toJsonTree(deal)); return command("create", change);
    }
    static TradeMetadataMutation inbox(String owner, boolean before, boolean after) throws IOException {
        var change = new JsonObject(); change.addProperty("owner", owner); change.addProperty("before", before); change.addProperty("after", after);
        return command("inbox", change);
    }
    static TradeMetadataMutation block(String owner, String target, boolean before, boolean after) throws IOException {
        var change = new JsonObject(); change.addProperty("owner", owner); change.addProperty("target", target);
        change.addProperty("before", before); change.addProperty("after", after); return command("block", change);
    }
    static TradeMetadataMutation delivered(List<Delivery> deliveries) throws IOException {
        var change = new JsonObject(); var receipts = new JsonArray();
        for (var delivery : deliveries) receipts.add(Json.GSON.toJsonTree(delivery));
        change.add("receipts", receipts); return command("delivered", change);
    }
    private static TradeMetadataMutation command(String kind, JsonObject change) throws IOException {
        var payload = new JsonObject(); payload.addProperty("kind", kind); payload.add("change", change); return decode(payload);
    }

    static TradeMetadataMutation decode(JsonObject payload) throws IOException {
        try {
            Json.keys(payload, "kind", "change"); String kind = Json.str(payload, "kind");
            var command = new TradeMetadataMutation(switch (kind) {
                case "create" -> Kind.CREATE; case "inbox" -> Kind.INBOX; case "block" -> Kind.BLOCK; case "delivered" -> Kind.DELIVERED;
                default -> throw new IllegalArgumentException("Unsupported Trade metadata mutation");
            }, payload);
            switch (command.kind) {
                case CREATE -> command.creation();
                case INBOX, BLOCK -> command.control();
                case DELIVERED -> command.deliveries();
            }
            return command;
        } catch (RuntimeException invalid) { throw new IOException("Invalid Trade metadata mutation", invalid); }
    }

    Creation creation() throws IOException {
        var change = payload.getAsJsonObject("change"); Json.keys(change, "beforeOrdinal", "ordinal", "deal");
        long before = exact(change, "beforeOrdinal"), ordinal = exact(change, "ordinal");
        if (before < 0 || ordinal != Math.addExact(before, 1)) throw new IOException("Invalid Trade creation sequence");
        var value = change.getAsJsonObject("deal"); String id = Json.str(value, "id");
        var state = new JsonObject(); var deals = new JsonObject(); deals.add(id, value); state.add("deals", deals);
        var deal = TradeSnapshotCodec.legacy(state).deals.get(id);
        uuid(id); uuid(deal.a); uuid(deal.b); name(deal.nameA); name(deal.nameB);
        if (!deal.status.equals("draft") || deal.revision != 1 || deal.frozenAt != 0 || deal.gift || deal.acceptedA || deal.acceptedB
                || deal.createdAt < 0 || deal.expires <= deal.createdAt || !deal.left.isEmpty() || !deal.right.isEmpty()
                || deal.publishedLeft != null || deal.publishedRight != null || deal.previousLeft != null || deal.previousRight != null
                || !Json.GSON.toJsonTree(deal).equals(value)) throw new IOException("New Trade must begin as an empty canonical draft");
        return new Creation(before, ordinal, deal);
    }
    Control control() throws IOException {
        var change = payload.getAsJsonObject("change");
        if (kind == Kind.INBOX) Json.keys(change, "owner", "before", "after");
        else Json.keys(change, "owner", "target", "before", "after");
        String owner = Json.str(change, "owner"), target = kind == Kind.BLOCK ? Json.str(change, "target") : "";
        uuid(owner); if (kind == Kind.BLOCK) uuid(target);
        boolean before = bool(change, "before"), after = bool(change, "after");
        if (before == after || owner.equals(target)) throw new IOException("Invalid Trade control transition");
        return new Control(owner, target, before, after);
    }
    List<Delivery> deliveries() throws IOException {
        var change = payload.getAsJsonObject("change"); Json.keys(change, "receipts"); var values = change.getAsJsonArray("receipts");
        if (values.isEmpty() || values.size() > 32) throw new IOException("Invalid Trade delivery batch");
        var result = new ArrayList<Delivery>(values.size()); String previous = "";
        for (var value : values) {
            var receipt = value.getAsJsonObject(); Json.keys(receipt, "key", "before", "sequence"); String key = Json.str(receipt, "key");
            String[] identity = key.split(":", -1); if (identity.length != 2) throw new IOException("Invalid Trade delivery identity");
            uuid(identity[0]); uuid(identity[1]);
            long before = exact(receipt, "before"), sequence = exact(receipt, "sequence");
            if (before < 0 || sequence <= before || key.compareTo(previous) <= 0) throw new IOException("Invalid Trade delivery order");
            result.add(new Delivery(key, before, sequence)); previous = key;
        }
        return List.copyOf(result);
    }
    static void uuid(String value) throws IOException {
        try { if (!UUID.fromString(value).toString().equals(value)) throw new IOException("Invalid Trade UUID"); }
        catch (RuntimeException invalid) { throw new IOException("Invalid Trade UUID", invalid); }
    }
    private static void name(String value) throws IOException {
        if (value == null || value.isBlank() || value.length() > 128 || value.chars().anyMatch(Character::isISOControl)) throw new IOException("Invalid Trade display name");
    }
    private static long exact(JsonObject value, String key) {
        if (!value.getAsJsonPrimitive(key).isNumber()) throw new IllegalArgumentException("Invalid Trade integer type");
        return value.get(key).getAsBigDecimal().longValueExact();
    }
    private static boolean bool(JsonObject value, String key) {
        if (!value.getAsJsonPrimitive(key).isBoolean()) throw new IllegalArgumentException("Invalid Trade boolean type");
        return value.get(key).getAsBoolean();
    }
}
