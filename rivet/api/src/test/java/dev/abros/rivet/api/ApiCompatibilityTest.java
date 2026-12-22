package dev.abros.rivet.api;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ApiCompatibilityTest {
    @Test void publicBinaryDescriptorsAndGenericContractsRemainCompatible() throws Exception {
        var current = ApiAbiSnapshot.read(Path.of(RivetApi.class.getProtectionDomain().getCodeSource().getLocation().toURI()), RivetApi.class.getClassLoader());
        try (var input = getClass().getResourceAsStream("/compatibility/2.12.3-api.txt")) {
            assertNotNull(input);
            var missing = new TreeSet<>(new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)).lines().toList());
            missing.removeAll(current);
            assertTrue(missing.isEmpty(), () -> "Public API contracts removed/changed:\n" + String.join("\n", missing));
        }
    }
}
