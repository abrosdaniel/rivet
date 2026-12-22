package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.TradeJournal;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeMigrationCrashTest {
    @TempDir Path root;
    @Test void killAfterBackupResumesConversion() throws Exception { crash("backup"); }
    @Test void killAfterConversionResumesFencing() throws Exception { crash("converted"); }
    @Test void killAfterFenceNeverReopensLegacyOwnership() throws Exception { crash("fenced"); }
    @Test void killAfterActivationKeepsTheSameTarget() throws Exception { crash("active"); }
    @Test void killAfterSentinelBeforePhaseRecordResumesWithoutLegacyFallback() throws Exception { crash("fence-written"); }
    @Test void killAfterCurrentBeforePhaseRecordKeepsTheSelectedTarget() throws Exception { crash("current-written"); }
    private void crash(String point) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        String classpath = location(Child.class) + File.pathSeparator + location(TradeMigration.class) + File.pathSeparator + location(JsonObject.class);
        var log = root.resolve("child.log");
        var child = new ProcessBuilder(java, "-cp", classpath, Child.class.getName(), root.resolve("trades").toString(), point).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
                while (!Files.exists(root.resolve("trades/checkpoint"))) {
                    if (!child.isAlive()) fail(Files.readString(log)); Thread.sleep(10);
                }
            });
            assertThrows(java.io.IOException.class, () -> TradeMigration.open(root.resolve("trades"), (player, receipt) -> false));
            child.destroyForcibly(); assertTrue(child.waitFor(10, TimeUnit.SECONDS)); assertNotEquals(0, child.exitValue());
            dev.abros.rivet.core.CrashProcess.awaitRelease(root);
            Path target;
            try (var migration = TradeMigration.open(root.resolve("trades"), (player, receipt) -> { throw new AssertionError("Recovered backup must not repeat legacy mutation"); })) {
                migration.convert(); migration.fence(); target = migration.activate();
            }
            try (var migration = TradeMigration.open(root.resolve("trades"), (player, receipt) -> false)) {
                assertEquals(target, migration.activate()); assertEquals(TradeMigration.Phase.ACTIVE, migration.phase());
            }
            var reader = new TradeSnapshotCodec.Reader(); TradeCheckpoint.open(target).replay(reader::accept);
            var book = reader.finish().book(); assertEquals(64, book.deals.values().iterator().next().left.getFirst().count());
            assertThrows(RuntimeException.class, () -> new TradeJournal(root.resolve("trades")).recover((player, receipt) -> false));
        } finally { if (child.isAlive()) { child.destroyForcibly(); child.waitFor(10, TimeUnit.SECONDS); } }
    }
    private static String location(Class<?> type) throws Exception { return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(); }
    public static final class Child {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]); TradeMigrationTest.seed(root);
            var migration = TradeMigration.open(root, (player, receipt) -> false);
            if (!args[1].equals("backup")) migration.convert();
            if (args[1].equals("fence-written")) migration.installFence();
            if (args[1].equals("fenced") || args[1].equals("active") || args[1].equals("current-written")) migration.fence();
            if (args[1].equals("current-written")) migration.installPointer();
            if (args[1].equals("active")) migration.activate();
            Files.writeString(root.resolve("checkpoint"), args[1]); new CountDownLatch(1).await();
        }
    }
}
