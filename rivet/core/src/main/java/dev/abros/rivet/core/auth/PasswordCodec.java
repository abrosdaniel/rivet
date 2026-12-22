package dev.abros.rivet.core.auth;

/** CPU-only port. Implementations must never acquire a database connection. */
interface PasswordCodec {
    String encode(char[] password, int minimumLength);
    boolean verify(char[] password, String encoded);

    PasswordCodec ARGON2 = new PasswordCodec() {
        @Override public String encode(char[] password, int minimumLength) { return AuthSecrets.password(password, minimumLength); }
        @Override public boolean verify(char[] password, String encoded) { return AuthSecrets.verify(password, encoded); }
    };
}
