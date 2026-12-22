package compatibility.v2_12_3;

import dev.abros.rivet.api.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** Compile only against the historical API; the checked-in JAR is what current tests execute. */
public final class LegacyConsumer {
    public static List<CompletableFuture<?>> retired(DomainApi api) {
        var id = UUID.randomUUID();
        return List.of(api.tasks(Optional.empty(), ""), api.task(id), api.taskDetails(id, 0, 0, OptionalLong.empty()),
                new DomainWatch.EventSchedule(id).read(api), api.community(DomainData.Community.EVENTS, ""),
                api.execute(id, System.currentTimeMillis(), new DomainCommand.CreateTask("legacy", "", Optional.empty())),
                api.execute(UUID.randomUUID(), System.currentTimeMillis(),
                        new DomainCommand.CommunityAction(id, 1, DomainCommand.Action.BOARD_RESPOND, "", List.of())));
    }

    public static CompletableFuture<?> active(DomainApi api) {
        // Keep the old no-argument constructor link as well as a supported domain read.
        if (!new DomainWatch.Notifications().locale().isEmpty()) throw new AssertionError("Default locale changed");
        var profile = new DomainData.Profile(UUID.randomUUID(), "legacy", "about", "interests", "revision");
        if (!profile.about().equals("about")) throw new AssertionError("Record accessor changed");
        return api.community(DomainData.Community.GROUPS, "");
    }
}
