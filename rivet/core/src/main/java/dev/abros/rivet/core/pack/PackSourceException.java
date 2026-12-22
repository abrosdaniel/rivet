package dev.abros.rivet.core.pack;

import dev.abros.rivet.core.Messages;
import java.io.IOException;
import java.net.URI;
import java.util.*;

/** Safe, bounded source diagnostics. Provider bodies and raw exception messages are never retained. */
public final class PackSourceException extends IOException {
    public enum Stage { CONFIGURATION, METADATA, DOWNLOAD, VERIFY }
    public enum Code { CONFIGURATION, CREDENTIALS, ACCESS_DENIED, NOT_FOUND, RATE_LIMITED,
        UNAVAILABLE, DNS, TLS, TIMEOUT, CANCELLED, METADATA, UNSUPPORTED, FILE, HASH, IO }
    public enum Reason { NONE, UNKNOWN_SETTING, STRING_SETTING, VERSION_LINK, KEY_ENV, PRIMARY_FILE,
        PROJECT, MOD_FILE, DUPLICATE_FILE, SIZE, HASH, DOWNLOAD_URL, INVALID_JSON }
    public record Failure(int entry, String component, String source, Stage stage, Code code,
                          int status, long retryAt, String setting, Reason reason, String endpoint) {
        public Failure {
            component = safeLabel(component);
            source = safeSource(source);
            endpoint = endpoint == null || endpoint.isEmpty() ? "" : safeSource(endpoint);
            setting = setting != null && setting.matches("[A-Za-z_][A-Za-z0-9_]{0,127}") ? setting : "";
        }
        public String message() { return message(true); }
        private String message(boolean includeEndpoint) {
            String owner = component.isEmpty() ? "mods[" + entry + "]" : component + " (mods[" + entry + "])";
            return owner + " — " + Messages.text("rivet.core.pack_source_stage_" + stage.name().toLowerCase(Locale.ROOT))
                + ": " + Messages.text((reason == Reason.NONE ? "rivet.core.pack_source_code_" + code.name().toLowerCase(Locale.ROOT) : "rivet.core.pack_source_reason_" + reason.name().toLowerCase(Locale.ROOT)))
                + (status == 0 ? "" : " (HTTP " + status + ")")
                + (setting.isEmpty() ? "" : " [" + setting + "]") + " — " + source
                + (includeEndpoint && !endpoint.isEmpty() && !endpoint.equals(source) ? "\n" + Messages.text("rivet.core.pack_source_endpoint") + ": " + endpoint : "")
                + (retryAt == 0 ? "" : "; " + String.format(Locale.ROOT, Messages.text("rivet.core.pack_source_retry"), java.time.Instant.ofEpochMilli(retryAt)));
        }
    }
    private final String diagnosticId = UUID.randomUUID().toString();
    private final List<Failure> failures;
    private final boolean complete;
    public PackSourceException(List<Failure> failures, boolean complete) {
        super(null, null); // Never attach raw provider exceptions: they can contain credentials or response bodies.
        if (failures.isEmpty() || failures.size() > 8) throw new IllegalArgumentException("Source failure count");
        this.failures = List.copyOf(failures);
        this.complete = complete;
    }
    public List<Failure> failures() { return failures; }
    public boolean complete() { return complete; }
    public String diagnosticId() { return diagnosticId; }
    /** The first source remains actionable in chat; the ID links all details in the server log. */
    public String summary() {
        return heading() + "\n" + failures.getFirst().message(false)
            + (failures.size() > 1 || !complete ? "\n" + Messages.text("rivet.core.pack_source_log_details") : "");
    }
    private String heading() {
        return String.format(Locale.ROOT, Messages.text("rivet.core.pack_source_summary"), diagnosticId, failures.size());
    }
    @Override public String getMessage() {
        return heading()
            + "\n" + String.join("\n", failures.stream().map(Failure::message).toList())
            + (complete ? "" : "\n" + Messages.text("rivet.core.pack_source_incomplete"));
    }
    /** Original provider link without credentials, query tokens, fragments or control characters. */
    static String safeSource(String raw) {
        try {
            URI uri = URI.create(raw);
            if (uri.getHost() == null || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) return "[invalid URL]";
            String path = uri.getRawPath();
            // Only known public provider link shapes are safe to reproduce in logs.
            if (uri.getHost().equals("modrinth.com") && path.matches("/mod/[A-Za-z0-9._+\\-]{1,128}/version/[A-Za-z0-9._+\\-]{1,128}"))
                return uri.getScheme() + "://modrinth.com" + path;
            if (Set.of("curseforge.com", "www.curseforge.com").contains(uri.getHost()) && path.matches("/minecraft/mc-mods/[A-Za-z0-9._+\\-]{1,128}/files/[0-9]{1,10}"))
                return uri.getScheme() + "://" + uri.getHost() + path;
            boolean publicEndpoint = switch (uri.getHost()) {
                case "api.modrinth.com" -> path.matches("/v2/project/[A-Za-z0-9._+\\-]{1,128}/version/[A-Za-z0-9._+\\-]{1,128}");
                case "api.curseforge.com" -> path.equals("/v1/mods/search") || path.matches("/v1/mods/[0-9]{1,12}/files/[0-9]{1,12}");
                case "cdn.modrinth.com" -> path.matches("/data/[A-Za-z0-9._+\\-]{1,128}/versions/[A-Za-z0-9._+\\-]{1,128}/[A-Za-z0-9._+%()\\-]{1,256}\\.jar");
                case "edge.forgecdn.net", "mediafilez.forgecdn.net" -> path.matches("/files/[0-9]{1,12}/[0-9]{1,12}/[A-Za-z0-9._+%()\\-]{1,256}\\.jar");
                default -> false;
            };
            if (publicEndpoint) return uri.getScheme() + "://" + uri.getHost() + path;
            return uri.getScheme() + "://" + uri.getHost() + "/[redacted path]";
        } catch (RuntimeException invalid) { return "[invalid URL]"; }
    }
    static String safeLabel(String raw) {
        return raw != null && raw.matches("[A-Za-z0-9._-]{1,64}") ? raw : "";
    }
}
