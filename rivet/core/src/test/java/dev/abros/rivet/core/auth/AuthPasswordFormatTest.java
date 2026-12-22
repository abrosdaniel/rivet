package dev.abros.rivet.core.auth;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AuthPasswordFormatTest {
    @Test void versionedAndHistoricalPasswordsUseTheSameUnchangedWorkFactor() {
        char[] password = "Synthetic format fixture".toCharArray();
        String current = AuthSecrets.password(password);
        assertTrue(current.startsWith("$argon2id$v=19$m=65536,t=3,p=1$"));
        String[] parts = current.split("\\$");
        String historical = parts[4] + ":" + parts[5];
        assertTrue(AuthSecrets.verify(password, current));
        assertTrue(AuthSecrets.verify(password, historical));
        assertFalse(AuthSecrets.verify("wrong".toCharArray(), historical));
        assertFalse(AuthSecrets.verify(password, current.replace("m=65536", "m=1048576")));
        assertFalse(AuthSecrets.verify(password, current.replace("t=3", "t=1")));
        assertFalse(AuthSecrets.verify(password, current.replace("v=19", "v=16")));
        for (String malformed : new String[]{"", "!invalid:base64!", "a:b:c", "x".repeat(1000), "a:b"})
            assertFalse(AuthSecrets.verify(password, malformed));
    }
}
