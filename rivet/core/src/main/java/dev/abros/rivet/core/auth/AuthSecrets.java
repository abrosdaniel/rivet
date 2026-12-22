package dev.abros.rivet.core.auth;

import java.security.*;
import java.util.*;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

/** Fixed, bounded password work factor; never accept KDF parameters from the network. */
public final class AuthSecrets {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PASSWORD_PREFIX = "$argon2id$v=19$m=65536,t=3,p=1$";
    private AuthSecrets() {}
    public static byte[] random(int size) { byte[] out=new byte[size]; RANDOM.nextBytes(out); return out; }
    public static String token() { return Base64.getUrlEncoder().withoutPadding().encodeToString(random(32)); }
    public static String digest(String token) { return digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
    public static String digest(byte[] value) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); } catch(GeneralSecurityException e) { throw new IllegalStateException(e); } }
    public static String password(char[] password) {
        return password(password,6);
    }
    public static String password(char[] password,int minimumLength) {
        if(minimumLength<6||minimumLength>128)throw new IllegalArgumentException("Invalid minimum password length");
        if(password.length<minimumLength||password.length>128)throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.password_must_contain_f339bfa7")+minimumLength+dev.abros.rivet.core.Messages.text("rivet.ui.128_characters_6bc827fb"));
        byte[] salt=random(16),hash=derive(password,salt);
        try{return PASSWORD_PREFIX+Base64.getEncoder().withoutPadding().encodeToString(salt)+"$"+Base64.getEncoder().withoutPadding().encodeToString(hash);}
        finally{Arrays.fill(hash,(byte)0);}
    }
    public static boolean verify(char[] password,String encoded) {
        if(password.length>128||encoded==null||encoded.length()>160)return false;
        // Old salt:hash values remain readable. Parameters are fixed, never taken
        // from a stored/network-supplied work factor or silently downgraded.
        String[] parts=encoded.startsWith(PASSWORD_PREFIX)?encoded.substring(PASSWORD_PREFIX.length()).split("\\$",-1):encoded.split(":",-1);
        if(parts.length!=2)return false;
        byte[] salt,expected;
        try{salt=Base64.getDecoder().decode(parts[0]);expected=Base64.getDecoder().decode(parts[1]);}
        catch(IllegalArgumentException malformed){return false;}
        if(salt.length!=16||expected.length!=32)return false;
        byte[] actual=derive(password,salt);try{return MessageDigest.isEqual(expected,actual);}finally{Arrays.fill(actual,(byte)0);}
    }
    private static byte[] derive(char[] password,byte[] salt) {
        return AuthPasswordBudget.compute(()->deriveBounded(password,salt));
    }
    private static byte[] deriveBounded(char[] password,byte[] salt) {
        var generator=new Argon2BytesGenerator();
        generator.init(new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13).withSalt(salt).withMemoryAsKB(65536).withIterations(3).withParallelism(1).build());
        byte[] hash=new byte[32];generator.generateBytes(password,hash);return hash;
    }
}
