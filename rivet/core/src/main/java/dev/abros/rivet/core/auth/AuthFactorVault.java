package dev.abros.rivet.core.auth;

import dev.abros.rivet.core.PgDatabase;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;

/** Local key is backed up separately from PostgreSQL. Ciphertexts are bound to account and purpose. */
public final class AuthFactorVault {
    private final byte[] key;
    private AuthFactorVault(byte[] key){if(key.length!=32)throw new IllegalArgumentException("Invalid Auth factor key");this.key=key.clone();}

    /** Startup must use this overload before enabling authentication or accepting factor changes. */
    public static AuthFactorVault open(Path directory, PgDatabase database) throws Exception {
        Objects.requireNonNull(database, "database");
        return database.transaction(() -> {
            // A cursor keeps restore verification bounded even for a large account database.
            // Read every ciphertext: a matching first account does not prove a complete restore.
            try (var query = database.connection().prepareStatement(
                    "SELECT account,secret,pending FROM auth_factors WHERE secret IS NOT NULL OR pending IS NOT NULL")) {
                query.setFetchSize(128);
                try (var rows = query.executeQuery()) {
                    boolean encryptedFactors = rows.next();
                    AuthFactorVault vault = load(directory, encryptedFactors);
                    while (encryptedFactors) {
                        verify(vault, rows.getString(1), "totp", rows.getString(2));
                        verify(vault, rows.getString(1), "pending", rows.getString(3));
                        encryptedFactors = rows.next();
                    }
                    return vault;
                }
            }
        });
    }

    private static void verify(AuthFactorVault vault, String account, String purpose, String encrypted)
            throws KeyException {
        if (encrypted == null) return;
        try {
            vault.open(account, purpose, encrypted);
        } catch (GeneralSecurityException invalid) {
            // Never attach provider errors, ciphertexts, decrypted values or account identifiers.
            throw new KeyException(KeyProblem.MISMATCH,
                    "Auth factor key does not decrypt the stored second factors. Restore rivet/auth-factors.key "
                    + "and PostgreSQL from a matching backup; encrypted records may also be damaged. "
                    + "No factors have been reset or replaced.");
        }
    }

    /** Standalone vault creation. Server startup must also verify the database through open(Path, PgDatabase). */
    public static AuthFactorVault open(Path directory)throws Exception{
        return load(directory, false);
    }

    public enum KeyProblem { MISSING, INVALID, MISMATCH }

    public static final class KeyException extends IOException {
        private final KeyProblem problem;
        private KeyException(KeyProblem problem, String message) { super(message); this.problem = problem; }
        public KeyProblem problem() { return problem; }
    }

    private static AuthFactorVault load(Path directory, boolean required)throws Exception{
        Path path=directory.resolve("auth-factors.key");
        if(Files.isSymbolicLink(directory)||Files.isSymbolicLink(path))throw new IOException("Unsafe Auth factor key path");
        if(required&&!Files.exists(path))throw new KeyException(KeyProblem.MISSING,
                "Missing rivet/auth-factors.key while PostgreSQL contains encrypted second factors. "
                + "Restore the original key from the matching server backup. No replacement key was created.");
        Files.createDirectories(directory);
        if(!Files.exists(path)){
            Path temp=Files.createTempFile(directory,"auth-factors-",".tmp");
            try{AuthTls.privateFile(temp);Files.write(temp,AuthSecrets.random(32));Files.move(temp,path);}finally{Files.deleteIfExists(temp);}
        }
        AuthTls.privateFile(path);if(Files.size(path)!=32)throw new KeyException(KeyProblem.INVALID,
                "Invalid rivet/auth-factors.key length. Restore the original 32-byte key from the matching server backup; "
                + "do not edit or regenerate it.");return new AuthFactorVault(Files.readAllBytes(path));
    }
    public String seal(String owner,String purpose,String secret)throws GeneralSecurityException{
        byte[] iv=AuthSecrets.random(12);var cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));cipher.updateAAD((owner+":"+purpose).getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(iv)+":"+Base64.getEncoder().encodeToString(cipher.doFinal(secret.getBytes(StandardCharsets.US_ASCII)));
    }
    public String open(String owner,String purpose,String sealed)throws GeneralSecurityException{
        try{String[] parts=sealed.split(":",-1);if(parts.length!=2)throw new GeneralSecurityException("Invalid factor ciphertext");byte[] iv=Base64.getDecoder().decode(parts[0]);if(iv.length!=12)throw new GeneralSecurityException("Invalid factor nonce");var cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));cipher.updateAAD((owner+":"+purpose).getBytes(StandardCharsets.UTF_8));return new String(cipher.doFinal(Base64.getDecoder().decode(parts[1])),StandardCharsets.US_ASCII);}
        catch(IllegalArgumentException invalid){throw new GeneralSecurityException("Invalid factor ciphertext",invalid);}
    }
}
