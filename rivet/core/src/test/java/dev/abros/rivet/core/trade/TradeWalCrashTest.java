package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeWalCrashTest {
    @TempDir Path directory;
    @Test void killAfterPreparedRecordPreservesUnresolvedOwnership() throws Exception { crash("prepared", 1, false); }
    @Test void killAfterDurableCommitDoesNotLoseOrRepeatIt() throws Exception { crash("committed", 2, false); }
    @Test void killDuringHeaderAppendKeepsTheDurablePrefix() throws Exception { crash("header", 1, true); }
    @Test void killDuringPayloadAppendKeepsTheDurablePrefix() throws Exception { crash("payload", 1, true); }

    private void crash(String point, int expected, boolean tail) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        String classpath = location(Child.class) + File.pathSeparator + location(TradeWal.class) + File.pathSeparator + location(JsonObject.class);
        var log = directory.resolve("child.log");
        var child = new ProcessBuilder(java, "-cp", classpath, Child.class.getName(), directory.toString(), point)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
                while (!Files.exists(directory.resolve("checkpoint"))) {
                    if (!child.isAlive()) fail("WAL child exited before crash boundary: " + Files.readString(log));
                    Thread.sleep(10);
                }
            });
            assertThrows(java.io.IOException.class, () -> new TradeWal(directory.resolve("wal")), "A live foreign writer must retain its lock");
            child.destroyForcibly(); assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            dev.abros.rivet.core.CrashProcess.awaitRelease(directory);
            try (var journal = new TradeWal(directory.resolve("wal"))) {
                var entries = new ArrayList<TradeWal.Entry>(); journal.replay(entries::add);
                assertEquals(expected, entries.size()); assertEquals(tail, journal.incompleteTail().isPresent());
                assertEquals(64, entries.getFirst().payload().get("count").getAsInt());
                if (expected == 2) {
                    assertEquals(TradeWal.Kind.COMMIT, entries.getLast().kind());
                    assertEquals(entries.getFirst().transaction(), entries.getLast().transaction());
                }
                if (tail) journal.discardIncompleteTail(expected);
            }
            try (var reopened = new TradeWal(directory.resolve("wal"))) {
                assertEquals(expected, reopened.head().sequence()); assertTrue(reopened.incompleteTail().isEmpty());
            }
        } finally { if (child.isAlive()) { child.destroyForcibly(); child.waitFor(10, TimeUnit.SECONDS); } }
    }
    private static String location(Class<?> type) throws Exception { return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(); }

    public static final class Child {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]); var journal = new TradeWal(root.resolve("wal"));
            UUID transaction = UUID.randomUUID(); var payload = new JsonObject(); payload.addProperty("count", 64);
            journal.append(TradeWal.Kind.PREPARE, transaction, payload);
            Runnable checkpoint = () -> {
                try { Files.writeString(root.resolve("checkpoint"), args[1]); new CountDownLatch(1).await(); }
                catch (Exception failure) { throw new IllegalStateException(failure); }
            };
            if (args[1].equals("prepared")) checkpoint.run();
            if (args[1].equals("header")) TradeWalFaultChannel.install(journal, 40, checkpoint, false);
            if (args[1].equals("payload")) TradeWalFaultChannel.install(journal, 137, checkpoint, false);
            journal.append(TradeWal.Kind.COMMIT, transaction, Json.parse("{\"count\":0}", 100));
            checkpoint.run();
        }
    }
}
