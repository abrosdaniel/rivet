package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.io.File;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Actual subprocess termination complements the native Minecraft ItemEntity crash suite. */
class TradeJournalCrashTest {
    @TempDir Path directory;

    @Test void killAfterPrepareKeepsEscrowAndRejectsPossibleWorldEntity() throws Exception { crash("prepared", 64, true); }
    @Test void killAfterPlayerReceiptCommitsExactlyOnce() throws Exception { crash("receipt", 0, false); }
    @Test void killAfterCommitDoesNotRepeatTheHandoff() throws Exception { crash("committed", 0, false); }

    private void crash(String checkpoint, int expected, boolean rejected) throws Exception {
        String separator = File.pathSeparator;
        String classpath = location(Child.class) + separator + location(TradeJournal.class) + separator + location(JsonObject.class);
        String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        var process = new ProcessBuilder(java, "-cp", classpath, Child.class.getName(), directory.toString(), checkpoint)
                .redirectErrorStream(true).redirectOutput(directory.resolve("child.log").toFile()).start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
                while (!Files.exists(directory.resolve("checkpoint"))) {
                    if (!process.isAlive()) fail("Crash child exited before checkpoint: " + Files.readString(directory.resolve("child.log")));
                    Thread.sleep(10);
                }
            });
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            dev.abros.rivet.core.CrashProcess.awaitRelease(directory);
            var journal = new TradeJournal(directory);
            var book = journal.recover((player, receipt) -> {
                try { return Files.exists(directory.resolve("player-receipt")) && receipt.equals(Files.readString(directory.resolve("player-receipt"))); }
                catch (Exception failure) { throw new IllegalStateException(failure); }
            });
            assertEquals(expected, book.get("count").getAsInt());
            assertEquals(rejected ? 1 : 0, journal.abortedDrops().size());
            assertEquals(expected, journal.recover((player, receipt) -> { throw new AssertionError("Recovery repeated receipt consumption"); }).get("count").getAsInt());
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(10, TimeUnit.SECONDS); }
        }
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    public static final class Child {
        public static void main(String[] args) throws Exception {
            Path directory = Path.of(args[0]);
            var journal = new TradeJournal(directory);
            var before = new JsonObject(); before.addProperty("count", 64);
            journal.prepare(before, "", ""); journal.commit();
            var next = new JsonObject(); next.addProperty("count", 0);
            journal.prepare(next, "player", "receipt", new TradeJournal.Drop(UUID.randomUUID().toString(), "minecraft:overworld", 17, -23));
            if (!args[1].equals("prepared")) {
                Path receipt = directory.resolve("player-receipt");
                Files.writeString(receipt, "receipt");
                try (var file = FileChannel.open(receipt, StandardOpenOption.WRITE)) { file.force(true); }
            }
            if (args[1].equals("committed")) journal.commit();
            Files.writeString(directory.resolve("checkpoint"), args[1]);
            // No graceful shutdown or recovery code in this process may run.
            new java.util.concurrent.CountDownLatch(1).await();
        }
    }
}
