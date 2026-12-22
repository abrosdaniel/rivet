package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Proves the proposed migration fence against the actual historical writer, not a reimplementation. */
class TradeLegacyFenceTest {
    @TempDir Path temporary;

    @Test void historicalWriterRejectsVersionSentinelBeforeChangingOwnership() throws Exception {
        var classes = compileHistoricalWriter();
        var world = temporary.resolve("legacy"); Files.createDirectories(world);
        String book = "{\"count\":64,\"component\":\"preserve-me\"}";
        String sentinel = "{\"format\":2,\"migration\":\"fixture\",\"legacyWriterBlocked\":true}";
        Files.writeString(world.resolve("book.json"), book);
        Files.writeString(world.resolve("pending.json"), sentinel);
        run(classes, world, "reject");
        assertEquals(book, Files.readString(world.resolve("book.json")));
        assertEquals(sentinel, Files.readString(world.resolve("pending.json")));
        try (var files = Files.list(world)) { assertEquals(2, files.count()); }
    }

    @Test void restoredLegacyBackupIsReadableByTheHistoricalWriter() throws Exception {
        var classes = compileHistoricalWriter();
        var world = temporary.resolve("restored"); Files.createDirectories(world);
        Files.writeString(world.resolve("book.json"), "{\"count\":64}");
        run(classes, world, "read");
        assertFalse(Files.exists(world.resolve("pending.json")));
        assertEquals(64, Json.parse(Files.readString(world.resolve("book.json")), 1000).get("count").getAsInt());
    }

    private Path compileHistoricalWriter() throws Exception {
        byte[] source;
        try (var input = getClass().getResourceAsStream("/trade/legacy-v1-TradeJournal.java.txt")) {
            assertNotNull(input); source = input.readAllBytes();
        }
        JsonObject provenance;
        try (var input = getClass().getResourceAsStream("/trade/legacy-v1-TradeJournal.json")) {
            assertNotNull(input); provenance = Json.parse(new String(input.readAllBytes(), StandardCharsets.UTF_8), 4096);
        }
        assertEquals(provenance.get("sha256").getAsString(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source)));
        var path = temporary.resolve("src/dev/abros/rivet/core/TradeJournal.java"); Files.createDirectories(path.getParent()); Files.write(path, source);
        var classes = temporary.resolve("classes"); Files.createDirectories(classes);
        var compiler = ToolProvider.getSystemJavaCompiler(); assertNotNull(compiler, "Historical compatibility proof requires the configured JDK");
        assertEquals(0, compiler.run(null, null, null, "-cp", location(TradeJournal.class) + File.pathSeparator + location(JsonObject.class),
                "-d", classes.toString(), path.toString()));
        return classes;
    }

    private void run(Path historical, Path world, String mode) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        String classpath = historical + File.pathSeparator + location(Probe.class) + File.pathSeparator + location(TradeJournal.class) + File.pathSeparator + location(JsonObject.class);
        var log = temporary.resolve("legacy-" + mode + ".log");
        var process = new ProcessBuilder(java, "-cp", classpath, Probe.class.getName(), world.toString(), mode, historical.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try { assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Historical writer probe hung"); assertEquals(0, process.exitValue(), Files.readString(log)); }
        finally { if (process.isAlive()) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); } }
    }
    private static String location(Class<?> type) throws Exception { return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(); }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            if (!Files.isSameFile(Path.of(location(TradeJournal.class)), Path.of(args[2]))) throw new AssertionError("Probe did not load the historical implementation");
            var journal = new TradeJournal(Path.of(args[0]));
            if (args[1].equals("read")) {
                if (journal.recover((player, receipt) -> false).get("count").getAsInt() != 64) throw new AssertionError("Legacy backup changed");
                return;
            }
            try { journal.recover((player, receipt) -> false); }
            catch (RuntimeException | java.io.IOException expected) { return; }
            throw new AssertionError("Historical writer ignored the new-format sentinel");
        }
    }
}
