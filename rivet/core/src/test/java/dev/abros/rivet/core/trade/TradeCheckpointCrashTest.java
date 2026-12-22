package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeCheckpointCrashTest {
    @TempDir Path root;
    @Test void killedDuringStateWritingKeepsThePreviousCheckpoint() throws Exception { crash("writing", 64); }
    @Test void killedAfterDurablePreparationKeepsThePreviousCheckpoint() throws Exception { crash("prepared", 64); }
    @Test void killedAfterActivationSelectsTheNewCheckpoint() throws Exception { crash("activated", 32); }
    private void crash(String point, int expected) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        String classpath = location(Child.class) + File.pathSeparator + location(TradeWal.class) + File.pathSeparator + location(JsonObject.class);
        var log = root.resolve("child.log");
        var child = new ProcessBuilder(java, "-cp", classpath, Child.class.getName(), root.toString(), point).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
                while (!Files.exists(root.resolve("checkpoint"))) {
                    if (!child.isAlive()) fail(Files.readString(log)); Thread.sleep(10);
                }
            });
            child.destroyForcibly(); assertTrue(child.waitFor(10, TimeUnit.SECONDS)); assertNotEquals(0, child.exitValue());
            dev.abros.rivet.core.CrashProcess.awaitRelease(root);
            try (var wal = new TradeWal(root.resolve("wal"))) {
                var checkpoint = TradeCheckpoint.open(root); checkpoint.requireJournal(wal);
                var entries = new ArrayList<TradeCheckpoint.Entry>(); checkpoint.replay(entries::add);
                assertEquals(1, entries.size()); assertEquals(expected, entries.getFirst().value().get("count").getAsInt());
                assertEquals(2, wal.head().sequence(), "Uncheckpointed committed suffix is retained for replay");
            }
        } finally { if (child.isAlive()) { child.destroyForcibly(); child.waitFor(10, TimeUnit.SECONDS); } }
    }
    private static String location(Class<?> type) throws Exception { return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(); }
    public static final class Child {
        private static JsonObject value(int count) { var object = new JsonObject(); object.addProperty("count", count); return object; }
        private static TradeCheckpoint.Entry entry(int count) { return new TradeCheckpoint.Entry(TradeCheckpoint.Table.DEAL, "fixture", value(count)); }
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]); var wal = new TradeWal(root.resolve("wal"));
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(64));
            TradeCheckpoint.publish(root, wal, wal.head(), List.of(entry(64)));
            wal.append(TradeWal.Kind.COMMIT, UUID.randomUUID(), value(32));
            Runnable stop = () -> {
                try { Files.writeString(root.resolve("checkpoint"), args[1]); new CountDownLatch(1).await(); }
                catch (Exception failure) { throw new IllegalStateException(failure); }
            };
            Iterable<TradeCheckpoint.Entry> entries = args[1].equals("writing") ? () -> new Iterator<>() {
                int count;
                public boolean hasNext() { if (count > 0) stop.run(); return count == 0; }
                public TradeCheckpoint.Entry next() { count++; return entry(32); }
            } : List.of(entry(32));
            var prepared = TradeCheckpoint.prepare(root, wal, wal.head(), entries);
            if (args[1].equals("prepared")) stop.run();
            prepared.activate(root, wal); stop.run();
        }
    }
}
