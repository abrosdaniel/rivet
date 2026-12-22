package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.util.Set;

/** Notification menu use cases; the caller retains transaction, receipt and feature ownership. */
final class NotificationMenu {
    static final Set<String> OPERATIONS = Set.of("list", "detail", "preferences", "read", "noticeOpen", "noticeNavigate");
    private final PgDatabase database;
    private final CommunityStore store;
    private final NotificationStore notifications;

    NotificationMenu(PgDatabase database, CommunityStore store, NotificationStore notifications) {
        this.database = database; this.store = store; this.notifications = notifications;
    }

    JsonObject request(CommunityStore.Actor actor, JsonObject input, String operation, String section) throws Exception {
        if (!section.equals("notifications") || !OPERATIONS.contains(operation)) throw new IllegalArgumentException("Incorrect notification route");
        long now = System.currentTimeMillis();
        switch (operation) {
            case "noticeOpen", "noticeNavigate" -> { return open(actor, input, operation, now); }
            case "preferences" -> savePreferences(actor, input, now);
            case "read" -> read(actor, input);
            default -> { }
        }
        return list(actor, input, now);
    }

    private JsonObject open(CommunityStore.Actor actor, JsonObject input, String operation, long now) throws Exception {
        String id = Json.opt(input, "id", "");
        var notice = notifications.owned(actor.id(), Long.parseLong(id));
        notice.addProperty("canNavigate", NotificationNavigation.available(notice));
        JsonObject route = null;
        if (operation.equals("noticeNavigate")) route = NotificationNavigation.resolve(store, actor, notice, input);
        else { notifications.read(actor.id(), id, true); notice.addProperty("read", true); }
        var request = new JsonObject(); request.addProperty("request", Json.opt(input, "request", ""));
        var reply = list(actor, request, now);
        if (route == null) reply.add("notice", notice); else reply.add("noticeRoute", route);
        return reply;
    }

    private JsonObject list(CommunityStore.Actor actor, JsonObject input, long now) throws Exception {
        var reply = store.menuContext(actor, input, "notifications", now);
        var entries = new CommunityQueries(database).notices(actor, input);
        reply.add("notificationCategories", notifications.categories(actor.id()));
        return CommunityStore.menuPage(input, reply, entries);
    }

    // Old home/preferences and notification/read envelopes use these same domain operations.
    void read(CommunityStore.Actor actor, JsonObject input) throws Exception {
        notifications.read(actor.id(), Json.opt(input, "id", ""), input.has("exact") && input.get("exact").getAsBoolean());
    }
    void savePreferences(CommunityStore.Actor actor, JsonObject input, long now) throws Exception {
        var value = input.has("preferencePatch") ? notifications.patchPreferences(actor.id(), input.getAsJsonObject("preferencePatch")) : input.getAsJsonObject("preferences");
        Json.keys(value, "muted", "snoozeUntil");
        if (value.has("snoozeUntil")) { long until = value.get("snoozeUntil").getAsLong(); require(until >= 0 && until <= now + 7 * 86400000L); }
        if (!value.has("muted") || value.getAsJsonArray("muted").size() > 256) throw new IllegalArgumentException(Messages.text("rivet.message.error_be7104288140"));
        for (var category : value.getAsJsonArray("muted")) require(NotificationCategories.valid(category.getAsString()));
        notifications.savePreferences(actor.id(), value);
    }
    private static void require(boolean ok) { if (!ok) throw new CommunityFailure(CommunityFailure.Code.FORBIDDEN, Messages.text("rivet.core.action_unavailable_or_insufficient_permissions_be2b2971")); }
}
