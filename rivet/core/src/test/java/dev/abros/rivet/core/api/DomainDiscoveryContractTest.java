package dev.abros.rivet.core.api;

import dev.abros.rivet.core.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class DomainDiscoveryContractTest {
    @TempDir Path root;

    @Test void restAndTypedJavaDiscoveryAgreeAcrossConfigurationChanges() throws Exception {
        var db = TestDatabase.database(root);
        for (boolean limited : List.of(false, true)) {
            String configuration = ServerSettings.template();
            if (limited) for (String module : List.of("groups", "reports", "server", "map", "chat"))
                configuration = configuration.replaceAll("(?ms)(\\[" + module + "\\][^\\[]*?)^enabled = true", "$1enabled = false");
            var settings = ServerSettings.parse(configuration);
            var store = new CommunityStore(db, CommunityStore.defaults(), settings.modules());
            var resources = new CommunityApiResources(db, store, settings).pack(() -> null);
            var domains = new DomainRest(null, null, store, resources).commands(new CommunityApiCommands(db, store, settings));
            try (var java = new JavaDomains(db, store, settings).pack(() -> null); var feed = RestApiTest.feed()) {
                var rest = new RestApi(feed, new RestApiTest.Auth(), RestApiTest.settings(Set.of("capabilities")), domains);
                var response = rest.handle(RestApiTest.request("GET", "/api/v1/capabilities"));
                assertEquals(200, response.status(), response.body());
                var advertised = new HashSet<String>();
                for (var value : Json.parse(response.body()).getAsJsonArray("capabilities")) {
                    String name = value.getAsString();
                    if (name.startsWith("rest.") && !name.equals("rest.sessions")) advertised.add(name.substring(5));
                }
                var typed = java.connect("contract_reader", UUID.randomUUID()).capabilities().get(5, TimeUnit.SECONDS);
                var comparable = new HashSet<>(typed);
                comparable.removeIf(name -> name.endsWith(".watch"));
                assertEquals(advertised, comparable);
                assertTrue(typed.contains("pack.read"));
                assertFalse(typed.contains("pack.write"));
                assertEquals(!limited, typed.contains("groups.write"));
                assertEquals(!limited, typed.contains("map.read"));
                assertEquals(!limited, typed.contains("reports.manage"));
                assertEquals(!limited, typed.contains("server.control.write"));
                assertEquals(!limited, typed.contains("chat.read"));
                assertTrue(typed.contains("notifications.read"));
                assertTrue(java.connect("public_reader", null).capabilities().get(5, TimeUnit.SECONDS).stream()
                        .noneMatch(name -> name.endsWith(".write")));
                assertTrue(typed.stream().noneMatch(name -> RetiredFeatures.contains(name.split("\\.", 2)[0])));
            }
        }
    }
}
