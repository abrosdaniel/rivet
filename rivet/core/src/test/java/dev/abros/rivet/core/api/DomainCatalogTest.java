package dev.abros.rivet.core.api;

import dev.abros.rivet.core.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Published authorization boundaries; a matched route is still validated by its handler. */
class DomainCatalogTest {
    private static final String ID = "00000000-0000-4000-8000-000000000001";

    @Test void publicAndPrivateResourcesKeepTheirDistinctScopes() {
        var routes = Map.ofEntries(
                Map.entry("players/online", "players.presence.read"),
                Map.entry("map/positions", "map.positions.read"),
                Map.entry("map/waystones", "map.waystones.read"),
                Map.entry("map/layers/example_mod/test/objects", "map.read"),
                Map.entry("map/layers", "map.read"),
                Map.entry("groups/" + ID + "/members", "groups.read"),
                Map.entry("groups/" + ID + "/applications", "groups.read"),
                Map.entry("groups/" + ID + "/invitations", "groups.read"),
                Map.entry("groups/" + ID + "/markers", "groups.read"),
                Map.entry("admin/server", "server.control.read"),
                Map.entry("admin/server/announcements", "server.control.read"),
                Map.entry("admin/map/objects/" + ID, "moderation.manage"),
                Map.entry("admin/reports/" + ID, "reports.manage"),
                Map.entry("reports/" + ID, "reports.read"),
                Map.entry("pack", "pack.read"),
                Map.entry("statistics/" + ID, "statistics.read"),
                Map.entry("skins/" + ID, "skins.read"),
                Map.entry("profiles/" + ID, "profiles.read"),
                Map.entry("me/notifications", "notifications.read"),
                Map.entry("me/notification-preferences", "notifications.read"),
                Map.entry("chat/history", "chat.read"),
                Map.entry("chat/channels", "chat.read"),
                Map.entry("me/map/objects/" + ID, "map.read"),
                Map.entry("map/territories", "map.read"),
                Map.entry("map/objects/" + ID, "map.read"));
        routes.forEach((path, scope) -> {
            assertEquals(scope, CommunityApiResources.scope(path), path);
            assertTrue(ApiKeys.SCOPES.contains(scope), path);
        });
        assertNotEquals(CommunityApiResources.scope("reports/" + ID), CommunityApiResources.scope("admin/reports/" + ID));
        assertNotEquals(CommunityApiResources.scope("map/objects/" + ID), CommunityApiResources.scope("admin/map/objects/" + ID));
    }

    @Test void writesNeverInheritReadOnlyOrOrdinaryPlayerScopes() {
        var writes = Map.ofEntries(
                Map.entry("admin/server/maintenance", "server.control.write"),
                Map.entry("admin/map/objects/" + ID + "/review", "moderation.manage"),
                Map.entry("admin/reports/" + ID + "/reply", "reports.manage"),
                Map.entry("chat/messages", "chat.write"), Map.entry("reports", "reports.write"),
                Map.entry("map/objects/" + ID + "/submit", "map.write"),
                Map.entry("me/profile", "profiles.write"),
                Map.entry("me/notification-preferences", "notifications.write"),
                Map.entry("me/notifications/42/read", "notifications.write"),
                Map.entry("groups", "groups.write"));
        writes.forEach((path, scope) -> {
            assertEquals(scope, CommunityApiCommands.scope(path), path);
            assertTrue(ApiKeys.SCOPES.contains(scope), path);
        });
        for (String path : List.of("pack", "players/online", "map/positions", "map/waystones",
                "statistics/" + ID, "skins/" + ID, "profiles/" + ID, "me/notifications"))
            assertNull(CommunityApiCommands.scope(path), path);
        for (String path : List.of("other", "reports-extra", "admin/reports-extra", "admin/map/objects-extra",
                "me/notifications/abc/read", "map/layers/example_mod/test/private", "chat/history-extra")) {
            assertNull(CommunityApiResources.scope(path), path);
            assertNull(CommunityApiCommands.scope(path), path);
        }
    }

    @Test void retiredRoutesRemainRecognizableWithoutBeingAdvertised() {
        var store = new CommunityStore(null, CommunityStore.defaults());
        for (String domain : List.of("events", "board", "polls", "ideas")) {
            assertEquals(domain + ".write", CommunityApiCommands.scope(domain));
            assertTrue(ApiKeys.SCOPES.contains(domain + ".read"));
            assertTrue(DomainRest.DOMAINS.contains(domain));
        }
        assertEquals("tasks.read", CommunityApiResources.scope("tasks/" + ID));
        assertEquals("tasks.write", CommunityApiCommands.scope("tasks/" + ID));
        assertEquals(Set.of("rest.sessions", "rest.groups.read", "rest.groups.write"),
                new DomainRest(null, null, store).commands(new CommunityApiCommands(null, store, null)).capabilities());
    }

    @Test void discoveryDoesNotInventWriteSupportAndHiddenCommunitiesStayHidden() {
        var store = new CommunityStore(null, CommunityStore.defaults());
        var resources = Set.of("rest.pack.read", "rest.skins.read", "rest.statistics.read",
                "rest.players.presence.read", "rest.map.positions.read", "rest.map.waystones.read",
                "rest.notifications.read", "rest.reports.manage", "rest.map.layers");
        var java = DomainCatalog.capabilities(resources, store, true, true, false);
        assertTrue(java.containsAll(Set.of("groups.write", "groups.watch", "notifications.write", "notifications.watch")));
        for (String resource : List.of("pack", "skins", "statistics", "players.presence", "map.positions", "map.waystones")) {
            assertFalse(java.contains(resource + ".write"));
            assertTrue(java.contains(resource + ".read"));
            assertTrue(java.contains(resource + ".watch"));
        }
        assertTrue(java.contains("reports.manage"));
        assertFalse(java.contains("reports.manage.write"));
        assertFalse(java.contains("map.layers.write"));
        assertFalse(DomainCatalog.capabilities(resources, store, false, true, false).contains("groups.write"));
        var configured = CommunityStore.defaults();
        configured.getAsJsonArray("sections").remove(new com.google.gson.JsonPrimitive("groups"));
        store.configure(configured);
        assertFalse(DomainCatalog.capabilities(resources, store, true, true, false).contains("groups.read"));
        assertFalse(DomainCatalog.capabilities(resources, store, true, true, false).contains("groups.write"));
        assertFalse(DomainCatalog.capabilities(resources, store, true, true, false).contains("groups.watch"));
        assertThrows(UnsupportedOperationException.class, () -> java.add("pack.write"));
    }
}
