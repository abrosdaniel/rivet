package dev.abros.rivet.core.trade;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TradeCompactionCrashTest {
    @TempDir Path temporary;
    @Test void killBeforeCurrentKeepsCommittedWalOwnership() throws Exception { crash("before-current"); }
    @Test void killAfterCurrentRecoversTheReboundCut() throws Exception { crash("after-current"); }
    @Test void killAfterOneSegmentDeleteResumesRemainingCompaction() throws Exception { crash("after-segment"); }
    @Test void killAfterRetiredDirectoryRenameResumesDeletion() throws Exception { crash("after-rename"); }
    @Test void killAfterOneRetiredFileDeleteResumesDeletion() throws Exception { crash("after-file"); }
    @Test void killAfterAllDeletesPreservesReceiptsAndFutureWrites() throws Exception { crash("after-all"); }
    private void crash(String point) throws Exception {
        Path root = temporary.resolve("store"), log = temporary.resolve("child.log");
        String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        String classpath = location(Child.class) + File.pathSeparator + location(TradeRepository.class) + File.pathSeparator + location(JsonObject.class);
        var child = new ProcessBuilder(java, "-cp", classpath, Child.class.getName(), root.toString(), point).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
                while (!Files.exists(root.resolve("ready"))) {
                    if (!child.isAlive()) fail(Files.readString(log)); Thread.sleep(10);
                }
            });
            var proof = Json.parse(Files.readString(root.resolve("proof.json")), 4096);
            var physical = new HashMap<>(Map.of(TradeCompactionTest.A, Json.str(proof, "receipt"))); String id = Json.str(proof, "id");
            assertThrows(java.io.IOException.class, () -> TradeRepository.open(root, TradeCompactionTest.STORE, physical));
            child.destroyForcibly(); assertTrue(child.waitFor(10, TimeUnit.SECONDS)); assertNotEquals(0, child.exitValue());
            dev.abros.rivet.core.CrashProcess.awaitRelease(temporary);
            try (var repository = TradeRepository.open(root, TradeCompactionTest.STORE, physical)) {
                assertEquals(62, repository.deal(id).left.getFirst().count()); assertEquals(1, repository.historySize(id));
                repository.compact(128); TradeCompactionTest.edit(repository, id, 61, physical);
            }
            try (var repository = TradeRepository.open(root, TradeCompactionTest.STORE, physical)) { assertEquals(61, repository.deal(id).left.getFirst().count()); }
        } finally { if (child.isAlive()) { child.destroyForcibly(); child.waitFor(10, TimeUnit.SECONDS); } }
    }
    private static String location(Class<?> type) throws Exception { return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(); }
    public static final class Child {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]); String point = args[1], id = TradeCompactionTest.seed(root);
            Path oldest = root.resolve("checkpoints").resolve(TradeCheckpoint.open(root).descriptor().id());
            var physical = new HashMap<>(Map.of(TradeCompactionTest.A, ""));
            var repository = TradeRepository.open(root, TradeCompactionTest.STORE, physical);
            TradeCompactionTest.edit(repository, id, 63, physical); repository.checkpoint();
            TradeCompactionTest.edit(repository, id, 62, physical);
            var proof = new JsonObject(); proof.addProperty("id", id); proof.addProperty("receipt", physical.get(TradeCompactionTest.A));
            Files.writeString(root.resolve("proof.json"), Json.GSON.toJson(proof));
            if (!point.equals("before-current")) repository.checkpoint();
            if (point.equals("after-segment")) repository.compact(1);
            if (point.equals("after-rename") || point.equals("after-file")) {
                Path garbage = oldest.resolveSibling("gc-" + oldest.getFileName());
                Files.move(oldest, garbage, java.nio.file.StandardCopyOption.ATOMIC_MOVE); TradeFiles.forceDirectory(garbage.getParent());
                if (point.equals("after-file")) { Files.delete(garbage.resolve("state.bin")); TradeFiles.forceDirectory(garbage); }
            }
            if (point.equals("after-all")) repository.compact(128);
            Files.writeString(root.resolve("ready"), point); new CountDownLatch(1).await();
        }
    }
}
