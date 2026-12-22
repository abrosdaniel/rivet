package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MenuRoutesTest {
    private static JsonObject request(String action) {
        var query = new JsonObject(); query.addProperty("action", action); return query;
    }
    private static final class Policy implements MenuRoutes.Policy<String> {
        final List<String> calls = new ArrayList<>();
        String denied = "";
        void check(String stage) { calls.add(stage); if (stage.equals(denied)) throw new SecurityException(stage); }
        public void module(String context, JsonObject request) { check("module"); }
        public void feature(String context, String feature) { check("feature:" + feature); }
        public void permission(String context, String permission) { check("permission:" + permission); }
    }

    @Test void everyDenialPreventsDomainWorkAndRechecksEachRequest() throws Exception {
        var policy = new Policy(); var handled = new ArrayList<String>();
        var routes = new MenuRoutes<>(List.of(new MenuRoutes.Route<String>("history", "menu", "rivet.admin", (actor, query) -> handled.add(actor))), policy);
        assertTrue(routes.dispatch("first", request("history")));
        assertEquals(List.of("module", "feature:menu", "permission:rivet.admin"), policy.calls);
        for (String stage : List.of("module", "feature:menu", "permission:rivet.admin")) {
            policy.denied = stage; policy.calls.clear();
            assertThrows(SecurityException.class, () -> routes.dispatch("revoked", request("history")));
            assertEquals(stage, policy.calls.getLast());
            assertEquals(List.of("first"), handled);
        }
        policy.denied = "";
        assertTrue(routes.dispatch("restored", request("history")));
        assertEquals(List.of("first", "restored"), handled);
    }

    @Test void duplicateOrUnspecifiedPolicyCannotBecomeAnAmbiguousRegistration() {
        var route = new MenuRoutes.Route<String>("players", "players", "", (a, q) -> {});
        assertThrows(IllegalArgumentException.class, () -> new MenuRoutes<>(List.of(route, route), new Policy()));
        assertThrows(IllegalArgumentException.class, () -> new MenuRoutes.Route<String>("players", "", "", (a, q) -> {}));
        assertThrows(IllegalArgumentException.class, () -> new MenuRoutes.Route<String>("typo", "menu", "", (a, q) -> {}));
        assertThrows(NullPointerException.class, () -> new MenuRoutes<>(List.of(route), null));
    }

    @Test void unknownRouteDelegatesWithoutConsumingAnotherHandlersPolicy() throws Exception {
        var policy = new Policy();
        var routes = new MenuRoutes<String>(List.of(), policy);
        assertFalse(routes.dispatch("viewer", request("community")));
        assertTrue(policy.calls.isEmpty());
    }

    @Test void authenticatedPlayerRouteStillRequiresModuleAndFeaturePolicy() throws Exception {
        var policy = new Policy(); var handled = new ArrayList<String>();
        var routes = new MenuRoutes<>(List.of(new MenuRoutes.Route<String>("players", "players", "", (actor, query) -> handled.add(actor))), policy);
        policy.denied = "module";
        assertThrows(SecurityException.class, () -> routes.dispatch("signed-out", request("players")));
        assertTrue(handled.isEmpty()); policy.denied = ""; policy.calls.clear();
        assertTrue(routes.dispatch("viewer", request("players")));
        assertEquals(List.of("module", "feature:players", "permission:"), policy.calls);
    }
}
