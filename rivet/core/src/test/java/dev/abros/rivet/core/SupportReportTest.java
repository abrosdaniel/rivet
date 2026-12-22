package dev.abros.rivet.core;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SupportReportTest {
    @TempDir Path root;

    @Test void recursiveAllowlistExcludesSecretsEvenInsideRecognizedObjects() throws Exception {
        String secret = "private_password_TOTP_api_key_chat_nickname_address";
        JsonObject source = Json.parse("""
                {"javaFeature":21,"databaseHealthy":false,"databaseDetailsUnavailable":true,"queues":{"READ":{"queued":4,"capacity":64,"oldestAgeMillis":1000}},
                 "databasePool":{"active":2},"outbox":{"pending":10,"delivery":{"failed":2,"firstFailureAt":1000,"lastFailureAt":2000}},
                 "passwordWork":{"waiting":3},"modules":{"chat":true},
                 "trade":{"state":"FAILED","journalBytes":123,"diskCheckedAt":1000,"lowSpace":true,"queue":{"queued":4,"rejected":2,"stopping":true}},
                 "adapters":[{"id":"envelope","runtimeState":"FAILED","available":false,"totalFailures":4}],
                 "timings":{"database.transaction":{"count":5}},"recentErrors":[{"operation":"players","count":3}]}
                """);
        contaminate(source, secret);
        source.addProperty("system",secret);source.addProperty("architecture",secret);
        var safe = SupportReport.capture(secret, source).json();
        assertFalse(safe.toString().contains(secret));
        assertEquals("unknown",safe.get("rivetVersion").getAsString());
        assertFalse(safe.get("databaseHealthy").getAsBoolean());
        assertTrue(safe.get("databaseDetailsUnavailable").getAsBoolean());
        assertEquals(2000,safe.getAsJsonObject("outbox").getAsJsonObject("delivery").get("lastFailureAt").getAsLong());
        assertEquals(1000,safe.getAsJsonObject("queues").getAsJsonObject("READ").get("oldestAgeMillis").getAsLong());
        assertEquals("FAILED",safe.getAsJsonArray("adapters").get(0).getAsJsonObject().get("runtimeState").getAsString());
        assertEquals(5,safe.getAsJsonObject("timings").getAsJsonObject("database.transaction").get("count").getAsLong());
        assertEquals("FAILED",safe.getAsJsonObject("trade").get("state").getAsString());
        assertEquals(123,safe.getAsJsonObject("trade").get("journalBytes").getAsLong());
        assertEquals(2,safe.getAsJsonObject("trade").getAsJsonObject("queue").get("rejected").getAsLong());
        assertFalse(safe.has("password"));
    }

    @Test void labelsAndCountersCannotSmuggleArbitraryText() throws Exception {
        var source=Json.parse("""
                {"system":"linux","architecture":"arm64","javaFeature":"SECRET_NUMBER","heapUsedBytes":-1,
                 "heapMaxBytes":1.5,"databaseLatencyMs":18446744073709551616,
                 "databasePool":{"active":"SECRET_PASSWORD"},"queues":{"SECRET_PLAYER":{"queued":1}},
                 "trade":{"state":"SECRET_STATE","sequence":"SECRET_UUID","journalBytes":-1,"queue":{"queued":1.5,"rejected":"SECRET_TEXT"}},
                 "adapters":[{"id":"SECRET_UUID","runtimeState":"READY"},{"id":"spark","runtimeState":"SECRET_URL"}],
                 "timings":{"SECRET_OPERATION":{"count":1}},"recentErrors":[{"operation":"SECRET_NAME","type":"SECRET_CLASS","count":2}]}
                """);
        var safe=SupportReport.capture("2.12.3",source).json();
        assertFalse(safe.toString().contains("SECRET"));
        assertFalse(safe.has("heapMaxBytes"));assertFalse(safe.has("databaseLatencyMs"));
        assertEquals("other",safe.getAsJsonArray("recentErrors").get(0).getAsJsonObject().get("operation").getAsString());
        assertEquals("linux",safe.get("system").getAsString());
        assertTrue(safe.getAsJsonObject("queues").isEmpty());
    }

    @Test void exportUsesSanitizedSnapshotAndRetainsOnlyTenOwnReports() throws Exception {
        var source=Json.parse("{\"javaFeature\":21}");var report=SupportReport.capture("2.12.3",source);
        source.addProperty("password","SECRET");report.json().addProperty("password","SECRET");
        Path last=null;
        for(int n=0;n<12;n++)last=report.write(root);
        assertNotNull(last);assertEquals(21,Json.parse(Files.readString(last)).get("javaFeature").getAsInt());
        assertFalse(Files.readString(last).contains("SECRET"));
        try(var files=Files.list(last.getParent())){assertEquals(10,files.count());}
        var unrelated=last.getParent().resolve("owner-notes.json");Files.writeString(unrelated,"owner");
        report.write(root);assertEquals("owner",Files.readString(unrelated));
        if(Files.getFileStore(root).supportsFileAttributeView("posix"))
            assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),Files.getPosixFilePermissions(last));
    }

    @Test void exportRejectsSymlinkedDirectoriesAndLeavesTargetsUntouched() throws Exception {
        Path outside=Files.createDirectory(root.resolve("outside"));
        try { Files.createSymbolicLink(root.resolve("rivet"),outside); }
        catch(UnsupportedOperationException|java.nio.file.FileSystemException unsupported){org.junit.jupiter.api.Assumptions.assumeTrue(false,"Symlinks unavailable");}
        var report=SupportReport.capture("2.12.3",new JsonObject());
        assertThrows(java.io.IOException.class,()->report.write(root));
        try(var files=Files.list(outside)){assertEquals(0,files.count());}
        Files.delete(root.resolve("rivet"));Path rivet=Files.createDirectory(root.resolve("rivet"));
        Files.createSymbolicLink(rivet.resolve("diagnostics"),outside);
        assertThrows(java.io.IOException.class,()->report.write(root));
        try(var files=Files.list(outside)){assertEquals(0,files.count());}
    }

    @Test void malformedAndAbsentSectionsRemainUnknownInsteadOfInventingZeros() throws Exception {
        var report=SupportReport.capture("2.12.3",Json.parse("{\"queues\":null,\"recentErrors\":{},\"adapters\":42,\"outbox\":\"bad\"}")).json();
        assertFalse(report.has("databaseHealthy"));assertFalse(report.getAsJsonObject("outbox").has("pending"));
        assertTrue(report.getAsJsonArray("adapters").isEmpty());assertTrue(report.getAsJsonArray("recentErrors").isEmpty());
    }

    private static void contaminate(JsonElement value,String secret) {
        if(value.isJsonObject()) {
            var object=value.getAsJsonObject();for(var child:new ArrayList<>(object.entrySet()))contaminate(child.getValue(),secret);
            object.addProperty("password",secret);object.addProperty("url",secret);object.addProperty("reason",secret);
        } else if(value.isJsonArray())for(var child:value.getAsJsonArray())contaminate(child,secret);
    }
}
