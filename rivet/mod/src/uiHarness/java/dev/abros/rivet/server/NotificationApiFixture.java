package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.api.ApiKeys;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Real loopback HTTP into the running server, then ordinary player packet delivery. */
@EventBusSubscriber(modid = "rivet")
public final class NotificationApiFixture {
    private static final UUID OTHER = UUID.nameUUIDFromBytes("Notification API other recipient".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    private static UUID recipient;
    private static ApiKeys.Issued issued;
    private static String token;
    private static long id, revision, createdAt;
    private static boolean busy;
    @SubscribeEvent public static void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event) {
        if (!"true".equals(System.getenv("RIVET_NOTIFICATION_API_FIXTURE"))) return;
        var root = Commands.literal("notificationApiFixture").requires(source -> source.hasPermission(4));
        for (String operation : Set.of("seed", "update", "revoke", "expiry", "expired"))
            root.then(Commands.literal(operation).executes(context -> run(context.getSource().getPlayerOrException(), operation)));
        event.getDispatcher().register(root);
    }
    private static int run(ServerPlayer player, String operation) {
        if (busy) throw new IllegalStateException("Notification API fixture still running");
        if (recipient != null && !recipient.equals(player.getUUID())) throw new IllegalStateException("Wrong API fixture recipient");
        busy = true; UUID who = player.getUUID(); var server = player.server;
        ServerFeatures.storage(() -> {
            try (var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build()) {
                switch (operation) {
                    case "seed" -> seed(http, who);
                    case "update" -> update(http);
                    case "revoke" -> revoke(http);
                    case "expiry" -> expiry(http);
                    case "expired" -> expired();
                }
                server.execute(() -> { busy = false; player.sendSystemMessage(Component.literal("RIVET_NOTIFICATION_API_" + operation.toUpperCase(java.util.Locale.ROOT))); });
            } catch (Exception failure) {
                server.execute(() -> busy = false);
                System.out.println("RIVET_NOTIFICATION_API_SERVER_FAILED operation=" + operation);
                failure.printStackTrace();
            }
        });
        return 1;
    }
    private static void seed(HttpClient http, UUID who) throws Exception {
        if (recipient != null) throw new IllegalStateException("API fixture requires a fresh profile");
        if (!ServerDatabase.settings().flag("api.http.enabled")) throw new IllegalStateException("Fixture REST listener is disabled");
        recipient = who;
        var directory = Path.of("rivet", "notification-api-fixture"); Files.createDirectories(directory);
        var keys = ServerApiKeys.authorization();
        issued = keys.create(directory, "native_notices", Set.of("notifications.publish", "notifications.revoke"), 1, 120);
        token = consume(issued);
        String foreign = consume(keys.create(directory, "native_foreign", Set.of("notifications.publish", "notifications.revoke"), 1, 120));
        String readonly = consume(keys.create(directory, "native_readonly", Set.of("notifications.read"), 1, 120));
        var first = request(http, token, "PUT", recipient, 0, message(false), 200);
        id = first.get("id").getAsLong(); revision = first.get("revision").getAsLong();
        check(first.equals(request(http, token, "PUT", recipient, 0, message(false), 200)), "Duplicate publication changed its receipt");
        request(http, foreign, "PUT", recipient, revision, message(false), 409);
        request(http, foreign, "DELETE", recipient, revision, "", 200);
        request(http, readonly, "PUT", recipient, 0, message(false), 403);
        request(http, token, "PUT", recipient, revision, "{\"title\":\"Invalid read\",\"body\":\"\",\"read\":true}", 400);
        request(http, token, "PUT", OTHER, 0, "{\"title\":\"Foreign recipient sentinel\",\"body\":\"Must stay private\"}", 200);
        var row = persisted(); createdAt = row.get("at").getAsLong();
        check(!row.get("read").getAsBoolean() && ServerFeatures.communityStore().unread(recipient.toString()) == 1, "Dedup/foreign namespace changed unread state");
        System.out.println("RIVET_NOTIFICATION_API_RIGHTS_OK dedup=true namespace=true recipient=true readOwnedByPlayer=true");
    }
    private static void update(HttpClient http) throws Exception {
        check(persisted().get("read").getAsBoolean(), "Actual player read did not reach persistence");
        long previous = revision;
        var result = request(http, token, "PUT", recipient, previous, message(true), 200);
        revision = result.get("revision").getAsLong();
        check(result.get("id").getAsLong() == id && revision > previous, "Update changed identity or failed to advance revision");
        check(result.equals(request(http, token, "PUT", recipient, previous, message(true), 200)), "Lost update reply was not replayable");
        var saved = persisted();
        check(saved.get("at").getAsLong() == createdAt && saved.get("read").getAsBoolean(), "Update reset creation time/read state");
        check(ServerFeatures.communityStore().unread(recipient.toString()) == 0, "Update repeated unread delivery");
        System.out.println("RIVET_NOTIFICATION_API_UPDATE_OK replay=true sameId=true readPreserved=true");
    }
    private static void revoke(HttpClient http) throws Exception {
        request(http, token, "DELETE", recipient, revision, "", 200);
        request(http, token, "DELETE", recipient, revision, "", 200);
        ServerDatabase.get().transaction(() -> {
            try (var query = ServerDatabase.get().connection().prepareStatement("SELECT count(*) FILTER (WHERE recipient=?),count(*) FILTER (WHERE recipient=?) FROM notices")) {
                query.setString(1, recipient.toString()); query.setString(2, OTHER.toString());
                try (var rows = query.executeQuery()) { rows.next(); check(rows.getLong(1) == 0 && rows.getLong(2) == 1, "Revoke deleted another recipient or left its own card"); }
            }
            return null;
        });
        ServerApiKeys.authorization().state(issued.key().id(), "revoke");
        request(http, token, "PUT", recipient, 0, message(false), 401);
        token = null;
        System.out.println("RIVET_NOTIFICATION_API_SERVER_OK realHttp=true dedup=true update=true revoke=true rights=true");
    }
    private static JsonObject persisted() throws Exception {
        return ServerDatabase.get().transaction(() -> {
            try (var query = ServerDatabase.get().connection().prepareStatement("SELECT body,read FROM notices WHERE id=? AND recipient=?")) {
                query.setLong(1, id); query.setString(2, recipient.toString());
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) throw new IllegalStateException("API notice is missing");
                    var body = Json.parse(rows.getString(1)); body.addProperty("read", rows.getInt(2) != 0); return body;
                }
            }
        });
    }
    private static void expiry(HttpClient http) throws Exception {
        var directory = Path.of("rivet", "notification-api-fixture");
        issued = ServerApiKeys.authorization().create(directory, "native_expiry", Set.of("notifications.publish"), 1, 120);
        token = consume(issued);
        var message = new JsonObject(); message.addProperty("title", "Temporary parcel");
        message.addProperty("body", "Expires without a manual refresh");
        message.addProperty("expiresAt", System.currentTimeMillis() + 8000);
        var receipt = request(http, token, "PUT", recipient, 0, message.toString(), 200);
        id = receipt.get("id").getAsLong(); revision = receipt.get("revision").getAsLong();
        check(!persisted().get("read").getAsBoolean(), "Expiring card is not unread");
        ServerApiKeys.authorization().state(issued.key().id(), "revoke"); token = null;
    }
    private static void expired() throws Exception {
        // HUD expiry can precede the once-per-second publisher sweep. Observe it
        // from the fixture worker, releasing the transaction between samples.
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!ServerDatabase.get().transaction(() -> {
            try (var query = ServerDatabase.get().connection().prepareStatement(
                    "SELECT count(*) FILTER (WHERE recipient=?), count(*) FILTER (WHERE recipient=?), "
                    + "count(*) FILTER (WHERE recipient=? AND id=? AND expires_at>0) FROM notices")) {
                query.setString(1, recipient.toString()); query.setString(2, OTHER.toString()); query.setString(3, recipient.toString()); query.setLong(4, id);
                try (var rows = query.executeQuery()) {
                    rows.next();
                    check(rows.getLong(2) == 1, "Expiry affected another recipient");
                    if (rows.getLong(1) == 0) return true;
                    check(rows.getLong(1) == 1 && rows.getLong(3) == 1, "Unexpected notice after expiry");
                    return false;
                }
            }
        })) {
            check(System.nanoTime() < deadline, "Expiry failed physical cleanup");
            Thread.sleep(100);
        }
        System.out.println("RIVET_NOTIFICATION_API_EXPIRY_OK physical=true otherRecipientPreserved=true");
    }
    private static JsonObject request(HttpClient http, String secret, String method, UUID to, long expected, String body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + ServerDatabase.settings().number("api.http.port") + "/api/v1/notifications/mail/" + to + "/parcel"))
            .timeout(Duration.ofSeconds(8)).header("Authorization", "Bearer " + secret).header("If-Match", "\"" + expected + "\"")
            .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        check(response.statusCode() == status, "Unexpected REST status " + response.statusCode() + " for " + method + "; expected " + status);
        return Json.parse(response.body());
    }
    private static String consume(ApiKeys.Issued key) throws Exception {
        try { return Files.readString(key.deliveryFile()).strip(); } finally { Files.delete(key.deliveryFile()); }
    }
    private static String message(boolean changed) {
        return changed ? "{\"title\":\"Parcel updated\",\"body\":\"Changed contents\",\"translations\":{\"ru_ru\":{\"title\":\"Посылка обновлена\",\"body\":\"Состав изменён\"}}}"
            : "{\"title\":\"Parcel ready\",\"body\":\"Your parcel is ready\",\"translations\":{\"ru_ru\":{\"title\":\"Посылка готова\",\"body\":\"Ваша посылка готова\"}}}";
    }
    private static void check(boolean ok, String message) { if (!ok) throw new IllegalStateException(message); }
    private NotificationApiFixture() {}
}
