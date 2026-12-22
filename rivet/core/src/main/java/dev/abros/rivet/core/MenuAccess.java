package dev.abros.rivet.core;

import java.util.function.Predicate;

/** Availability for menu affordances and command help. The server still authorizes each operation. */
public final class MenuAccess {
    private MenuAccess() {}

    public static boolean enabled(String right, Predicate<String> module) {
        if (right.startsWith("rivet.studio.")) return module.test("studio");
        if (right.startsWith("rivet.report") || right.startsWith("rivet.moderat")) return module.test("reports");
        return switch (right) {
            case "rivet.maintenance", "rivet.restart", "rivet.announce", "rivet.pinAnnouncement" -> module.test("server");
            default -> true;
        };
    }

    public static boolean staffRight(String right, Predicate<String> module) {
        return !right.startsWith("rivet.stats.") && !right.startsWith("rivet.studio.") && enabled(right, module);
    }
}
