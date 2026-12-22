package dev.abros.rivet.server;

/** Small assertion bridge for native headless fixtures; no JUnit or fixtures enter release jars. */
final class TradeStorageFixtureChecks {
    @FunctionalInterface interface Checked { void run() throws Throwable; }
    static void assertTrue(boolean value) { assertTrue(value, "Expected true"); }
    static void assertTrue(boolean value, String message) { if (!value) throw new AssertionError(message); }
    static void assertFalse(boolean value) { assertFalse(value, "Expected false"); }
    static void assertFalse(boolean value, String message) { assertTrue(!value, message); }
    static void assertEquals(Object expected, Object actual) { assertEquals(expected, actual, "Values differ"); }
    static void assertEquals(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) throw new AssertionError(message + ": expected=" + expected + ", actual=" + actual);
    }
    static void fail(String message) { throw new AssertionError(message); }
    static <T> T assertInstanceOf(Class<T> type, Object value) {
        if (!type.isInstance(value)) throw new AssertionError("Expected " + type.getSimpleName() + ", got " + (value == null ? "null" : value.getClass().getSimpleName()));
        return type.cast(value);
    }
    static <T extends Throwable> T assertThrows(Class<T> type, Checked action) { return assertThrows(type, action, "Expected " + type.getSimpleName()); }
    static <T extends Throwable> T assertThrows(Class<T> type, Checked action, String message) {
        try { action.run(); } catch (Throwable error) {
            if (type.isInstance(error)) return type.cast(error);
            throw new AssertionError(message + ": unexpected exception", error);
        }
        throw new AssertionError(message + ": no exception");
    }
    private TradeStorageFixtureChecks() {}
}
