package dev.abros.rivet.server;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.auth.AuthPasswordBudget;
import dev.abros.rivet.harness.MixedAuthData;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Finite real game/HTTP logins sharing the production KDF budget; no artificial permits or authentication bypass. */
@EventBusSubscriber(modid="rivet")
public final class MixedAuthFixture {
    private static final AtomicBoolean joined = new AtomicBoolean();
    private static volatile boolean enabled;
    private static Path control;

    @SubscribeEvent public static void tick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
        if (!enabled) return;
        var player = event.getServer().getPlayerList().getPlayer(MixedAuthData.id(MixedAuthData.NAME));
        if (player != null && AuthServer.authenticated(player)) joined.set(true);
    }
    @SubscribeEvent public static void started(net.neoforged.neoforge.event.server.ServerStartedEvent event) {
        if (!"true".equals(System.getenv("RIVET_AUTH_MIXED"))) return;
        var config = ServerDatabase.settings();
        if (!AuthServer.enabled() || !config.text("auth.mode").equals("base")
                || !config.text("database.host").equals("127.0.0.1")
                || !config.text("database.database").startsWith("rivet_")
                || !config.flag("api.http.enabled") || !config.text("api.http.bind").equals("127.0.0.1"))
            throw new IllegalStateException("A fresh loopback Auth/API profile is required");
        control = Path.of(System.getenv("RIVET_AUTH_MIXED_CONTROL"));
        enabled = true;
        var thread = new Thread(() -> run(event.getServer()), "Rivet mixed fixture");
        thread.setDaemon(true); thread.start();
    }
    private static void run(net.minecraft.server.MinecraftServer server) {
        var calls = Executors.newFixedThreadPool(6);
        var samples = Executors.newSingleThreadScheduledExecutor();
        var activeMax = new AtomicInteger(); var waitingMax = new AtomicInteger();
        var poolMax = new AtomicInteger(); var overlap = new AtomicBoolean();
        var monitorFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        dev.abros.rivet.core.api.ApiKeys.Issued key = null;
        try (var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build()) {
            var auth = AuthServer.apiStore();
            for (int n = -1; n < 12; n++) {
                String name = n < 0 ? MixedAuthData.NAME : MixedAuthData.apiName(n);
                check(auth.account(name) == null, "Fixture database is not fresh");
                auth.register(name, MixedAuthData.id(name).toString(), MixedAuthData.PASSWORD.toCharArray(), System.currentTimeMillis());
            }
            var directory = Path.of("rivet", "mixed-auth-fixture"); Files.createDirectories(directory);
            key = ServerApiKeys.authorization().create(directory, "mixed_auth", Set.of("sessions.password", "notifications.read"), 1, 120);
            final String token;
            try { token = Files.readString(key.deliveryFile()).strip(); } finally { Files.delete(key.deliveryFile()); }
            System.out.println("RIVET_AUTH_MIXED_READY accounts=13 calls=24 parallelHttp=6");
            waitFor(() -> Files.exists(control.resolve("client-ready")), 60000, "Client did not reach the real password screen");
            samples.scheduleAtFixedRate(() -> {
                try {
                    var budget = AuthPasswordBudget.snapshot(); var pool = ServerDatabase.get().poolState();
                    check(budget.active() <= budget.capacity() && budget.waiting() <= 16, "KDF budget exceeded");
                    check(pool.active() <= pool.capacity() && !pool.closed(), "Database pool exceeded or closed");
                    activeMax.accumulateAndGet(budget.active(), Math::max); waitingMax.accumulateAndGet(budget.waiting(), Math::max);
                    poolMax.accumulateAndGet(pool.active(), Math::max);
                    boolean game = false, api = false;
                    for (var entry : Thread.getAllStackTraces().entrySet()) {
                        String name = entry.getKey().getName();
                        if (!name.equals("Rivet auth") && !name.equals("Rivet HTTP request")) continue;
                        boolean kdf = java.util.Arrays.stream(entry.getValue()).anyMatch(frame -> frame.getClassName().equals(AuthPasswordBudget.class.getName()) && frame.getMethodName().equals("execute"));
                        if (kdf && name.equals("Rivet auth")) game = true;
                        if (kdf && name.equals("Rivet HTTP request")) api = true;
                    }
                    if (game && api) overlap.set(true);
                } catch (Throwable failure) { monitorFailure.compareAndSet(null, failure); }
            }, 0, 5, TimeUnit.MILLISECONDS);
            int successes = 0, busy = 0;
            var retry = new ArrayList<Integer>();
            for (int wave = 0; wave < 4; wave++) {
                var gate = new CountDownLatch(1); var batch = new ArrayList<Future<Integer>>();
                for (int j = 0; j < 6; j++) {
                    int index = (wave * 6 + j) % 12;
                    batch.add(calls.submit(() -> { gate.await(); return login(http, token, index, true); }));
                }
                if (wave == 0) Files.writeString(control.resolve("api-running"), "running");
                gate.countDown();
                for (int j = 0; j < batch.size(); j++) {
                    if (batch.get(j).get(12, TimeUnit.SECONDS) == 200) successes++;
                    else { busy++; retry.add((wave * 6 + j) % 12); }
                }
                Thread.sleep(100);
            }
            waitFor(joined::get, 10000, "Game authentication did not complete");
            check(overlap.get(), "No actual simultaneous game/API KDF call was observed");
            check(successes > 0 && busy > 0, "Concurrent HTTP wave did not exercise success and bounded admission");
            for (int index : retry) check(login(http, token, index, false) == 200, "A BUSY login could not recover");
            for (int index = 0; index < 12; index++) {
                var account = auth.account(MixedAuthData.apiName(index));
                check(account.uuid().equals(MixedAuthData.id(account.name()).toString()) && !account.blocked(), "API login changed account identity");
            }
            waitFor(() -> AuthPasswordBudget.snapshot().active() == 0 && AuthPasswordBudget.snapshot().waiting() == 0, 3000, "KDF work did not drain");
            if (monitorFailure.get() != null) throw new IllegalStateException("Boundedness monitor failed", monitorFailure.get());
            var result = new JsonObject(); result.addProperty("status", "passed"); result.addProperty("apiCalls", 24);
            result.addProperty("apiSuccess", successes); result.addProperty("apiBusy", busy); result.addProperty("retriedSuccessfully", retry.size());
            result.addProperty("actualGameApiKdfOverlap", overlap.get()); result.addProperty("maxKdfActive", activeMax.get());
            result.addProperty("maxKdfWaiting", waitingMax.get()); result.addProperty("kdfCapacity", AuthPasswordBudget.snapshot().capacity());
            result.addProperty("maxPoolActive", poolMax.get()); result.addProperty("poolCapacity", ServerDatabase.get().poolState().capacity());
            result.addProperty("gameAuthenticated", joined.get()); result.addProperty("instrumentedFunctionalLoad", true);
            Files.writeString(control.resolve("metrics.json"), result.toString());
            samples.shutdownNow(); calls.shutdown();
            check(samples.awaitTermination(3, TimeUnit.SECONDS) && calls.awaitTermination(3, TimeUnit.SECONDS), "Fixture workers did not stop");
            ServerApiKeys.authorization().state(key.key().id(), "revoke"); key = null;
            System.out.println("RIVET_AUTH_MIXED_SERVER_OK actualHttp=true actualGame=true overlap=true bounded=true retry=true");
            Files.writeString(control.resolve("passed"), "passed");
        } catch (Throwable failure) {
            System.out.println("RIVET_AUTH_MIXED_SERVER_FAILED"); failure.printStackTrace(); server.execute(() -> server.halt(false));
        } finally {
            calls.shutdownNow(); samples.shutdownNow(); enabled = false;
            if (key != null) try { ServerApiKeys.authorization().state(key.key().id(), "revoke"); } catch (Exception ignored) {}
        }
    }
    private static int login(HttpClient http, String token, int index, boolean allowBusy) throws Exception {
        var body = new JsonObject(); body.addProperty("login", MixedAuthData.apiName(index)); body.addProperty("password", MixedAuthData.PASSWORD);
        String base = "http://127.0.0.1:" + ServerDatabase.settings().number("api.http.port") + "/api/v1/";
        var request = HttpRequest.newBuilder(URI.create(base + "sessions/password")).timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        var value = Json.parse(response.body());
        if (allowBusy && response.statusCode() == 503) {
            check(value.getAsJsonObject("error").get("code").getAsString().equals("BUSY"), "A busy request hid another failure");
            return 503;
        }
        check(response.statusCode() == 200, "Unexpected password HTTP status " + response.statusCode());
        check(value.getAsJsonObject("player").get("uuid").getAsString().equals(MixedAuthData.id(MixedAuthData.apiName(index)).toString()), "API returned wrong identity");
        var read = HttpRequest.newBuilder(URI.create(base + "me/notifications"))
            .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + token).header("X-Rivet-Session", value.get("session").getAsString()).GET().build();
        check(http.send(read, HttpResponse.BodyHandlers.discarding()).statusCode() == 200, "Issued session failed its real authenticated consumer");
        return 200;
    }
    private static void waitFor(java.util.function.BooleanSupplier condition, long millis, String message) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (!condition.getAsBoolean()) { check(System.nanoTime() < end, message); Thread.sleep(10); }
    }
    private static void check(boolean ok, String message) { if (!ok) throw new IllegalStateException(message); }
}
