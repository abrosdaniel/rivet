package dev.abros.rivet.core.api;

import com.google.gson.JsonPrimitive;
import dev.abros.rivet.core.CommunityStore;
import java.util.HashSet;
import java.util.Set;

/** Shared domain discovery and route scope catalogue; handlers still own authorization and validation.
 * Historical routes/scopes remain recognizable so old consumers receive the existing retired error.
 * A capability describes a server feature, never a grant to the caller. */
public final class DomainCatalog {
    public static final Set<String> COMMUNITIES = Set.of("groups", "events", "board", "polls", "ideas");
    private static final Set<String> READ_ONLY = Set.of("players.presence.read", "map.positions.read",
            "map.waystones.read", "statistics.read", "skins.read", "pack.read");
    static final Set<String> SCOPES = Set.of("players.presence.read","map.positions.read","map.waystones.read","server.control.read","server.control.write","server.status.read", "server.status.subscribe", "sessions.password", "sessions.link", "groups.read", "events.read", "board.read", "polls.read", "ideas.read", "tasks.read", "map.read", "map.tiles.read", "map.render.manage", "profiles.read", "notifications.publish", "notifications.revoke", "notifications.read", "chat.read", "chat.write", "tasks.write", "map.write", "profiles.write", "notifications.write", "groups.write", "events.write", "board.write", "polls.write", "ideas.write", "reports.read", "reports.write", "reports.manage", "moderation.manage", "statistics.read", "skins.read", "pack.read", "websocket.connect", "websocket.ticket");

    static Set<String> capabilities(Set<String> resources, CommunityStore store, boolean writes, boolean watches, boolean rest) {
        var result = new HashSet<String>();
        for (String capability : resources) result.add(capability.substring("rest.".length()));
        var sections = store.configuration().getAsJsonArray("sections");
        for (String domain : COMMUNITIES)
            if (store.modules().enabled(domain) && sections.contains(new JsonPrimitive(domain))) result.add(domain + ".read");
        for (String capability : Set.copyOf(result)) {
            if (!capability.endsWith(".read")) continue;
            String domain = capability.substring(0, capability.length() - ".read".length());
            if (writes && !READ_ONLY.contains(capability)) result.add(domain + ".write");
            if (watches) result.add(domain + ".watch");
        }
        if (!rest) return Set.copyOf(result);
        var transport = new HashSet<String>();
        transport.add("rest.sessions");
        for (String capability : result) transport.add("rest." + capability);
        return Set.copyOf(transport);
    }

 public static String readScope(String path){
  if(path.equals("map/layers")||path.matches("map/layers/[a-z][a-z0-9_]{1,63}/[a-z0-9_][a-z0-9_.-]{0,63}/objects"))return "map.read";

  if(path.equals("players/online"))return "players.presence.read";
  if(path.equals("map/positions"))return "map.positions.read";
  if(path.equals("map/waystones"))return "map.waystones.read";

  if(path.matches("groups/[0-9a-f-]{36}/(members|applications|invitations|markers)"))return "groups.read";
  if(path.matches("events/[0-9a-f-]{36}/schedule"))return "events.read";
  if(path.equals("admin/server/announcements"))return "server.control.read";
  if(path.equals("admin/server"))return "server.control.read";
  if(path.equals("admin/map/objects")||path.startsWith("admin/map/objects/"))return "moderation.manage";
  if(path.equals("admin/reports")||path.startsWith("admin/reports/"))return "reports.manage";
  if(path.equals("pack"))return "pack.read";
  if(path.equals("reports")||path.startsWith("reports/"))return "reports.read";
  if(path.matches("statistics/[0-9a-f-]{36}"))return "statistics.read";
  if(path.matches("skins/[0-9a-f-]{36}"))return "skins.read";
  if(path.equals("tasks")||path.startsWith("tasks/"))return "tasks.read";
  if(path.startsWith("profiles/"))return "profiles.read";
  if(path.equals("me/notifications")||path.equals("me/notification-preferences"))return "notifications.read";
  if((path.equals("chat/history")||path.equals("chat/channels")))return "chat.read";
  if(path.equals("me/map/objects")||path.startsWith("me/map/objects/")||path.equals("map/territories")||path.equals("map/objects")||path.startsWith("map/objects/"))return "map.read";
  return null;
 }

 public static String writeScope(String path){
  if(path.startsWith("admin/server/"))return "server.control.write";
  if(path.startsWith("admin/map/objects/"))return "moderation.manage";
  if(path.startsWith("admin/reports/"))return "reports.manage";
  if(path.equals("chat/messages"))return "chat.write";
  if(path.equals("reports"))return "reports.write";
  if(path.equals("tasks")||path.startsWith("tasks/"))return "tasks.write";
  if(path.startsWith("map/objects/"))return "map.write";
  if(path.equals("me/notification-preferences"))return "notifications.write";
  if(path.equals("me/profile"))return "profiles.write";
  if(path.matches("me/notifications/[0-9]+/read"))return "notifications.write";
  String domain=path.split("/",-1)[0];return COMMUNITIES.contains(domain)?domain+".write":null;
 }

    private DomainCatalog() {}
}
